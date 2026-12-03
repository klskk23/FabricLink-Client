import XCTest
@testable import FabricLinkKit

/// Same cases as Android's DenylistTest, PolicyTest and ValidateTest.
final class PolicyTests: XCTestCase {
    func testDenylistLines() {
        let cases: [(String, [Int])] = [
            ("client\ndev tun\nauth-user-pass\nverb 3\n", []),
            ("script-security 1\nscript-security 3\n", []),
            ("up /tmp/x.sh\n--down y\n", [1, 2]),
            ("<ca>\nup inside-pem-is-ignored\n</ca>\nca /etc/ca.pem\n", [4]),
            ("tls-auth 1\nauth-user-pass /etc/p.txt\nplugin a.so\n", [2, 3]),
            ("<connection>\nremote a 1194\nup /x\n</connection>\n", [3]),
            ("<CA>\nup x\n</CA>\r\nUP y\r\n", [4]),
            ("<tls-crypt>\nlog /x\n</tls-crypt>\nmanagement 127.0.0.1 7505\n", [4]),
        ]
        for (input, want) in cases {
            XCTAssertEqual(Denylist.check(input).map(\.line), want, input)
        }
        XCTAssertEqual(Denylist.check("up /x\n")[0].description, "line 1: up (runs a program)")
    }

    func testBackoff() {
        XCTAssertEqual((1...8).map(backoffMillis), [1000, 2000, 4000, 8000, 16000, 30000, 30000, 30000])
    }

    func testEvents() {
        XCTAssertEqual(classifyEvent("CONNECTED", fatal: false, info: "x"), .connected)
        XCTAssertEqual(classifyEvent("RECONNECTING", fatal: false, info: ""), .reconnecting)
        XCTAssertEqual(classifyEvent("TRANSPORT_ERROR", fatal: false, info: "timeout"), EventEffect.none)
        XCTAssertEqual(classifyEvent("AUTH_FAILED", fatal: true, info: "bad"),
                       .fatal(TunnelError("auth_failed", "the server rejected the username or password")))
        guard case .fatal(let e) = classifyEvent("DYNAMIC_CHALLENGE", fatal: true, info: "") else { return XCTFail() }
        XCTAssertEqual(e.code, "unsupported_auth")
        XCTAssertEqual(classifyEvent("CERT_VERIFY_FAIL", fatal: true, info: " no peer "),
                       .fatal(TunnelError("openvpn_error", "CERT_VERIFY_FAIL: no peer")))
        XCTAssertEqual(classifyEvent("CLIENT_HALT", fatal: true, info: ""), .fatal(TunnelError("openvpn_error", "CLIENT_HALT")))
    }

    func testRates() {
        let m = RateMeter()
        XCTAssertEqual(m.sample(rx: 100, tx: 50, nowMs: 0), .init(rxBytes: 100, txBytes: 50, rxRate: nil, txRate: nil))
        XCTAssertEqual(m.sample(rx: 200, tx: 60, nowMs: 400), .init(rxBytes: 200, txBytes: 60, rxRate: nil, txRate: nil))
        XCTAssertEqual(m.sample(rx: 1100, tx: 550, nowMs: 1000), .init(rxBytes: 1100, txBytes: 550, rxRate: 1000, txRate: 500))
        XCTAssertEqual(m.sample(rx: 10, tx: 5, nowMs: 2000), .init(rxBytes: 10, txBytes: 5, rxRate: nil, txRate: nil))
        XCTAssertEqual(m.sample(rx: 4010, tx: 5, nowMs: 2500), .init(rxBytes: 4010, txBytes: 5, rxRate: 8000, txRate: 0))
    }

    private func req(profile: String = "client\nremote example.invalid 1194\n", user: String = "u", pass: String = "secret-pw") -> ConnectRequest {
        ConnectRequest(profile: profile, username: user, password: pass, node: Node(id: "n1", name: "Node 1"))
    }

