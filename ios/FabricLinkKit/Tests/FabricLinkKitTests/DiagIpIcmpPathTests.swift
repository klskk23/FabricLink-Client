import XCTest
@testable import FabricLinkKit

/// Same cases as Android's IpTest, IcmpTest, PingSummaryTest and PathTest.
final class DiagIpIcmpPathTests: XCTestCase {
    private func v4(_ s: String) -> [UInt8] { Ip.parse(s)! }

    // MARK: Ip

    func testParsesAndFormatsLiterals() {
        XCTAssertEqual([192, 0, 2, 1], Ip.parse("192.0.2.1"))
        for bad in ["192.0.2", "192.0.2.256", "01.2.3.4", "1.2.3.4.5", "a.b.c.d", "", "1::2::3", "12345::", "1:2:3:4:5:6:7:8:9", "example.com"] {
            XCTAssertNil(Ip.parse(bad), bad)
        }
        let cases = [
            "2001:db8::1": "2001:db8::1",
            "2001:0DB8:0000:0000:0000:0000:0000:0001": "2001:db8::1",
            "::": "::",
            "::1": "::1",
            "fe80::1%wlan0": "fe80::1",
            "1:0:0:2:0:0:0:3": "1:0:0:2::3",
            "1:0:2:0:3:0:4:0": "1:0:2:0:3:0:4:0",
            "::ffff:192.0.2.1": "::ffff:c000:201",
        ]
        for (input, out) in cases { XCTAssertEqual(out, Ip.format(Ip.parse(input)!), input) }
    }

    func testReverseNames() {
        XCTAssertEqual("1.2.0.192.in-addr.arpa.", Ip.reverseName(v4("192.0.2.1")))
        XCTAssertEqual("1.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.8.b.d.0.1.0.0.2.ip6.arpa.", Ip.reverseName(Ip.parse("2001:db8::1")!))
    }

    func testTargets() throws {
        XCTAssertEqual("example.com", try Ip.normalizeTarget(" example.com "))
        XCTAssertEqual("2001:db8::1", try Ip.normalizeTarget("[2001:db8::1]"))
        for bad in ["", "   ", "a b", "-x.com", "a..b", String(repeating: "a", count: 64) + ".com", String(repeating: "x", count: 254)] {
            XCTAssertEqual("invalid_target", diagCode { try Ip.normalizeTarget(bad) }, bad)
        }
    }

    func testPrefixes() {
        let p = v4("10.8.0.0")
        XCTAssertTrue(Ip.inPrefix(v4("10.8.3.4"), p, 16))
        XCTAssertFalse(Ip.inPrefix(v4("10.9.0.1"), p, 16))
        XCTAssertTrue(Ip.inPrefix(v4("203.0.113.9"), v4("0.0.0.0"), 0))
        XCTAssertTrue(Ip.inPrefix(v4("10.8.0.1"), v4("10.8.0.0"), 31))
        XCTAssertFalse(Ip.inPrefix(v4("10.8.0.2"), v4("10.8.0.0"), 31))
        XCTAssertFalse(Ip.inPrefix(Ip.parse("::1")!, p, 0))
    }

    // MARK: Icmp

    func testEchoRequests() {
        let v4 = Icmp.echoRequest(v6: false, id: 0x1234, seq: 7, data: Icmp.payload(4))
        XCTAssertEqual([8, 0], Array(v4[0..<2]))
        XCTAssertEqual([0x12, 0x34, 0, 7, UInt8(ascii: "a"), UInt8(ascii: "b"), UInt8(ascii: "c"), UInt8(ascii: "d")], Array(v4[4..<12]))
        XCTAssertEqual(0, Icmp.checksum(v4)) // a valid checksum sums to zero
        let v6 = Icmp.echoRequest(v6: true, id: 1, seq: 0x0102, data: [])
        XCTAssertEqual(128, v6[0])
        XCTAssertEqual(0, v6[2] | v6[3]) // the kernel fills the ICMPv6 checksum
        XCTAssertEqual(0x0102, Icmp.requestSeq(v6: true, v6))
        XCTAssertEqual(23, Set(Icmp.payload(30)).count)
    }

    func testChecksumOddLength() {
        // RFC 1071 example words 0001 f203 f4f5 f6f7 sum to ddf2 (after the carry), checksum 220d.
        XCTAssertEqual(0x220d, Icmp.checksum([0x00, 0x01, 0xf2, 0x03, 0xf4, 0xf5, 0xf6, 0xf7]))
        XCTAssertEqual(0xfffe, Icmp.checksum([0x00, 0x01]))
        XCTAssertEqual(0xfeff, Icmp.checksum([0x01]))
    }

