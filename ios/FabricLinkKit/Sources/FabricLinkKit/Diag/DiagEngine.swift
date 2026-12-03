import Foundation

/// Sends ICMP echo requests to one address. `probe` may run concurrently with distinct seqs and the same ttl;
/// it should return promptly when its task is cancelled. `close` is called once, after the last probe returned.
public protocol Prober: Sendable {
    func probe(seq: Int, ttl: Int, timeoutMs: Int64) async -> ProbeResult
    func close()
}

/// What the engine needs from the device; a fake in tests. Failures are `AppError`s with `DiagCodes`.
public protocol DiagPlatform: Sendable {
    /// A snapshot of the networks; synchronous, called once per request.
    func networks() -> Networks

    /// Addresses of `host` from the system resolver of `binding`'s network.
    func resolve(host: String, binding: DiagBinding, nets: Networks) async throws -> [[UInt8]]

    func openProber(dst: [UInt8], size: Int, binding: DiagBinding, nets: Networks) throws -> Prober

    /// One DNS query over UDP (`tcp` false) or TCP to port 53 of `server`, answered by the reply with `id`.
    func dnsExchange(server: [UInt8], query: [UInt8], id: Int, tcp: Bool, binding: DiagBinding, nets: Networks) async throws -> [UInt8]

    /// The system resolver of `binding`'s network sends `query`; nil when the platform cannot.
    func systemQuery(query: [UInt8], binding: DiagBinding, nets: Networks) async throws -> [UInt8]?

    /// The host name of `address` (reverse DNS), or nil.
    func reverseName(address: [UInt8]) async throws -> String?
}

/// The Diagnostics page's tools. Failures are `AppError`s with `DiagCodes`.
public final class DiagnosticsEngine: Sendable {
    /// Waits `ms` milliseconds; throws when the task is cancelled.
    public typealias Sleep = @Sendable (_ ms: Int64) async throws -> Void

    private let platform: DiagPlatform
    private let nanos: @Sendable () -> Int64
    private let random: @Sendable (_ bound: Int) -> Int
    private let sleep: Sleep

    /// `nanos` is a monotonic clock, `random(n)` returns 0..<n (DNS ids), `sleep` paces ping and times out name lookups.
    public init(platform: DiagPlatform,
                nanos: @escaping @Sendable () -> Int64 = { Int64(clamping: DispatchTime.now().uptimeNanoseconds) },
                random: @escaping @Sendable (_ bound: Int) -> Int = { Int.random(in: 0..<$0) },
                sleep: @escaping Sleep = { try await Task.sleep(nanoseconds: UInt64(max($0, 0)) * 1_000_000) }) {
        self.platform = platform
        self.nanos = nanos
        self.random = random
        self.sleep = sleep
    }

    private func elapsedMs(_ start: Int64) -> Double { roundMs(Double(nanos() - start) / 1e6) }

    // MARK: DNS

    public func dns(_ req: DnsRequest) async throws -> DnsResponse {
        let (name, type) = try DnsCodec.question(req)
        var custom: [UInt8]?
        if req.resolver == .custom {
            guard let ip = Ip.parse(req.server.trimmingCharacters(in: .whitespacesAndNewlines)) else {
                throw AppError(DiagCodes.invalidRequest, "the custom resolver needs a server IP address")
            }
            custom = ip
        }
        let nets = platform.networks()
        let compare = req.resolver == .compare
        let resolvers: [Resolver]
        switch req.resolver {
        case .system: resolvers = [.system]
        case .tunnel: resolvers = [.tunnel]
        case .custom: resolvers = [.custom]
        case .compare: resolvers = [.system, .tunnel]
        }
        var results: [DnsResult] = []
        for r in resolvers {
            do {
                switch r {
                case .system:
                    results.append(try await querySystem(name, type, req.route, nets))
                case .tunnel:
                    let servers = (nets.vpn?.dns ?? []).compactMap { Ip.parse($0) }
                    if servers.isEmpty { throw AppError(DiagCodes.noTunnelDns, "the VPN is not connected or did not push DNS servers") }
                    results.append(try await queryServers(r, servers, name, type, req.route, nets))
                case .custom:
                    results.append(try await queryServers(r, [custom!], name, type, req.route, nets))
                }
            } catch let e as AppError {
                if !compare { throw e }
                results.append(DnsResult(resolver: r, server: "", rcode: nil, answers: [], durationMs: 0, path: DiagPath(.unknown), error: e))
            }
        }
        return DnsResponse(target: try Ip.normalizeTarget(req.target), name: name, type: type, results: results)
    }

    /// The network whose resolver or sockets `route` uses (and whether it is the VPN); throws when it is missing.
    private func networkFor(_ route: Route, _ nets: Networks) throws -> (net: NetInfo?, binding: DiagBinding, isVpn: Bool) {
        switch route {
        case .auto:
            return (nets.default, .none, nets.vpn != nil)
        case .tunnel:
            guard let vpn = nets.vpn else { throw AppError(DiagCodes.notConnected, "the VPN is not connected") }
            return (vpn, .vpn, true)
        case .local:
            guard let local = nets.local else { throw AppError(DiagCodes.noLocalNetwork, "no network outside the VPN is available") }
            return (local, .local, false)
        }
    }