    func testValidate() {
        XCTAssertNil(validate(req()))
        let e = validate(req(profile: "client\nup /bin/sh\n"))
        XCTAssertEqual(e?.code, "profile_rejected")
        XCTAssertEqual(e?.message, "profile contains a forbidden directive: line 2: up (runs a program)")
        XCTAssertEqual(validate(req(profile: " \n"))?.code, "invalid_request")
        XCTAssertEqual(validate(req(user: ""))?.code, "invalid_request")
        XCTAssertEqual(validate(req(user: "a\nb"))?.code, "invalid_request")
        XCTAssertEqual(validate(req(pass: "p\r"))?.code, "invalid_request")
        XCTAssertEqual(validate(req(pass: "p\0"))?.code, "invalid_request")
        XCTAssertNil(validate(req(pass: "")))
        XCTAssertFalse(req().description.contains("secret-pw"))
    }

    func testLogBuffer() {
        let b = LogBuffer(max: 3, clock: { 7 })
        for i in 1...5 { b.add("l\(i)") }
        XCTAssertEqual(b.lastSeq, 5)
        XCTAssertEqual(b.tail(10).map(\.line), ["l3", "l4", "l5"])
        XCTAssertEqual(b.after(3).map(\.seq), [4, 5])
        XCTAssertEqual(b.after(0, limit: 1).map(\.line), ["l3"])
    }
}

final class SharedTests: XCTestCase {
    func testNetworkChanges() {
        let t = NetworkChangeTracker()
        XCTAssertFalse(t.update("wifi")) // baseline
        XCTAssertFalse(t.update("wifi"))
        XCTAssertTrue(t.update("cell"))
        XCTAssertFalse(t.update(nil))
        XCTAssertTrue(t.update("cell")) // back after a loss
        XCTAssertFalse(NetworkChangeTracker().update(nil))
    }

    func testTunnelConfigRoundTrip() throws {
        let c = TunnelConfig(profile: "client\n", node: Node(id: "n1", name: "SG"), username: "alice", passwordAccount: "pw:1")
        XCTAssertEqual(TunnelConfig(providerConfiguration: try c.providerConfiguration()), c)
        XCTAssertNil(TunnelConfig(providerConfiguration: nil))
    }

    func testProfilesParsing() throws {
        let body = #"{"enterprise":"Acme","telemetry":true,"migration":{"base_url":"https://new.example.com/"},"nodes":[{"id":"a","name":"SG","type":"openvpn","config":"client","updated_at":"t"},{"id":"b","name":"W","type":"wireguard","config":"x","updated_at":"t"}]}"#
        let p = try ClientAPI.parseProfiles(Data(body.utf8))
        XCTAssertEqual(p.nodes.map(\.id), ["a"])
        XCTAssertEqual(p.migrationBaseURL, "https://new.example.com")
        XCTAssertTrue(p.telemetry)
        XCTAssertThrowsError(try ClientAPI.parseProfiles(Data("{}".utf8)))
        XCTAssertThrowsError(try ClientAPI.normalizeBase("http://x.example.com"))
        XCTAssertEqual(try ClientAPI.normalizeBase(" https://x.example.com// "), "https://x.example.com")
        let e = ClientAPI.errorFor(status: 404, body: Data(#"{"error":{"code":"enterprise_not_found","message":"no"}}"#.utf8), retryAfter: nil)
        XCTAssertEqual(e.code, "enterprise_not_found")
        XCTAssertEqual(ClientAPI.errorFor(status: 429, body: Data(), retryAfter: " 1800").retryAfterSeconds, 1800)
    }
}

final class ErrorBridgeTests: XCTestCase {
    func testTunnelErrorCrossesAsNSError() {
        let e = TunnelError("in_use_elsewhere", "taken over", detail: "Pixel 8")
        XCTAssertEqual(TunnelError(nsError: e.nsError), e)
        XCTAssertEqual(TunnelError(nsError: TunnelError("auth_failed", "x").nsError)?.detail, nil)
        XCTAssertNil(TunnelError(nsError: NSError(domain: "NEVPNConnectionErrorDomain", code: 1)))
        XCTAssertNil(TunnelError(nsError: nil))
    }
}