    func testRepliesAndQuotedRequests() {
        let reply4: [UInt8] = [0, 0, 0, 0, 0, 9, 0x01, 0x02]
        XCTAssertEqual(0x0102, Icmp.replySeq(v6: false, reply4))
        XCTAssertNil(Icmp.replySeq(v6: true, reply4))
        XCTAssertNil(Icmp.replySeq(v6: false, reply4, len: 6))
        XCTAssertEqual(5, Icmp.replySeq(v6: true, [129, 0, 0, 0, 0, 0, 0, 5]))
        XCTAssertNil(Icmp.requestSeq(v6: false, reply4))
        XCTAssertEqual(3, Icmp.requestSeq(v6: false, Icmp.echoRequest(v6: false, id: 1, seq: 3, data: [UInt8](repeating: 0, count: 8))))
    }

    private func extErr(_ origin: UInt8, _ type: UInt8, _ code: UInt8, _ family: Int, _ addr: [UInt8], _ order: Icmp.ByteOrder) -> [UInt8] {
        func int(_ v: Int, _ n: Int) -> [UInt8] {
            let be = (0..<n).map { UInt8(truncatingIfNeeded: v >> (8 * (n - 1 - $0))) }
            return order == .bigEndian ? be : be.reversed()
        }
        var b: [UInt8] = []
        b += int(113, 4) // EHOSTUNREACH
        b += [origin, type, code, 0]
        b += int(0, 4); b += int(0, 4)
        b += int(family, 2); b += int(0, 2)
        if family == 10 { b += int(0, 4) }
        b += addr
        b += [UInt8](repeating: 0, count: (family == 10 ? 16 + 28 : 16 + 16) - b.count)
        return b
    }

    func testExtendedErrors() {
        for order in [Icmp.ByteOrder.littleEndian, .bigEndian] {
            let e4 = Icmp.parseExtendedError(extErr(2, 11, 0, 2, [10, 0, 0, 1], order), order: order)!
            XCTAssertEqual(113, e4.errno)
            XCTAssertEqual("10.0.0.1", Ip.format(e4.offender!))
            XCTAssertEqual(.ttlExceeded, Icmp.errorStatus(e4))
            let e6 = Icmp.parseExtendedError(extErr(3, 1, 4, 10, Ip.parse("2001:db8::9")!, order), order: order)!
            XCTAssertEqual("2001:db8::9", Ip.format(e6.offender!))
            XCTAssertEqual(.unreachable, Icmp.errorStatus(e6))
        }
        XCTAssertEqual(.ttlExceeded, Icmp.errorStatus(Icmp.ExtendedError(errno: 0, origin: 3, type: 3, code: 0, offender: nil)))
        XCTAssertEqual(.unreachable, Icmp.errorStatus(Icmp.ExtendedError(errno: 0, origin: 2, type: 3, code: 1, offender: nil)))
        XCTAssertEqual(.error, Icmp.errorStatus(Icmp.ExtendedError(errno: 90, origin: 1, type: 0, code: 0, offender: nil))) // local (EMSGSIZE)
        XCTAssertEqual(.error, Icmp.errorStatus(Icmp.ExtendedError(errno: 0, origin: 2, type: 12, code: 0, offender: nil)))
        XCTAssertNil(Icmp.parseExtendedError([UInt8](repeating: 0, count: 8)))
        XCTAssertNil(Icmp.parseExtendedError([UInt8](repeating: 0, count: 16))!.offender)
    }

    // MARK: PingSummary

    func testSummaryMath() {
        let s = PingSummary.of([
            PingReply(seq: 1, status: .reply, rttMs: 10.0),
            PingReply(seq: 2, status: .timeout),
            PingReply(seq: 3, status: .reply, rttMs: 30.5),
            PingReply(seq: 4, status: .reply, rttMs: 2.25),
            PingReply(seq: 5, status: .unreachable, rttMs: 4.0), // an error's round trip is not a reply
            PingReply(seq: 6, status: .reply, rttMs: 20.0),
        ])
        XCTAssertEqual(6, s.sent)
        XCTAssertEqual(4, s.received)
        XCTAssertEqual(33.333, s.lossPercent)
        XCTAssertEqual(2.25, s.minMs)
        XCTAssertEqual(30.5, s.maxMs)
        XCTAssertEqual(15.688, s.avgMs)
        let none = PingSummary.of([PingReply(seq: 1, status: .timeout)])
        XCTAssertEqual(100.0, none.lossPercent)
        XCTAssertEqual(0.0, none.minMs)
        XCTAssertEqual(0.0, none.avgMs)
        XCTAssertEqual(PingSummary(), PingSummary.of([]))
    }

