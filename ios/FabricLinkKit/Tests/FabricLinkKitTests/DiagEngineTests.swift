import XCTest
@testable import FabricLinkKit

/// A device whose networks, DNS servers and ICMP answers the test sets; records what was used.
private final class FakeDiagPlatform: DiagPlatform, @unchecked Sendable {
    private let lock = NSLock()
    var nets: Networks
    var exchange: (_ server: String, _ tcp: Bool, _ query: [UInt8], _ id: Int) throws -> [UInt8] = { s, _, _, _ in
        throw AppError(DiagCodes.dnsTimeout, "\(s) timed out")
    }
    var system: (DiagBinding) -> [UInt8]? = { _ in nil }
    var addresses: [String: [[UInt8]]] = [:]
    var probe: (_ seq: Int, _ ttl: Int) -> ProbeResult = { _, _ in ProbeResult(.timeout) }
    var names: [String: String] = [:]
    private var _calls: [String] = []
    private var _closed = 0

    init(_ nets: Networks) { self.nets = nets }

    var calls: [String] { lock.withLock { _calls } }
    var closed: Int { lock.withLock { _closed } }
    private func record(_ s: String) { lock.withLock { _calls.append(s) } }
    private func b(_ binding: DiagBinding) -> String { "\(binding)".uppercased() }

    func networks() -> Networks { nets }

    func resolve(host: String, binding: DiagBinding, nets: Networks) async throws -> [[UInt8]] {
        record("resolve \(host) \(b(binding))")
        guard let a = addresses[host] else { throw AppError(DiagCodes.notFound, "\(host) does not resolve") }
        return a
    }

    func openProber(dst: [UInt8], size: Int, binding: DiagBinding, nets: Networks) throws -> Prober {
        record("prober \(Ip.format(dst)) \(size) \(b(binding))")
        return FakeProber(owner: self)
    }

    func dnsExchange(server: [UInt8], query: [UInt8], id: Int, tcp: Bool, binding: DiagBinding, nets: Networks) async throws -> [UInt8] {
        record("\(tcp ? "tcp" : "udp") \(Ip.format(server)) \(b(binding))")
        return try exchange(Ip.format(server), tcp, query, id)
    }

    func systemQuery(query: [UInt8], binding: DiagBinding, nets: Networks) async throws -> [UInt8]? {
        record("system \(b(binding))")
        return system(binding)
    }

    func reverseName(address: [UInt8]) async throws -> String? { names[Ip.format(address)] }

    func closeOne() { lock.withLock { _closed += 1 } }

    final class FakeProber: Prober, @unchecked Sendable {
        let owner: FakeDiagPlatform
        init(owner: FakeDiagPlatform) { self.owner = owner }
        func probe(seq: Int, ttl: Int, timeoutMs: Int64) async -> ProbeResult { owner.probe(seq, ttl) }
        func close() { owner.closeOne() }
    }
}

/// Virtual milliseconds advanced by the engine's sleeps; each sleep also waits 5 ms of real time
/// so that work launched before it (an instant fake probe) completes first.
private final class VirtualClock: @unchecked Sendable {
    private let lock = NSLock()
    private var ms: Int64 = 0
    private var seed: UInt64 = 1
    var nowMs: Int64 { lock.withLock { ms } }

    func sleep(_ d: Int64) async throws {
        try await Task.sleep(nanoseconds: 5_000_000)
        lock.withLock { ms += d }
    }

    func random(_ bound: Int) -> Int {
        lock.withLock {
            seed = seed &* 6364136223846793005 &+ 1442695040888963407
            return Int(seed >> 33) % bound
        }
    }
}

/// Polls `cond` until it holds or `timeout` seconds pass.
private func diagEventually(timeout: TimeInterval = 3, _ cond: () -> Bool, file: StaticString = #filePath, line: UInt = #line) async {
    let end = Date(timeIntervalSinceNow: timeout)
    while !cond() {
        if Date() > end { XCTFail("condition not met in \(timeout) s", file: file, line: line); return }
        try? await Task.sleep(nanoseconds: 5_000_000)
    }
}

/// The first `max` events of a run; the stream is dropped afterwards (which stops the run).
private func collect(_ s: AsyncThrowingStream<RunEvent, Error>, max: Int = .max) async throws -> [RunEvent] {
    var out: [RunEvent] = []
    for try await e in s {
        out.append(e)
        if out.count >= max { break }
    }
    return out
}

private func asyncCode(_ block: () async throws -> Void) async -> String? {
    do {
        try await block()
        XCTFail("no error")
        return nil
    } catch let e as AppError {
        return e.code
    } catch {
        return "unexpected: \(error)"
    }
}

