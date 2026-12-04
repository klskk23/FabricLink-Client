import XCTest
@testable import FabricLinkKit

final class FailureMarkerTests: XCTestCase {
    final class Memory: MarkerStore, @unchecked Sendable {
        var items: [String: String] = [:]
        func get(_ account: String) -> String? { items[account] }
        func set(_ value: String, for account: String) throws { items[account] = value }
        func delete(_ account: String) { items[account] = nil }
    }

    func testPermanentFailuresAreRememberedPerProfileAccountAndPassword() {
        let m = FailureMarker(store: Memory())
        let k = FailureMarker.key(profile: "client\n", username: "alice", password: "wrong")
        m.record(TunnelError("connection_lost", "x"), key: k)
        XCTAssertNil(m.failure(for: k), "a failure retrying can fix is not remembered")
        m.record(TunnelError("auth_failed", "bad password"), key: k)
        XCTAssertEqual(m.failure(for: k)?.code, "auth_failed")
        // A new password (or profile, or account) is tried again.
        XCTAssertNil(m.failure(for: FailureMarker.key(profile: "client\n", username: "alice", password: "right")))
        m.record(TunnelError("in_use_elsewhere", "kicked", detail: "Pixel 8"), key: k)
        XCTAssertEqual(m.failure(for: k)?.detail, "Pixel 8")
        m.clear()
        XCTAssertNil(m.failure(for: k))
    }
}