    /// The system resolver of the route's network; its first DNS server labels the result and decides the path.
    private func querySystem(_ name: String, _ type: DnsType, _ route: Route, _ nets: Networks) async throws -> DnsResult {
        let (net, binding, isVpn) = try networkFor(route, nets)
        let servers = (net?.dns ?? []).compactMap { Ip.parse($0) }
        let id = random(0x10000)
        let query = try DnsCodec.buildQuery(id: id, name: name, type: type.code)
        let path: DiagPath
        if let first = servers.first {
            path = try decidePath(first, route, nets).path
        } else if let net = net {
            path = DiagPath(isVpn ? .tunnel : .local, iface: net.iface, forced: route != .auto)
        } else {
            path = DiagPath(.unknown)
        }
        let server = servers.first.map { Ip.format($0) } ?? ""
        let start = nanos()
        let reply: [UInt8]?
        do {
            reply = try await platform.systemQuery(query: query, binding: binding, nets: nets)
        } catch let e as AppError {
            return DnsResult(resolver: .system, server: server, rcode: nil, answers: [], durationMs: elapsedMs(start), path: path, error: e)
        }
        guard let reply = reply else {
            if servers.isEmpty { throw AppError(DiagCodes.noSystemDns, "no system DNS servers are configured") }
            return try await queryServers(.system, servers, name, type, route, nets)
        }
        let ms = elapsedMs(start)
        do {
            // The system resolver may send the query with its own id.
            let parsed = try DnsCodec.parseReply(reply, id: nil, name: name, type: type.code)
            return DnsResult(resolver: .system, server: server, rcode: parsed.rcode, answers: parsed.answers, durationMs: ms, path: path)
        } catch let e as AppError {
            return DnsResult(resolver: .system, server: server, rcode: nil, answers: [], durationMs: ms, path: path, error: e)
        }
    }

    /// Tries each server (at most `Limits.dnsMaxServers`) until one answers.
    private func queryServers(_ resolver: Resolver, _ servers: [[UInt8]], _ name: String, _ type: DnsType,
                              _ route: Route, _ nets: Networks) async throws -> DnsResult {
        var last: DnsResult?
        for server in servers.prefix(Limits.dnsMaxServers) {
            let decision = try decidePath(server, route, nets)
            let id = random(0x10000)
            let query = try DnsCodec.buildQuery(id: id, name: name, type: type.code)
            let start = nanos()
            do {
                var reply = try await platform.dnsExchange(server: server, query: query, id: id, tcp: false, binding: decision.binding, nets: nets)
                if DnsCodec.truncated(reply) {
                    reply = try await platform.dnsExchange(server: server, query: query, id: id, tcp: true, binding: decision.binding, nets: nets)
                }
                let parsed = try DnsCodec.parseReply(reply, id: id, name: name, type: type.code)
                return DnsResult(resolver: resolver, server: Ip.format(server), rcode: parsed.rcode, answers: parsed.answers,
                                 durationMs: elapsedMs(start), path: decision.path)
            } catch let e as AppError {
                last = DnsResult(resolver: resolver, server: Ip.format(server), rcode: nil, answers: [], durationMs: elapsedMs(start),
                                 path: decision.path, error: e)
            }
        }
        return last!
    }

    // MARK: ping and traceroute

    private struct Prepared: Sendable {
        let info: RunInfo
        let address: [UInt8]
        let prober: Prober
    }

    /// Resolves the target (IPv4 preferred, as the desktop's "auto"), decides the path and opens a prober.
    private func prepare(_ target: String, _ route: Route, _ size: Int) async throws -> Prepared {
        let t = try Ip.normalizeTarget(target)
        let nets = platform.networks()
        let binding = try networkFor(route, nets).binding
        let address: [UInt8]
        if let ip = Ip.parse(t) {
            address = ip
        } else {
            let all = try await platform.resolve(host: t.hasSuffix(".") ? String(t.dropLast()) : t, binding: binding, nets: nets)
            guard let a = all.first(where: { $0.count == 4 }) ?? all.first(where: { $0.count == 16 }) else {
                throw AppError(DiagCodes.noAddress, "\(t) has no IP address")
            }
            address = a
        }
        let decision = try decidePath(address, route, nets)
        let prober = try platform.openProber(dst: address, size: size, binding: decision.binding, nets: nets)
        return Prepared(info: RunInfo(target: t, address: Ip.format(address), path: decision.path), address: address, prober: prober)
    }