private extension RunEvent {
    var reply: PingReply? { if case .reply(let r) = self { return r }; return nil }
    var hop: TraceHop? { if case .hop(let h) = self { return h }; return nil }
    var info: RunInfo? { if case .started(let i) = self { return i }; return nil }
}

/// Same cases as Android's EngineTest.
final class DiagEngineTests: XCTestCase {
    private func ip(_ s: String) -> [UInt8] { Ip.parse(s)! }
    private lazy var vpn = NetInfo(iface: "tun0", routes: [RouteEntry(ip("0.0.0.0"), 0)], dns: ["10.8.0.1", "10.8.0.2"])
    private lazy var local = NetInfo(iface: "wlan0", routes: [RouteEntry(ip("0.0.0.0"), 0)], dns: ["192.168.1.1"])
    private var clock: VirtualClock!

    override func setUp() { clock = VirtualClock() }

    private func engine(_ p: FakeDiagPlatform) -> DiagnosticsEngine {
        let c = clock!
        return DiagnosticsEngine(platform: p, nanos: { c.nowMs * 1_000_000 }, random: { c.random($0) }, sleep: { try await c.sleep($0) })
    }

    private func reply(_ query: [UInt8], truncated: Bool = false, a: String = "192.0.2.1") -> [UInt8] {
        let id = DnsCodec.id(query)!
        let r = ReplyBuilder(id, "example.com.", 1, truncated: truncated)
        if !truncated { r.record(1, 60, ip(a)) }
        return r.build()
    }

    func testTunnelDnsRetriesOverTcpWhenTruncated() async throws {
        let p = FakeDiagPlatform(Networks(vpn: vpn, local: local))
        p.exchange = { [unowned self] _, tcp, q, _ in reply(q, truncated: !tcp) }
        let r = try await engine(p).dns(DnsRequest(target: "example.com", resolver: .tunnel))
        XCTAssertEqual(["udp 10.8.0.1 NONE", "tcp 10.8.0.1 NONE"], p.calls)
        XCTAssertEqual(1, r.results.count)
        let x = r.results[0]
        XCTAssertEqual(.tunnel, x.resolver)
        XCTAssertEqual("10.8.0.1", x.server)
        XCTAssertEqual("NOERROR", x.rcode)
        XCTAssertEqual([DnsAnswer(name: "example.com.", type: "A", ttl: 60, value: "192.0.2.1")], x.answers)
        XCTAssertEqual(DiagPath(.tunnel, iface: "tun0"), x.path)
        XCTAssertEqual("example.com.", r.name)
    }

    func testServersAreTriedInTurn() async throws {
        let p = FakeDiagPlatform(Networks(vpn: vpn, local: local))
        p.exchange = { [unowned self] s, _, q, _ in
            if s == "10.8.0.1" { throw AppError(DiagCodes.dnsTimeout, "timeout") }
            return reply(q)
        }
        let first = try await engine(p).dns(DnsRequest(target: "example.com", resolver: .tunnel))
        XCTAssertEqual("10.8.0.2", first.results.first?.server)

        p.exchange = { s, _, _, _ in throw AppError(DiagCodes.dnsError, "\(s) refused") }
        let results = try await engine(p).dns(DnsRequest(target: "example.com", resolver: .tunnel)).results
        XCTAssertEqual(1, results.count)
        XCTAssertEqual("10.8.0.2", results[0].server)
        XCTAssertEqual("dns_error", results[0].error?.code)
        XCTAssertNil(results[0].rcode)
    }

    func testCustomServerForcedLocal() async throws {
        let p = FakeDiagPlatform(Networks(vpn: vpn, local: local))
        p.exchange = { [unowned self] _, _, q, _ in reply(q) }
        let results = try await engine(p).dns(DnsRequest(target: "example.com", resolver: .custom, server: " 9.9.9.9 ", route: .local)).results
        XCTAssertEqual(["udp 9.9.9.9 LOCAL"], p.calls)
        XCTAssertEqual(1, results.count)
        XCTAssertEqual(DiagPath(.local, iface: "wlan0", forced: true), results[0].path)
        let e = engine(p)
        let c = await asyncCode { _ = try await e.dns(DnsRequest(target: "example.com", resolver: .custom, server: "dns.example")) }
        XCTAssertEqual("invalid_request", c)
    }

