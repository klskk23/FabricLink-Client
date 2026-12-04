import Darwin
import FabricLinkKit
import Foundation
import Network

/// DiagPlatform on iOS: the tunnel's routes and DNS from the extension, the
/// local network from a path monitor that ignores VPN interfaces, sockets
/// bound by interface index, the system resolver through dnssd.
final class IOSDiagPlatform: DiagPlatform, @unchecked Sendable {
    private let lock = NSLock()
    private var tunnel: TunnelInfo?
    private var localIface: String?
    private let monitor = NWPathMonitor(prohibitedInterfaceTypes: [.other, .loopback])

    init() {
        monitor.pathUpdateHandler = { [weak self] path in
            let name = path.status == .satisfied ? path.availableInterfaces.first?.name : nil
            self?.lock.withLock { self?.localIface = name }
        }
        monitor.start(queue: DispatchQueue(label: "fabriclink.diag.path"))
    }

    deinit { monitor.cancel() }

    /// The tunnel's settings (nil when it is not running); set before each run.
    func setTunnel(_ info: TunnelInfo?) { lock.withLock { tunnel = info } }

    func networks() -> Networks {
        let (t, local) = lock.withLock { (tunnel, localIface) }
        let ifaces = DarwinNet.interfaces()
        var vpn: NetInfo?
        if let t, let utun = ifaces.first(where: { i in i.name.hasPrefix("utun") && i.addresses.contains { t.addresses.contains($0) } }) {
            let routes = t.routes.compactMap { r -> RouteEntry? in
                guard let p = Ip.parse(r.address) else { return nil }
                return RouteEntry(p, r.prefixLength, r.excluded ? .throw : .unicast)
            }
            vpn = NetInfo(iface: utun.name, routes: routes, dns: t.dns, ifIndex: Int32(utun.index))
        }
        let localInfo = local.map { NetInfo(iface: $0, ifIndex: Int32(if_nametoindex($0))) }
        return Networks(vpn: vpn, local: localInfo)
    }

    private func ifIndex(_ b: DiagBinding, _ nets: Networks) -> UInt32 {
        switch b {
        case .none: return 0
        case .vpn: return UInt32(nets.vpn?.ifIndex ?? 0)
        case .local: return UInt32(nets.local?.ifIndex ?? 0)
        }
    }

    func resolve(host: String, binding: DiagBinding, nets: Networks) async throws -> [[UInt8]] {
        let idx = ifIndex(binding, nets)
        var out: [[UInt8]] = []
        var lastError: Error?
        for type in [DnsType.a, .aaaa] {
            do {
                let a = try await SystemDNS.query(host, type: UInt16(type.code), ifIndex: idx, timeoutMs: Int(Limits.resolveTimeoutMs))
                if a.rcode == "NXDOMAIN" { throw AppError(DiagCodes.notFound, "\(host) does not exist") }
                out += a.records.filter { $0.type == UInt16(type.code) && ($0.rdata.count == 4 || $0.rdata.count == 16) }.map(\.rdata)
            } catch let e as AppError where e.code == DiagCodes.notFound {
                throw e
            } catch {
                lastError = error
            }
        }
        if out.isEmpty, let lastError { throw lastError }
        return out
    }

    func openProber(dst: [UInt8], size: Int, binding: DiagBinding, nets: Networks) throws -> Prober {
        try DarwinProber(dst: dst, size: size, ifIndex: ifIndex(binding, nets))
    }

    func dnsExchange(server: [UInt8], query: [UInt8], id: Int, tcp: Bool, binding: DiagBinding, nets: Networks) async throws -> [UInt8] {
        let idx = ifIndex(binding, nets)
        let timeout = Int(Limits.dnsServerTimeoutMs)
        return try await Task.detached {
            tcp ? try DarwinNet.tcpExchange(server: server, query: query, ifIndex: idx, timeoutMs: timeout)
                : try DarwinNet.udpExchange(server: server, query: query, id: id, ifIndex: idx, timeoutMs: timeout)
        }.value
    }

