import XCTest
@testable import FabricLinkKit

/// Builds DNS replies for tests: the question of a query, then answer records.
final class ReplyBuilder {
    let id: Int, name: String, type: Int, rcode: Int, truncated: Bool
    private var records: [UInt8] = []
    private var count = 0

    init(_ id: Int, _ name: String, _ type: Int, rcode: Int = 0, truncated: Bool = false) {
        self.id = id; self.name = name; self.type = type; self.rcode = rcode; self.truncated = truncated
    }

    /// A record whose owner is a pointer to the question name (offset 12).
    @discardableResult
    func record(_ type: Int, _ ttl: Int64, _ data: [UInt8], owner: [UInt8] = [0xc0, 12]) -> ReplyBuilder {
        records += owner
        records += Self.u16(type); records += Self.u16(1)
        records += [UInt8(truncatingIfNeeded: ttl >> 24), UInt8(truncatingIfNeeded: ttl >> 16), UInt8(truncatingIfNeeded: ttl >> 8), UInt8(truncatingIfNeeded: ttl)]
        records += Self.u16(data.count); records += data
        count += 1
        return self
    }

    func build() -> [UInt8] {
        var out: [UInt8] = []
        out += Self.u16(id)
        out += Self.u16(0x8180 | rcode | (truncated ? 0x0200 : 0))
        out += Self.u16(1); out += Self.u16(count); out += Self.u16(0); out += Self.u16(0)
        out += Self.name(name)
        out += Self.u16(type); out += Self.u16(1)
        out += records
        return out
    }

    static func u16(_ v: Int) -> [UInt8] { [UInt8(truncatingIfNeeded: v >> 8), UInt8(truncatingIfNeeded: v)] }

    static func name(_ n: String) -> [UInt8] {
        var out: [UInt8] = []
        for l in n.split(separator: ".") {
            out.append(UInt8(l.utf8.count)); out += Array(l.utf8)
        }
        out.append(0)
        return out
    }
}

/// The code of the AppError `block` throws, or nil when it throws none.
func diagCode<T>(_ block: () throws -> T) -> String? {
    do {
        _ = try block()
        return nil
    } catch let e as AppError {
        return e.code
    } catch {
        return "unexpected: \(error)"
    }
}

/// Same cases as Android's DnsCodecTest.
final class DiagDnsCodecTests: XCTestCase {
    func testQueryHasQuestionAndEdns() throws {
        let q = try DnsCodec.buildQuery(id: 0x1234, name: "example.com.", type: DnsType.aaaa.code)
        XCTAssertEqual(0x12, q[0]); XCTAssertEqual(0x34, q[1])
        XCTAssertEqual(0x01, q[2]) // RD
        XCTAssertEqual(1, q[5]) // QDCOUNT
        XCTAssertEqual(1, q[11]) // ARCOUNT (OPT)
        let name = ReplyBuilder.name("example.com")
        XCTAssertEqual(name, Array(q[12..<12 + name.count]))
        XCTAssertEqual(28, q[12 + name.count + 1])
        // OPT: root, type 41, payload size 1232.
        let opt = Array(q[(q.count - 11)...])
        XCTAssertEqual(0, opt[0]); XCTAssertEqual(41, opt[2])
        XCTAssertEqual(DnsCodec.ednsSize, Int(opt[3]) << 8 | Int(opt[4]))
    }

    func testInvalidNamesAreRejected() {
        XCTAssertEqual("invalid_target", diagCode { try DnsCodec.buildQuery(id: 1, name: String(repeating: "a", count: 64) + ".com.", type: 1) })
        XCTAssertEqual("invalid_target", diagCode { try DnsCodec.buildQuery(id: 1, name: "a..b.", type: 1) })
    }

    func testQuestionFollowsTheDesktopRules() throws {
        var q = try DnsCodec.question(DnsRequest(target: "  example.com "))
        XCTAssertEqual("example.com.", q.name); XCTAssertEqual(.a, q.type)
        q = try DnsCodec.question(DnsRequest(target: "example.com.", type: .mx))
        XCTAssertEqual("example.com.", q.name); XCTAssertEqual(.mx, q.type)
        q = try DnsCodec.question(DnsRequest(target: "1.2.3.4"))
        XCTAssertEqual("4.3.2.1.in-addr.arpa.", q.name); XCTAssertEqual(.ptr, q.type)
        XCTAssertEqual("invalid_request", diagCode { try DnsCodec.question(DnsRequest(target: "1.2.3.4", type: .a)) })
        XCTAssertEqual("invalid_target", diagCode { try DnsCodec.question(DnsRequest(target: "not a host")) })
    }