    func testSystemResolverUsesTheNetworkOfTheRoute() async throws {
        let p = FakeDiagPlatform(Networks(vpn: vpn, local: local))
        p.system = { [unowned self] b in ReplyBuilder(4242, "example.com.", 1).record(1, 5, ip(b == .local ? "192.0.2.9" : "192.0.2.8")).build() }
        let auto = try await engine(p).dns(DnsRequest(target: "example.com")).results
        XCTAssertEqual(1, auto.count)
        XCTAssertEqual("10.8.0.1", auto[0].server) // the VPN is the default network
        XCTAssertEqual(DiagPath(.tunnel, iface: "tun0"), auto[0].path)
        XCTAssertEqual(["192.0.2.8"], auto[0].answers.map(\.value))
        let forced = try await engine(p).dns(DnsRequest(target: "example.com", route: .local)).results
        XCTAssertEqual(1, forced.count)
        XCTAssertEqual("192.168.1.1", forced[0].server)
        XCTAssertEqual(DiagPath(.local, iface: "wlan0", forced: true), forced[0].path)
        XCTAssertEqual(["192.0.2.9"], forced[0].answers.map(\.value))
        XCTAssertEqual(["system NONE", "system LOCAL"], p.calls)
    }

    func testSystemResolverFallsBackToItsServers() async throws {
        // A platform without a system query asks the default network's servers directly.
        let p = FakeDiagPlatform(Networks(vpn: nil, local: local))
        p.exchange = { [unowned self] _, _, q, _ in reply(q) }
        let results = try await engine(p).dns(DnsRequest(target: "example.com")).results
        XCTAssertEqual(["system NONE", "udp 192.168.1.1 NONE"], p.calls)
        XCTAssertEqual(1, results.count)
        XCTAssertEqual(DiagPath(.local, iface: "wlan0"), results[0].path)
        var noDns = local
        noDns.dns = []
        let e = engine(FakeDiagPlatform(Networks(vpn: nil, local: noDns)))
        let c = await asyncCode { _ = try await e.dns(DnsRequest(target: "example.com")) }
        XCTAssertEqual("no_system_dns", c)
    }

    func testCompareKeepsAMissingTunnelAsAResult() async throws {
        let p = FakeDiagPlatform(Networks(vpn: nil, local: local))
        p.exchange = { [unowned self] _, _, q, _ in reply(q) }
        let e = engine(p)
        let r = try await e.dns(DnsRequest(target: "example.com", resolver: .compare))
        XCTAssertEqual([.system, .tunnel], r.results.map(\.resolver))
        XCTAssertEqual("NOERROR", r.results[0].rcode)
        XCTAssertEqual("no_tunnel_dns", r.results[1].error?.code)
        XCTAssertEqual(.unknown, r.results[1].path.kind)
        let c1 = await asyncCode { _ = try await e.dns(DnsRequest(target: "example.com", resolver: .tunnel)) }
        XCTAssertEqual("no_tunnel_dns", c1)
        let c2 = await asyncCode { _ = try await e.dns(DnsRequest(target: "example.com", route: .tunnel)) }
        XCTAssertEqual("not_connected", c2)
    }

    func testPingResolvesPrefersIpv4AndReportsEveryReply() async throws {
        let p = FakeDiagPlatform(Networks(vpn: vpn, local: local))
        p.addresses = ["host.example": [ip("2001:db8::5"), ip("192.0.2.5")]]
        p.probe = { seq, ttl in
            XCTAssertEqual(Limits.defaultTtl, ttl)
            return seq == 2 ? ProbeResult(.timeout) : ProbeResult(.reply, from: "192.0.2.5", rttMs: 12.34567, ttl: 57)
        }
        let events = try await collect(engine(p).ping(PingRequest(target: "host.example", count: 3, size: 100)))
        XCTAssertEqual(.started(RunInfo(target: "host.example", address: "192.0.2.5", path: DiagPath(.tunnel, iface: "tun0"))), events.first)
        let replies = events.dropFirst().compactMap(\.reply).sorted { $0.seq < $1.seq }
        XCTAssertEqual(events.count - 1, replies.count)
        XCTAssertEqual([
            PingReply(seq: 1, status: .reply, rttMs: 12.346, ttl: 57, from: "192.0.2.5"),
            PingReply(seq: 2, status: .timeout),
            PingReply(seq: 3, status: .reply, rttMs: 12.346, ttl: 57, from: "192.0.2.5"),
        ], replies)
        XCTAssertEqual(["resolve host.example NONE", "prober 192.0.2.5 100 NONE"], p.calls)
        XCTAssertEqual(1, p.closed)
        // One request per interval.
        XCTAssertEqual(2000, clock.nowMs)
    }

    func testContinuousPingRunsUntilCancelled() async throws {
        let p = FakeDiagPlatform(Networks(vpn: nil, local: local))
        p.probe = { _, _ in ProbeResult(.reply, from: "192.0.2.5", rttMs: 1.0) }
        let events = try await collect(engine(p).ping(PingRequest(target: "192.0.2.5", continuous: true, intervalMs: 200, route: .local)), max: 6)
        XCTAssertEqual(DiagPath(.local, iface: "wlan0", forced: true), events.first?.info?.path)
        XCTAssertEqual([1, 2, 3, 4, 5], events.dropFirst().compactMap { $0.reply?.seq })
        await diagEventually { p.closed == 1 }
        XCTAssertEqual(["prober 192.0.2.5 56 LOCAL"], p.calls)
    }

