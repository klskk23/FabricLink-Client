import XCTest
@testable import FabricLinkKit

/// Same cases as Android's TunnelManagerTest.
final class TunnelSupervisorTests: XCTestCase {
    /// An engine whose run() blocks until stopped or ended by the test.
    final class FakeEngine: Engine, @unchecked Sendable {
        let listener: EngineListener
        private let ended = DispatchSemaphore(value: 0)
        private let lock = NSLock()
        private var result: EngineResult = .ended(error: false, message: "")
        private var _stopped = false, _closed = false, _reconnects = 0, _paused = 0, _resumed = 0
        var rx: Int64 = 0, tx: Int64 = 0
        var stopped: Bool { lock.withLock { _stopped } }
        var closed: Bool { lock.withLock { _closed } }
        var reconnects: Int { lock.withLock { _reconnects } }
        var paused: Int { lock.withLock { _paused } }
        var resumed: Int { lock.withLock { _resumed } }

        init(_ listener: EngineListener) { self.listener = listener }
        func run() -> EngineResult { ended.wait(); return lock.withLock { result } }
        func stop() { lock.withLock { _stopped = true }; end(.ended(error: false, message: "")) }
        func reconnect() { lock.withLock { _reconnects += 1 } }
        func pause(_ reason: String) { lock.withLock { _paused += 1 } }
        // Like OpenVPN3 Core, resuming starts a new client, which reports RECONNECTING.
        func resume() { lock.withLock { _resumed += 1 }; event("RECONNECTING") }
        func stats() -> (rx: Int64, tx: Int64)? { (rx, tx) }
        func close() { lock.withLock { _closed = true } }
        func end(_ r: EngineResult) { lock.withLock { result = r }; ended.signal() }
        func event(_ name: String, fatal: Bool = false, info: String = "") {
            listener.onEvent(name: name, error: fatal, fatal: fatal, info: info)
        }
    }

    final class Host: @unchecked Sendable {
        private let lock = NSLock()
        private var _engines: [FakeEngine] = []
        var engines: [FakeEngine] { lock.withLock { _engines } }
        lazy var factory: TunnelSupervisor.EngineFactory = { [unowned self] _, l in
            let e = FakeEngine(l)
            lock.withLock { _engines.append(e) }
            return e
        }
        func engine(_ n: Int) -> FakeEngine {
            waitUntil { self.engines.count > n }
            return engines[n]
        }
    }

    let req = ConnectRequest(profile: "client\nremote example.invalid 1194\n", username: "user", password: "pw-not-logged", node: Node(id: "n1", name: "Node 1"))
    var log: LogBuffer!
    var delays: [Int]!
    var m: TunnelSupervisor!
    var host: Host!
    let delaysLock = NSLock()

    override func setUp() {
        log = LogBuffer()
        delays = []
        host = Host()
        m = TunnelSupervisor(log: log, backoff: { [unowned self] a in delaysLock.withLock { delays.append(a) }; return 50 }, statsInterval: 0.02)
    }

    var state: TunnelState { m.status.state }
    var recordedDelays: [Int] { delaysLock.withLock { delays } }

    func testConnectedOnCoreEvent() {
        XCTAssertNil(m.connect(req, factory: host.factory))
        XCTAssertEqual(state, .connecting)
        let e = host.engine(0)
        e.listener.onTunnelAddress("10.8.0.6")
        e.event("CONNECTED")
        XCTAssertEqual(state, .connected)
        XCTAssertEqual(m.status.tunnelIp, "10.8.0.6")
        XCTAssertNotNil(m.status.connectedAt)
    }

    func testRatesWhileConnected() {
        m.connect(req, factory: host.factory)
        let e = host.engine(0)
        e.event("CONNECTED")
        e.rx = 1000; e.tx = 100
        waitUntil { self.m.status.rxBytes == 1000 }
        e.rx = 500_000; e.tx = 50_000
        waitUntil { self.m.status.rxRate > 0 && self.m.status.txRate > 0 }
    }