    /// `.started` once the target is resolved, then one `.reply` per echo request (in the order replies arrive).
    /// The run starts at once; cancel the consuming task (or drop the stream) to stop it.
    public func ping(_ req: PingRequest) -> AsyncThrowingStream<RunEvent, Error> {
        run { [self] send in
            if let problem = pingProblem(req) { throw AppError(DiagCodes.invalidRequest, problem) }
            let p = try await prepare(req.target, req.route, req.size)
            let prober = p.prober
            defer { prober.close() }
            send(.started(p.info))
            try await withThrowingTaskGroup(of: Void.self) { group in
                let start = nanos()
                var seq = 1
                while true {
                    let s = seq
                    group.addTask {
                        let r = await prober.probe(seq: s & 0xffff, ttl: Limits.defaultTtl, timeoutMs: Int64(req.timeoutMs))
                        let rtt = r.status == .reply ? r.rttMs.map(roundMs) : nil
                        send(.reply(PingReply(seq: s, status: r.status, rttMs: rtt, ttl: r.ttl, from: r.from)))
                    }
                    if !req.continuous && seq >= req.count { break }
                    try await sleep(Int64(req.intervalMs))
                    if (nanos() - start) / 1_000_000 >= Limits.pingMaxDurationMs { break }
                    seq += 1
                }
                try await group.waitForAll()
            }
        }
    }

    /// `.started`, then one `.hop` per TTL until the target answers or the hop limit.
    /// The run starts at once; cancel the consuming task (or drop the stream) to stop it.
    public func trace(_ req: TraceRequest) -> AsyncThrowingStream<RunEvent, Error> {
        run { [self] send in
            if !(1...Limits.traceMaxHops).contains(req.maxHops) {
                throw AppError(DiagCodes.invalidRequest, "max hops must be between 1 and \(Limits.traceMaxHops)")
            }
            let p = try await prepare(req.target, req.route, Limits.traceProbeSize)
            let prober = p.prober
            defer { prober.close() }
            send(.started(p.info))
            let start = nanos()
            for hop in 1...req.maxHops {
                try Task.checkCancellation()
                if (nanos() - start) / 1_000_000 >= Limits.traceMaxDurationMs { break }
                let results = await withTaskGroup(of: (Int, ProbeResult).self) { group -> [ProbeResult] in
                    for i in 0..<Limits.traceProbes {
                        group.addTask { (i, await prober.probe(seq: hop * Limits.traceProbes + i, ttl: hop, timeoutMs: Limits.traceProbeTimeoutMs)) }
                    }
                    var out = [ProbeResult?](repeating: nil, count: Limits.traceProbes)
                    for await (i, r) in group { out[i] = r }
                    return out.compactMap { $0 }
                }
                try Task.checkCancellation()
                send(.hop(try await traceHop(hop, results, p.info.address, req.resolveNames)))
                if results.contains(where: { reachedBy($0, p.info.address) }) { break }
            }
        }
    }

    /// Runs `body` in a task feeding the stream; the stream's termination cancels the task.
    private func run(_ body: @escaping @Sendable (_ send: @escaping @Sendable (RunEvent) -> Void) async throws -> Void)
        -> AsyncThrowingStream<RunEvent, Error> {
        AsyncThrowingStream { continuation in
            let task = Task {
                do {
                    try await body { continuation.yield($0) }
                    continuation.finish()
                } catch {
                    continuation.finish(throwing: error)
                }
            }
            continuation.onTermination = { _ in task.cancel() }
        }
    }

    private func reachedBy(_ r: ProbeResult, _ dst: String) -> Bool {
        r.from == dst && (r.status == .reply || r.status == .unreachable)
    }

    private func traceHop(_ hop: Int, _ results: [ProbeResult], _ dst: String, _ resolveNames: Bool) async throws -> TraceHop {
        let address = results.lazy.compactMap { $0.from }.first
        var hostname: String?
        if resolveNames, let address = address {
            guard let ip = Ip.parse(address) else { throw AppError(DiagCodes.internal, "\(address) is not an IP address") }
            hostname = try await nameWithTimeout(ip).map { $0.hasSuffix(".") ? String($0.dropLast()) : $0 }
        }
        let probes = results.map { r -> TraceProbe in
            let timed = r.status == .reply || r.status == .ttlExceeded || r.status == .unreachable
            return TraceProbe(r.status, rttMs: timed ? r.rttMs.map(roundMs) : nil, from: r.from)
        }
        return TraceHop(hop: hop, address: address, hostname: hostname, probes: probes, reached: results.contains { reachedBy($0, dst) })
    }

    /// Reverse DNS of `ip`, nil after `Limits.traceNameTimeoutMs`.
    private func nameWithTimeout(_ ip: [UInt8]) async throws -> String? {
        try await withThrowingTaskGroup(of: String?.self) { group in
            group.addTask { try await self.platform.reverseName(address: ip) }
            group.addTask {
                try? await self.sleep(Limits.traceNameTimeoutMs)
                return nil
            }
            let first = try await group.next() ?? nil
            group.cancelAll()
            return first
        }
    }
}