    func testCancellingTheConsumerTaskStopsTheRun() async throws {
        let p = FakeDiagPlatform(Networks(vpn: nil, local: local))
        p.probe = { _, _ in ProbeResult(.reply, from: "192.0.2.5", rttMs: 1.0) }
        let stream = engine(p).ping(PingRequest(target: "192.0.2.5", continuous: true, intervalMs: 200))
        let got = ManagedCounter()
        let consumer = Task { for try await _ in stream { got.increment() } }
        await diagEventually { got.value >= 3 }
        consumer.cancel()
        await diagEventually { p.closed == 1 }
        let at = clock.nowMs
        try await Task.sleep(nanoseconds: 50_000_000)
        XCTAssertEqual(at, clock.nowMs) // no further intervals
        XCTAssertEqual(1, p.closed)
    }

    func testTraceStopsAtTheTarget() async throws {
        let p = FakeDiagPlatform(Networks(vpn: vpn, local: local))
        p.probe = { seq, ttl in
            if ttl == 2 && seq % 3 == 0 { return ProbeResult(.timeout) }
            if ttl < 3 { return ProbeResult(.ttlExceeded, from: "10.0.0.\(ttl)", rttMs: 5.0 * Double(ttl)) }
            return ProbeResult(.reply, from: "192.0.2.5", rttMs: 30.0)
        }
        p.names = ["10.0.0.1": "gw.example.", "192.0.2.5": "host.example."]
        let events = try await collect(engine(p).trace(TraceRequest(target: "192.0.2.5", maxHops: 10)))
        let hops = events.dropFirst().compactMap(\.hop)
        XCTAssertEqual(events.count - 1, hops.count)
        XCTAssertEqual([1, 2, 3], hops.map(\.hop))
        XCTAssertEqual(["10.0.0.1", "10.0.0.2", "192.0.2.5"], hops.map(\.address))
        XCTAssertEqual([false, false, true], hops.map(\.reached))
        XCTAssertEqual([.timeout, .ttlExceeded, .ttlExceeded], hops[1].probes.map(\.status))
        XCTAssertEqual([nil, 10.0, 10.0], hops[1].probes.map(\.rttMs))
        // Names are only looked up when asked for (off by default).
        XCTAssertTrue(hops.allSatisfy { $0.hostname == nil })
        XCTAssertEqual(["prober 192.0.2.5 \(Limits.traceProbeSize) NONE"], p.calls)

        let named = try await collect(engine(p).trace(TraceRequest(target: "192.0.2.5", resolveNames: true))).dropFirst().compactMap(\.hop)
        XCTAssertEqual(["gw.example", nil, "host.example"], named.map(\.hostname))
    }

    func testTraceGivesUpAtMaxHops() async throws {
        let p = FakeDiagPlatform(Networks(vpn: vpn, local: local))
        let hops = try await collect(engine(p).trace(TraceRequest(target: "192.0.2.5", maxHops: 4))).dropFirst().compactMap(\.hop)
        XCTAssertEqual(4, hops.count)
        XCTAssertTrue(hops.allSatisfy { $0.address == nil && !$0.reached })
        XCTAssertEqual(1, p.closed)
    }

    func testInvalidRequestsFailBeforeStarting() async throws {
        let p = FakeDiagPlatform(Networks(vpn: nil, local: local))
        let e = engine(p)
        var c = await asyncCode { _ = try await collect(e.trace(TraceRequest(target: "192.0.2.5", maxHops: 65))) }
        XCTAssertEqual("invalid_request", c)
        c = await asyncCode { _ = try await collect(e.ping(PingRequest(target: "192.0.2.5", size: 1401))) }
        XCTAssertEqual("invalid_request", c)
        c = await asyncCode { _ = try await collect(e.ping(PingRequest(target: "bad host"))) }
        XCTAssertEqual("invalid_target", c)
        c = await asyncCode { _ = try await collect(e.ping(PingRequest(target: "example.com", route: .tunnel))) }
        XCTAssertEqual("not_connected", c)
        c = await asyncCode { _ = try await collect(e.ping(PingRequest(target: "missing.example"))) }
        XCTAssertEqual("dns_not_found", c)
        p.addresses = ["v6.example": []]
        c = await asyncCode { _ = try await collect(e.trace(TraceRequest(target: "v6.example"))) }
        XCTAssertEqual("no_address", c)
        XCTAssertEqual(["resolve missing.example NONE", "resolve v6.example NONE"], p.calls)
    }
}

private final class ManagedCounter: @unchecked Sendable {
    private let lock = NSLock()
    private var n = 0
    var value: Int { lock.withLock { n } }
    func increment() { lock.withLock { n += 1 } }
}