    /// The query through dnssd, its records put back into a DNS reply for the codec.
    func systemQuery(query: [UInt8], binding: DiagBinding, nets: Networks) async throws -> [UInt8]? {
        guard let (name, type, qEnd) = Self.question(query) else { return nil }
        let a = try await SystemDNS.query(name, type: type, ifIndex: ifIndex(binding, nets), timeoutMs: Int(Limits.dnsSystemTimeoutMs))
        var reply = Array(query[0..<2])
        let rcode: UInt8 = a.rcode == "NXDOMAIN" ? 3 : 0
        reply += [0x81, 0x80 | rcode, 0, 1]
        let n = min(a.records.count, Limits.dnsMaxAnswers)
        reply += [UInt8(n >> 8), UInt8(n & 0xff), 0, 0, 0, 0]
        reply += query[12..<qEnd]
        for r in a.records.prefix(n) {
            reply += [0xc0, 0x0c, UInt8(r.type >> 8), UInt8(r.type & 0xff), 0, 1]
            reply += [24, 16, 8, 0].map { UInt8((r.ttl >> UInt32($0)) & 0xff) }
            reply += [UInt8(r.rdata.count >> 8), UInt8(r.rdata.count & 0xff)] + r.rdata
        }
        return reply
    }

    /// Name, type and end offset of the question in a query built by DnsCodec.
    static func question(_ q: [UInt8]) -> (String, UInt16, Int)? {
        var i = 12
        var labels: [String] = []
        while i < q.count {
            let len = Int(q[i])
            i += 1
            if len == 0 { break }
            guard i + len <= q.count else { return nil }
            labels.append(String(decoding: q[i..<(i + len)], as: UTF8.self))
            i += len
        }
        guard i + 4 <= q.count else { return nil }
        let type = UInt16(q[i]) << 8 | UInt16(q[i + 1])
        return (labels.joined(separator: "."), type, i + 4)
    }

    func reverseName(address: [UInt8]) async throws -> String? {
        await Task.detached { DarwinNet.reverseName(address) }.value
    }
}

/// ICMP echo over a datagram socket, which iOS lets every app open. The TTL is
/// set per probe; echo replies and the errors routers send back (time
/// exceeded, unreachable) arrive on the same socket. IPv4 packets come with
/// their IP header (whose TTL is the reply TTL); IPv6 packets without.
final class DarwinProber: Prober, @unchecked Sendable {
    private let v6: Bool
    private let dst: [UInt8]
    private let dstText: String
    private let data: [UInt8]
    private let id = Int.random(in: 0..<0x10000)
    private let fd: Int32
    private let lock = NSLock()
    private var ttl = 0
    private var closed = false
    private var waiters: [Int: (sent: UInt64, done: (ProbeResult) -> Void)] = [:]

    init(dst: [UInt8], size: Int, ifIndex: UInt32) throws {
        v6 = dst.count == 16
        self.dst = dst
        dstText = Ip.format(dst)
        data = Icmp.payload(size)
        fd = socket(v6 ? AF_INET6 : AF_INET, SOCK_DGRAM, v6 ? IPPROTO_ICMPV6 : IPPROTO_ICMP)
        if fd < 0 {
            let denied = errno == EACCES || errno == EPERM
            throw AppError(denied ? DiagCodes.permission : DiagCodes.internal, "opening an ICMP socket failed: errno \(errno)")
        }
        do {
            try DarwinNet.bind(fd, to: ifIndex, v6: v6)
        } catch {
            Darwin.close(fd)
            throw error
        }
        let t = Thread { [weak self] in self?.read() }
        t.name = "fabriclink-icmp"
        t.start()
    }

    func probe(seq: Int, ttl: Int, timeoutMs: Int64) async -> ProbeResult {
        let s = seq & 0xffff
        return await withTaskCancellationHandler {
            await withCheckedContinuation { (cont: CheckedContinuation<ProbeResult, Never>) in
                var finished = false
                let done: (ProbeResult) -> Void = { [weak self] r in
                    guard let self else { return }
                    let first: Bool = self.lock.withLock {
                        if finished { return false }
                        finished = true
                        self.waiters.removeValue(forKey: s)
                        return true
                    }
                    if first { cont.resume(returning: r) }
                }
                let failure: ProbeStatus? = lock.withLock {
                    if closed { return .error }
                    if ttl != self.ttl {
                        var t = Int32(ttl)
                        let r = v6 ? setsockopt(fd, IPPROTO_IPV6, IPV6_UNICAST_HOPS, &t, 4) : setsockopt(fd, IPPROTO_IP, IP_TTL, &t, 4)
                        if r != 0 { return .error }
                        self.ttl = ttl
                    }
                    waiters[s] = (DispatchTime.now().uptimeNanoseconds, done)
                    let packet = Icmp.echoRequest(v6: v6, id: id, seq: s, data: data)
                    var (ss, len) = DarwinNet.sockaddr(dst, port: 0)
                    let sent = withUnsafePointer(to: &ss) { p in
                        p.withMemoryRebound(to: sockaddr.self, capacity: 1) { sendto(fd, packet, packet.count, 0, $0, len) }
                    }
                    if sent < 0 {
                        waiters.removeValue(forKey: s)
                        return errno == ENETUNREACH || errno == EHOSTUNREACH ? .unreachable : .error
                    }
                    return nil
                }
                if let failure {
                    done(ProbeResult(failure))
                    return
                }
                DispatchQueue.global().asyncAfter(deadline: .now() + .milliseconds(Int(timeoutMs))) {
                    done(ProbeResult(.timeout))
                }
            }
        } onCancel: { [weak self] in
            // Stopping: end the waiting probe at once.
            let w = self?.lock.withLock { self?.waiters[s]?.done }
            w?(ProbeResult(.timeout))
        }
    }

