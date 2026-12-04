import XCTest
@testable import FabricLinkKit

/// Same cases as Android's UsageReporterTest.
final class UsageReporterTests: XCTestCase {
    final class FakeServer: UsageHTTP, @unchecked Sendable {
        var down = false
        var reportCode = 204
        var registerCode = 201
        var registrations = 0
        var regBodies: [[String: Any]] = []
        var conflicts = "[]"
        var reports: [[String: Any]] = []

        func post(_ url: String, token: String?, json: Data) throws -> (Int, Data) {
            if down { throw URLError(.cannotConnectToHost) }
            let body = (try? JSONSerialization.jsonObject(with: json) as? [String: Any]) ?? [:]
            if url.hasSuffix("/client/v1/devices") {
                if registerCode != 201 { return (registerCode, Data()) }
                registrations += 1
                regBodies.append(body)
                return (201, Data(#"{"device":"0123456789abcdef","token":"tok"}"#.utf8))
            }
            if token != "tok" { return (401, Data()) }
            if url.hasSuffix("/client/v1/conflicts") { return (200, Data(#"{"devices":\#(conflicts)}"#.utf8)) }
            if reportCode != 204 { return (reportCode, Data()) }
            reports.append(body)
            return (204, Data())
        }
    }

    final class MemoryStore: UsageDeviceStore, @unchecked Sendable {
        var all: [String: [String: String]] = [:]
        func load() -> [String: [String: String]] { all }
        func save(_ all: [String: [String: String]]) { self.all = all }
    }

    final class Sim {
        let server: FakeServer
        var target: UsageTarget? = UsageTarget(server: "https://fl.example.com", enterprise: "Acme0001", username: "alice")
        var st = TunnelStatus()
        var now: Int64 = 1_796_000_030_000 // 30 s past a minute
        lazy var reporter = UsageReporter(status: { [unowned self] in st }, target: { [unowned self] in target }, http: server,
                                          device: UsageDevice(name: "iPhone (iPhone18,3)", platform: "ios", osVersion: "27.2", clientVersion: "1.0.2", systemID: "a1b2c3d4e5f60718"),
                                          store: MemoryStore(), clock: { [unowned self] in now })
        init(_ s: FakeServer, target: UsageTarget?? = .none) {
            server = s
            if case .some(let t) = target { self.target = t }
        }
        func connect() {
            st = TunnelStatus(state: .connected, node: Node(id: "node-1", name: "SH"))
            st.tunnelIp = "10.8.0.2"
        }
        func tick(_ rate: Int64) {
            now += 1000
            if st.state == .connected {
                st.rxBytes += rate; st.txBytes += rate / 10; st.rxRate = rate; st.txRate = rate / 10
            }
            if reporter.step() { reporter.upload() }
        }
    }

    func rxOf(_ reports: [[String: Any]]) -> (Int64, Int) {
        var rx: Int64 = 0, n = 0
        for r in reports {
            for run in r["samples"] as? [[String: Any]] ?? [] {
                for m in run["m"] as? [[Any]] ?? [] { rx += (m[0] as! NSNumber).int64Value; n += 1 }
            }
        }
        return (rx, n)
    }

    func eventsOf(_ reports: [[String: Any]]) -> [String] {
        reports.flatMap { ($0["events"] as? [[String: Any]] ?? []).map { $0["k"] as! String } }
    }

    func testSessionIsReportedExactly() {
        let f = FakeServer()
        let s = Sim(f)
        s.connect()
        s.tick(0)
        for _ in 0..<(12 * 60) { s.tick(1000) }
        s.st = TunnelStatus()
        for _ in 0..<5 { s.tick(0) }
        XCTAssertEqual(f.registrations, 1)
        let (rx, minutes) = rxOf(f.reports)
        XCTAssertEqual(rx, 12 * 60 * 1000)
        XCTAssertEqual(minutes, 13)
        XCTAssertEqual(eventsOf(f.reports), ["up", "down"])
        let up = (f.reports.first?["events"] as? [[String: Any]])?.first
        XCTAssertEqual(up?["node"] as? String, "node-1")
        XCTAssertEqual(up?["u"] as? String, "alice")
        XCTAssertNil(f.reports.first?["samples"])
        XCTAssertEqual(f.regBodies.first?["platform"] as? String, "ios")
    }

    func testBacklogIsSentAfterOutage() {
        let f = FakeServer()
        let s = Sim(f)
        s.connect()
        s.tick(0)
        f.down = true
        for _ in 0..<(30 * 60) { s.tick(500) }
        f.down = false
        for _ in 0..<(6 * 60) { s.tick(500) }
        let (rx, _) = rxOf(f.reports)
        let want: Int64 = 500 * 36 * 60
        XCTAssertTrue((want - 60 * 500...want).contains(rx), "delivered \(rx) of \(want)")
        XCTAssertLessThanOrEqual(s.reporter.queuedMinutes, 1)
    }

    func testStopsWhenReportingIsTurnedOff() {
        let f = FakeServer()
        let s = Sim(f)
        s.connect()
        for _ in 0..<10 { s.tick(100) }
        f.reportCode = 403
        for _ in 0..<(7 * 60) { s.tick(100) }
        XCTAssertTrue(s.reporter.isOff)
        XCTAssertEqual(s.reporter.queuedMinutes, 0)
    }

    func testNoTargetMeansNoReports() {
        let f = FakeServer()
        let s = Sim(f, target: .some(nil))
        s.connect()
        for _ in 0..<(6 * 60) { s.tick(100) }
        XCTAssertEqual(f.registrations, 0)
        XCTAssertTrue(f.reports.isEmpty)
    }

    func testRefusedRegistrationMeansOff() {
        let f = FakeServer()
        f.registerCode = 403
        let s = Sim(f)
        s.connect()
        for _ in 0..<10 { s.tick(100) }
        XCTAssertTrue(s.reporter.isOff)
        XCTAssertTrue(f.reports.isEmpty)
    }

    func testPlainHTTPOnlyForLocalTestServers() {
        let f = FakeServer()
        let s = Sim(f, target: .some(UsageTarget(server: "http://fl.example.com", enterprise: "A", username: "u")))
        s.connect()
        for _ in 0..<10 { s.tick(100) }
        XCTAssertEqual(f.registrations, 0)
    }

    func testQueueIsBounded() {
        let f = FakeServer()
        f.down = true
        let s = Sim(f)
        s.connect()
        for _ in 0..<((UsageReporter.maxQueue + 30) * 60) {
            s.now += 1000
            s.st.rxBytes += 10
            s.reporter.step()
        }
        XCTAssertEqual(s.reporter.queuedMinutes, UsageReporter.maxQueue)
    }

    func testFingerprintAndOneDevicePerAccount() throws {
        let f = FakeServer()
        let s = Sim(f)
        let alice = s.target!
        XCTAssertTrue(try s.reporter.conflicts(alice, node: "node-1").isEmpty)
        XCTAssertEqual(f.regBodies[0]["fingerprint"] as? String, UsageReporter.fingerprint("a1b2c3d4e5f60718", alice))
        XCTAssertEqual((f.regBodies[0]["fingerprint"] as? String)?.count, 64)
        _ = try s.reporter.conflicts(alice, node: "node-1")
        XCTAssertEqual(f.registrations, 1)
        var bob = alice
        bob.username = "bob"
        _ = try s.reporter.conflicts(bob, node: "node-1")
        XCTAssertEqual(f.registrations, 2)
        XCTAssertNotEqual(f.regBodies[1]["fingerprint"] as? String, f.regBodies[0]["fingerprint"] as? String)
        XCTAssertNil(UsageReporter.fingerprint("", alice))
        // Same formula as the other clients: sha256("id\nserver\nenterprise\nuser\n").
        XCTAssertEqual(UsageReporter.fingerprint("x", UsageTarget(server: "s", enterprise: "e", username: "u")), "eebfd4c64392ce835c8eef3afe10c2cb43215c46fc4411191da15d95b486b01c")
    }

    func testTookOverOnlyByARecentConnection() {
        let f = FakeServer()
        let s = Sim(f)
        let lost: Int64 = 1_796_000_000_000
        let noSleep: (Int64) -> Void = { _ in }
        XCTAssertNil(s.reporter.tookOver(node: "node-1", lostAt: lost, sleep: noSleep))
        let fmt = ISO8601DateFormatter()
        let old = fmt.string(from: Date(timeIntervalSince1970: Double(lost - 3_600_000) / 1000))
        f.conflicts = #"[{"name":"OLD-PC","platform":"windows","started_at":"\#(old)"}]"#
        XCTAssertNil(s.reporter.tookOver(node: "node-1", lostAt: lost, sleep: noSleep))
        let recent = "2026-12-01T00:00:00.123Z"
        let recentMs = UsageReporter.parseTime(recent)
        f.conflicts = #"[{"name":"MacBook","platform":"macos","started_at":"\#(recent)"}]"#
        XCTAssertEqual(s.reporter.tookOver(node: "node-1", lostAt: recentMs - 2_000, sleep: noSleep)?.name, "MacBook")
        // Stopping ends the check before the next poll.
        XCTAssertNil(s.reporter.tookOver(node: "node-1", lostAt: recentMs - 2_000, sleep: noSleep, stopped: { true }))
        s.target = nil
        XCTAssertNil(s.reporter.tookOver(node: "node-1", lostAt: lost, sleep: noSleep))
    }
}