    func testReconnectingEventsFromTheCore() {
        m.connect(req, factory: host.factory)
        let e = host.engine(0)
        e.event("CONNECTED")
        e.event("TRANSPORT_ERROR", info: "timeout")
        XCTAssertEqual(state, .connected)
        e.event("RECONNECTING")
        XCTAssertEqual(state, .reconnecting)
        e.event("CONNECTED")
        XCTAssertEqual(state, .connected)
        XCTAssertEqual(host.engines.count, 1)
    }

    func testAuthFailedIsNotRetried() {
        m.connect(req, factory: host.factory)
        let e = host.engine(0)
        e.event("AUTH_FAILED", fatal: true)
        e.end(.ended(error: false, message: ""))
        waitUntil { self.state == .failed }
        XCTAssertEqual(m.status.error?.code, "auth_failed")
        Thread.sleep(forTimeInterval: 0.2)
        XCTAssertEqual(host.engines.count, 1)
        XCTAssertTrue(recordedDelays.isEmpty)
        XCTAssertTrue(e.closed)
        XCTAssertFalse(m.active)
    }

    func testConfigErrorFails() {
        m.connect(req, factory: host.factory)
        host.engine(0).end(.configError("option error"))
        waitUntil { self.state == .failed }
        XCTAssertEqual(m.status.error, TunnelError("openvpn_options", "option error"))
    }

    func testNonFatalEndRestartsWithBackoff() {
        m.connect(req, factory: host.factory)
        host.engine(0).end(.ended(error: true, message: "tun setup failed"))
        let e1 = host.engine(1)
        XCTAssertEqual(recordedDelays, [1])
        e1.end(.ended(error: false, message: ""))
        let e2 = host.engine(2)
        XCTAssertEqual(recordedDelays, [1, 2])
        XCTAssertEqual(state, .reconnecting)
        XCTAssertEqual(m.status.attempt, 2)
        XCTAssertEqual(m.status.error?.code, "connection_lost")
        e2.event("CONNECTED")
        XCTAssertEqual(state, .connected)
        XCTAssertEqual(m.status.attempt, 0)
        XCTAssertNil(m.status.error)
        e2.end(.ended(error: false, message: ""))
        _ = host.engine(3)
        XCTAssertEqual(recordedDelays, [1, 2, 1])
    }

    func testDisconnect() {
        XCTAssertEqual(m.disconnect()?.code, "not_connected")
        m.connect(req, factory: host.factory)
        let e = host.engine(0)
        e.event("CONNECTED")
        XCTAssertNil(m.disconnect())
        waitUntil { self.state == .idle }
        XCTAssertTrue(e.stopped)
        XCTAssertTrue(e.closed)
        XCTAssertNil(m.status.node)
    }

    func testDisconnectDuringBackoff() {
        m.connect(req, factory: host.factory)
        host.engine(0).end(.ended(error: false, message: ""))
        waitUntil { self.state == .reconnecting }
        m.disconnect()
        waitUntil { self.state == .idle }
    }

    func testConnectAgainReplacesTheSession() {
        m.connect(req, factory: host.factory)
        let first = host.engine(0)
        first.event("CONNECTED")
        var other = req
        other.node = Node(id: "n2", name: "Node 2")
        XCTAssertNil(m.connect(other, factory: host.factory))
        let second = host.engine(1)
        XCTAssertTrue(first.stopped)
        XCTAssertEqual(m.status.node, other.node)
        second.event("CONNECTED")
        XCTAssertEqual(state, .connected)
    }

    func testInvalidRequestLeavesStateAlone() {
        var bad = req
        bad.profile = "up /x\n"
        XCTAssertEqual(m.connect(bad, factory: host.factory)?.code, "profile_rejected")
        XCTAssertEqual(state, .idle)
        XCTAssertTrue(host.engines.isEmpty)
    }

    func testNetworkChangeReconnects() {
        m.networkChanged()
        m.connect(req, factory: host.factory)
        let e = host.engine(0)
        m.networkChanged()
        XCTAssertEqual(e.reconnects, 1)
    }