    func close() {
        let pending: [(ProbeResult) -> Void] = lock.withLock {
            closed = true
            return waiters.values.map(\.done)
        }
        pending.forEach { $0(ProbeResult(.error)) }
    }

    private func complete(_ seq: Int, _ status: ProbeStatus, from: String?, ttl: Int?) {
        let now = DispatchTime.now().uptimeNanoseconds
        guard let w = lock.withLock({ waiters[seq] }) else { return }
        w.done(ProbeResult(status, from: from, rttMs: Double(now - w.sent) / 1e6, ttl: ttl))
    }

    /// Reads replies and errors until closed, then closes the socket.
    private func read() {
        defer { Darwin.close(fd) }
        var buf = [UInt8](repeating: 0, count: 2048)
        while !lock.withLock({ closed }) {
            guard DarwinNet.wait(fd, timeoutMs: 200) else { continue }
            var from = sockaddr_storage()
            var flen = socklen_t(MemoryLayout<sockaddr_storage>.size)
            let n = withUnsafeMutablePointer(to: &from) { p in
                p.withMemoryRebound(to: sockaddr.self, capacity: 1) { recvfrom(fd, &buf, buf.count, 0, $0, &flen) }
            }
            guard n > 0 else { continue }
            let src = withUnsafePointer(to: &from) { p in p.withMemoryRebound(to: sockaddr.self, capacity: 1) { DarwinNet.string($0) } }
            handle(Array(buf[0..<n]), from: src)
        }
    }

    /// Every ICMP socket receives every reply; ours carry our identifier. Darwin
    /// keeps the identifier for IPv4 (verified); IPv6 is matched by sequence only.
    private func ours(_ echo: [UInt8]) -> Bool {
        v6 || (echo.count >= 6 && (Int(echo[4]) << 8 | Int(echo[5])) == id)
    }

    private func handle(_ packet: [UInt8], from: String?) {
        var icmp = packet
        var replyTTL: Int?
        if !v6 {
            guard let first = packet.first, first >> 4 == 4 else { return }
            let ihl = Int(first & 0x0f) * 4
            guard packet.count >= ihl + 8 else { return }
            replyTTL = Int(packet[8])
            icmp = Array(packet[ihl...])
        }
        guard icmp.count >= 8 else { return }
        let type = icmp[0]
        let echoReply: UInt8 = v6 ? 129 : 0
        if type == echoReply {
            guard ours(icmp), let seq = Icmp.replySeq(v6: v6, icmp), from == nil || from == dstText else { return }
            complete(seq, .reply, from: dstText, ttl: replyTTL)
            return
        }
        // An error quotes the original packet: its IP header, then our echo request.
        let exceeded: UInt8 = v6 ? 3 : 11
        let unreachable: UInt8 = v6 ? 1 : 3
        guard type == exceeded || type == unreachable else { return }
        var inner = Array(icmp[8...])
        if v6 {
            guard inner.count >= 40 + 8 else { return }
            inner = Array(inner[40...])
        } else {
            guard let f = inner.first, f >> 4 == 4 else { return }
            let ihl = Int(f & 0x0f) * 4
            guard inner.count >= ihl + 8 else { return }
            inner = Array(inner[ihl...])
        }
        guard ours(inner), let seq = Icmp.requestSeq(v6: v6, inner) else { return }
        complete(seq, type == exceeded ? .ttlExceeded : .unreachable, from: from, ttl: nil)
    }
}
