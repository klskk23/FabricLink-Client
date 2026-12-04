@testable import FabricLinkKit
import XCTest

final class Ipv6RejectTests: XCTestCase {
    /// An IPv6 packet from fd00::8 to 2606:4700:4700::1111 with `next` and `payload`.
    private func packet(next: UInt8 = 6, payload: [UInt8] = [0x12, 0x34, 0x01, 0xbb], dst: [UInt8]? = nil, src: [UInt8]? = nil) -> [UInt8] {
        var p: [UInt8] = [0x60, 0, 0, 0, UInt8(payload.count >> 8), UInt8(payload.count & 0xff), next, 64]
        p += src ?? Ip.parse("fd00::8")!
        p += dst ?? Ip.parse("2606:4700:4700::1111")!
        return p + payload
    }

    func testRepliesNoRouteFromTheUnreachableAddress() throws {
        let req = packet()
        let r = try XCTUnwrap(Ipv6Reject.reply(to: req))
        XCTAssertEqual(r[0] >> 4, 6)
        XCTAssertEqual(Int(r[4]) << 8 | Int(r[5]), r.count - 40)
        XCTAssertEqual(r[6], 58)
        XCTAssertEqual(Array(r[8..<24]), Ip.parse("2606:4700:4700::1111"))
        XCTAssertEqual(Array(r[24..<40]), Ip.parse("fd00::8"))
        XCTAssertEqual(Array(r[40..<42]), [1, 0])
        XCTAssertEqual(Array(r[48...]), req)
        // The checksum verifies: summing again over pseudo-header and message gives 0.
        XCTAssertEqual(Ipv6Reject.checksum(src: Array(r[8..<24]), dst: Array(r[24..<40]), Array(r[40...])), 0)
    }

    func testQuotesAtMostTheMinimumMTU() throws {
        let r = try XCTUnwrap(Ipv6Reject.reply(to: packet(payload: [UInt8](repeating: 7, count: 1400))))
        XCTAssertEqual(r.count, 1280)
    }

    func testNoReply() {
        XCTAssertNil(Ipv6Reject.reply(to: [0x45] + [UInt8](repeating: 0, count: 59)), "IPv4")
        XCTAssertNil(Ipv6Reject.reply(to: Array(packet().prefix(39))), "truncated")
        XCTAssertNil(Ipv6Reject.reply(to: packet(next: 58, payload: [1, 0, 0, 0])), "ICMPv6 error")
        XCTAssertNil(Ipv6Reject.reply(to: packet(dst: Ip.parse("ff02::fb"))), "multicast")
        XCTAssertNil(Ipv6Reject.reply(to: packet(src: Ip.parse("::"))), "unspecified source")
        XCTAssertNotNil(Ipv6Reject.reply(to: packet(next: 58, payload: [128, 0, 0, 0])), "echo request is answered")
    }
}