    func testTakenOverWhileReconnectingEndsTheSession() {
        let nodes = Box<[Node]>([])
        m.takeOverCheck = { node, _ in nodes.mutate { $0.append(node) }; return TunnelError("in_use_elsewhere", "taken over", detail: "Pixel 8") }
        m.connect(req, factory: host.factory)
        let e = host.engine(0)
        e.event("RECONNECTING") // before ever connecting: no check
        e.event("CONNECTED")
        e.event("RECONNECTING")
        waitUntil { self.state == .failed }
        XCTAssertEqual(m.status.error?.code, "in_use_elsewhere")
        XCTAssertEqual(m.status.error?.detail, "Pixel 8")
        XCTAssertEqual(nodes.value, [req.node])
        XCTAssertEqual(e.paused, 1)
        XCTAssertEqual(e.resumed, 0)
        XCTAssertTrue(e.stopped)
        XCTAssertEqual(host.engines.count, 1)
    }

    func testEachLossIsCheckedOnceUntilConnectedAgain() {
        let checks = Box(0)
        m.takeOverCheck = { _, _ in checks.mutate { $0 += 1 }; return nil }
        m.connect(req, factory: host.factory)
        let e = host.engine(0)
        e.event("CONNECTED")
        e.event("RECONNECTING")
        waitUntil { e.resumed == 1 }
        // The core's retries after resuming (and a network change) are not checked again.
        e.event("RECONNECTING")
        m.networkChanged()
        e.event("RECONNECTING")
        Thread.sleep(forTimeInterval: 0.1)
        XCTAssertEqual(checks.value, 1)
        XCTAssertEqual(e.paused, 1)
        e.event("CONNECTED")
        XCTAssertEqual(state, .connected)
        // Lost again after reconnecting: checked again.
        e.event("RECONNECTING")
        waitUntil { e.resumed == 2 }
        XCTAssertEqual(checks.value, 2)
        e.event("CONNECTED")
        // An engine that ends after the core's own check is restarted without another one.
        e.event("RECONNECTING")
        waitUntil { e.resumed == 3 }
        e.end(.ended(error: false, message: "server closed"))
        _ = host.engine(1)
        XCTAssertEqual(checks.value, 3)
    }

    func testNoNetworkReconnectDuringTheTakeOverCheck() {
        let release = DispatchSemaphore(value: 0)
        m.takeOverCheck = { _, _ in release.wait(); return nil }
        m.connect(req, factory: host.factory)
        let e = host.engine(0)
        e.event("CONNECTED")
        e.event("RECONNECTING")
        waitUntil { e.paused == 1 }
        // A reconnect now would resume the paused core while the check runs.
        m.networkChanged()
        XCTAssertEqual(e.reconnects, 0)
        release.signal()
        waitUntil { e.resumed == 1 }
        e.event("CONNECTED")
        m.networkChanged()
        XCTAssertEqual(e.reconnects, 1)
    }

    func testTakenOverWhenTheCoreEndsIsNotRestarted() {
        m.takeOverCheck = { _, _ in TunnelError("in_use_elsewhere", "taken over", detail: "OLD-PC") }
        m.connect(req, factory: host.factory)
        let e = host.engine(0)
        e.event("CONNECTED")
        e.end(.ended(error: false, message: "server closed"))
        waitUntil { self.state == .failed }
        XCTAssertEqual(m.status.error?.code, "in_use_elsewhere")
        XCTAssertEqual(host.engines.count, 1)
    }

    func testPasswordNeverLogged() {
        m.connect(req, factory: host.factory)
        host.engine(0).event("AUTH_FAILED", fatal: true)
        host.engine(0).end(.ended(error: false, message: ""))
        waitUntil { self.state == .failed }
        XCTAssertFalse(log.tail(100).isEmpty)
        XCTAssertFalse(log.tail(100).contains { $0.line.contains(req.password) })
    }
}

final class Box<T>: @unchecked Sendable {
    private let lock = NSLock()
    private var v: T
    init(_ v: T) { self.v = v }
    var value: T { lock.withLock { v } }
    func mutate(_ fn: (inout T) -> Void) { lock.withLock { fn(&v) } }
}

func waitUntil(timeout: TimeInterval = 3, _ cond: () -> Bool, file: StaticString = #filePath, line: UInt = #line) {
    let end = Date(timeIntervalSinceNow: timeout)
    while !cond() {
        if Date() > end { XCTFail("condition not met in \(timeout) s", file: file, line: line); return }
        Thread.sleep(forTimeInterval: 0.005)
    }
}