    func testParsesEveryRecordType() throws {
        let r = ReplyBuilder(7, "example.com.", DnsType.a.code)
            .record(DnsType.a.code, 300, [192, 0, 2, 1])
            .record(DnsType.aaaa.code, 60, Ip.parse("2001:db8::1")!)
            .record(DnsType.cname.code, 5, ReplyBuilder.name("www.example.net"))
            .record(DnsType.ns.code, 5, [2, UInt8(ascii: "n"), UInt8(ascii: "s"), 0xc0, 12])
            .record(DnsType.ptr.code, 5, ReplyBuilder.name("host.example"))
            .record(DnsType.mx.code, 5, ReplyBuilder.u16(10) + ReplyBuilder.name("mail.example.com"))
            .record(DnsType.txt.code, 5, [2, UInt8(ascii: "h"), UInt8(ascii: "i"), 3, UInt8(ascii: "y"), UInt8(ascii: "o"), UInt8(ascii: "u")])
            .record(6, 5, [UInt8](repeating: 0, count: 22)) // SOA: skipped
            .build()
        let p = try DnsCodec.parseReply(r, id: 7, name: "example.com.", type: DnsType.a.code)
        XCTAssertEqual("NOERROR", p.rcode)
        XCTAssertEqual([
            DnsAnswer(name: "example.com.", type: "A", ttl: 300, value: "192.0.2.1"),
            DnsAnswer(name: "example.com.", type: "AAAA", ttl: 60, value: "2001:db8::1"),
            DnsAnswer(name: "example.com.", type: "CNAME", ttl: 5, value: "www.example.net."),
            DnsAnswer(name: "example.com.", type: "NS", ttl: 5, value: "ns.example.com."),
            DnsAnswer(name: "example.com.", type: "PTR", ttl: 5, value: "host.example."),
            DnsAnswer(name: "example.com.", type: "MX", ttl: 5, value: "10 mail.example.com."),
            DnsAnswer(name: "example.com.", type: "TXT", ttl: 5, value: "hi you"),
        ], p.answers)
    }

    func testRcodesAndLimits() throws {
        XCTAssertEqual("NXDOMAIN", try DnsCodec.parseReply(ReplyBuilder(1, "x.test.", 1, rcode: 3).build(), id: 1, name: "x.test", type: 1).rcode)
        XCTAssertEqual("REFUSED", try DnsCodec.parseReply(ReplyBuilder(1, "x.test.", 1, rcode: 5).build(), id: 1, name: "x.test.", type: 1).rcode)
        XCTAssertEqual("RCODE9", try DnsCodec.parseReply(ReplyBuilder(1, "x.test.", 1, rcode: 9).build(), id: 1, name: "x.test.", type: 1).rcode)
        let many = ReplyBuilder(1, "x.test.", 1)
        for i in 0..<60 { many.record(1, 1, [10, 0, 0, UInt8(i)]) }
        XCTAssertEqual(Limits.dnsMaxAnswers, try DnsCodec.parseReply(many.build(), id: 1, name: "x.test.", type: 1).answers.count)
        let long: [UInt8] = [255] + [UInt8](repeating: UInt8(ascii: "a"), count: 255)
        let txt = try DnsCodec.parseReply(ReplyBuilder(1, "x.test.", 16).record(16, 1, long + long + long).build(), id: 1, name: "x.test.", type: 16).answers[0].value
        XCTAssertEqual(Limits.dnsMaxText + 1, txt.count)
        XCTAssertTrue(txt.hasSuffix("…"))
    }

    func testMismatchedOrBrokenRepliesAreErrors() throws {
        let ok = ReplyBuilder(5, "a.test.", 1).record(1, 1, [1, 2, 3, 4]).build()
        func code(_ b: [UInt8], id: Int? = 5, name: String = "a.test.", type: Int = 1) -> String? {
            diagCode { try DnsCodec.parseReply(b, id: id, name: name, type: type) }
        }
        XCTAssertEqual("dns_error", code(ok, id: 6))
        XCTAssertEqual("dns_error", code(ok, name: "b.test."))
        XCTAssertEqual("dns_error", code(ok, type: 28))
        XCTAssertEqual("dns_error", code(Array(ok.prefix(ok.count - 2))))
        XCTAssertEqual("dns_error", code([UInt8](repeating: 0, count: 5)))
        // A query (QR clear) is not a response.
        XCTAssertEqual("dns_error", code(try DnsCodec.buildQuery(id: 5, name: "a.test.", type: 1)))
        // The system resolver's id is not checked.
        XCTAssertEqual(1, try DnsCodec.parseReply(ok, id: nil, name: "A.TEST.", type: 1).answers.count)
        // A pointer loop does not hang.
        var loop = ReplyBuilder(5, "a.test.", 5).record(5, 1, [0xc0, 0], owner: [0xc0, 12]).build()
        let at = loop.count - 2
        loop[at] = UInt8(truncatingIfNeeded: 0xc0 | (at >> 8)); loop[at + 1] = UInt8(truncatingIfNeeded: at)
        XCTAssertEqual("dns_error", code(loop, type: 5))
    }

    func testTruncationFlag() {
        XCTAssertTrue(DnsCodec.truncated(ReplyBuilder(1, "a.", 1, truncated: true).build()))
        XCTAssertFalse(DnsCodec.truncated(ReplyBuilder(1, "a.", 1).build()))
        XCTAssertNil(DnsCodec.id([0]))
    }
}