    func testLimits() {
        XCTAssertNil(pingProblem(PingRequest(target: "x")))
        XCTAssertNil(pingProblem(PingRequest(target: "x", count: 0, continuous: true)))
        XCTAssertTrue(pingProblem(PingRequest(target: "x", count: 101))!.contains("count"))
        XCTAssertTrue(pingProblem(PingRequest(target: "x", intervalMs: 199))!.contains("interval"))
        XCTAssertTrue(pingProblem(PingRequest(target: "x", size: 1401))!.contains("size"))
        XCTAssertTrue(pingProblem(PingRequest(target: "x", timeoutMs: 5001))!.contains("timeout"))
    }

    // MARK: Path

    private lazy var vpn = NetInfo(iface: "tun0", routes: [
        RouteEntry(v4("0.0.0.0"), 0),
        RouteEntry(v4("10.8.0.0"), 24),
        RouteEntry(v4("198.51.100.0"), 24, .throw),
        RouteEntry(Ip.parse("::")!, 0, .unreachable),
    ])
    private lazy var local = NetInfo(iface: "wlan0", routes: [RouteEntry(v4("0.0.0.0"), 0)])

    func testSystemRoutingFollowsTheVpnRoutes() throws {
        let nets = Networks(vpn: vpn, local: local)
        XCTAssertEqual(PathDecision(DiagPath(.tunnel, iface: "tun0"), .none), try decidePath(v4("1.1.1.1"), .auto, nets))
        // An excluded route leaves the VPN.
        XCTAssertEqual(DiagPath(.local, iface: "wlan0"), try decidePath(v4("198.51.100.7"), .auto, nets).path)
        // A blocked family is neither.
        XCTAssertEqual(DiagPath(.unknown), try decidePath(Ip.parse("2001:db8::1")!, .auto, nets).path)
        // Split tunnel: only the pushed routes go through the VPN.
        var splitVpn = vpn
        splitVpn.routes = [RouteEntry(v4("10.8.0.0"), 16)]
        let split = Networks(vpn: splitVpn, local: local)
        XCTAssertEqual(.tunnel, try decidePath(v4("10.8.9.9"), .auto, split).path.kind)
        XCTAssertEqual(DiagPath(.local, iface: "wlan0"), try decidePath(v4("1.1.1.1"), .auto, split).path)
        // No VPN: the local network; no network at all: unknown.
        XCTAssertEqual(DiagPath(.local, iface: "wlan0"), try decidePath(v4("1.1.1.1"), .auto, Networks(vpn: nil, local: local)).path)
        XCTAssertEqual(DiagPath(.unknown), try decidePath(v4("1.1.1.1"), .auto, Networks(vpn: nil, local: nil)).path)
    }

    func testForcedRoutesBindAndFailWithoutTheirNetwork() throws {
        let nets = Networks(vpn: vpn, local: local)
        XCTAssertEqual(PathDecision(DiagPath(.local, iface: "wlan0", forced: true), .local), try decidePath(v4("1.1.1.1"), .local, nets))
        XCTAssertEqual(PathDecision(DiagPath(.tunnel, iface: "tun0", forced: true), .vpn), try decidePath(v4("198.51.100.7"), .tunnel, nets))
        let noVpn = Networks(vpn: nil, local: local), noLocal = Networks(vpn: vpn, local: nil)
        XCTAssertEqual("not_connected", diagCode { try decidePath(v4("1.1.1.1"), .tunnel, noVpn) })
        XCTAssertEqual("no_local_network", diagCode { try decidePath(v4("1.1.1.1"), .local, noLocal) })
    }

    func testLongestPrefixWins() {
        let routes = [RouteEntry(v4("0.0.0.0"), 0, .throw), RouteEntry(v4("10.0.0.0"), 8), RouteEntry(v4("10.1.0.0"), 16, .throw)]
        XCTAssertEqual(.unicast, vpnRouteType(routes, v4("10.2.0.1")))
        XCTAssertEqual(.throw, vpnRouteType(routes, v4("10.1.0.1")))
        XCTAssertEqual(.throw, vpnRouteType(routes, v4("8.8.8.8")))
        XCTAssertNil(vpnRouteType(routes, Ip.parse("::1")!))
    }
}
