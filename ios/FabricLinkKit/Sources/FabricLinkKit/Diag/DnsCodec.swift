import Foundation

/// DNS messages: one-question queries (with EDNS0) and the answer section of replies.
public enum DnsCodec {
    private static let classIN = 1
    private static let typeOPT = 41
    public static let ednsSize = 1232

    private static let rcodes = [0: "NOERROR", 1: "FORMERR", 2: "SERVFAIL", 3: "NXDOMAIN", 4: "NOTIMP", 5: "REFUSED"]

    public static func typeName(_ code: Int) -> String { DnsType(rawValue: code)?.name ?? "TYPE\(code)" }

    /// The query name and type of `req`, as the desktop: an IP is looked up as PTR only; no type means PTR for an IP, else A.
    public static func question(_ req: DnsRequest) throws -> (name: String, type: DnsType) {
        let target = try Ip.normalizeTarget(req.target)
        let ip = Ip.parse(target)
        let type = req.type ?? (ip != nil ? .ptr : .a)
        if let ip = ip {
            if type != .ptr { throw AppError(DiagCodes.invalidRequest, "an IP address can only be looked up as PTR") }
            return (Ip.reverseName(ip), type)
        }
        return (target.hasSuffix(".") ? target : target + ".", type)
    }

    /// A recursive query for `name` (absolute or relative) with an EDNS0 OPT record.
    public static func buildQuery(id: Int, name: String, type: Int) throws -> [UInt8] {
        var out: [UInt8] = []
        func u16(_ v: Int) { out.append(UInt8(truncatingIfNeeded: v >> 8)); out.append(UInt8(truncatingIfNeeded: v)) }
        u16(id & 0xffff)
        u16(0x0100) // RD
        u16(1); u16(0); u16(0); u16(1)
        try writeName(&out, name)
        u16(type); u16(classIN)
        // OPT: root name, type, UDP payload size, extended rcode/version/flags, no data.
        out.append(0)
        u16(typeOPT); u16(ednsSize); u16(0); u16(0); u16(0)
        return out
    }

    private static func writeName(_ out: inout [UInt8], _ name: String) throws {
        let trimmed = name.hasSuffix(".") ? String(name.dropLast()) : name
        var total = 1
        if !trimmed.isEmpty {
            for label in trimmed.split(separator: ".", omittingEmptySubsequences: false) {
                // Like Java's US-ASCII encoder: a character outside ASCII becomes "?".
                let bytes = label.unicodeScalars.map { $0.isASCII ? UInt8($0.value) : 0x3f }
                if bytes.isEmpty || bytes.count > 63 { throw AppError(DiagCodes.invalidTarget, "\(name) is not a valid DNS name") }
                total += bytes.count + 1
                out.append(UInt8(bytes.count))
                out.append(contentsOf: bytes)
            }
        }
        if total > 255 { throw AppError(DiagCodes.invalidTarget, "\(name) is not a valid DNS name") }
        out.append(0)
    }

    public static func id(_ reply: [UInt8]) -> Int? { reply.count >= 2 ? u16(reply, 0) : nil }

    /// The TC bit: the answer did not fit into the UDP reply.
    public static func truncated(_ reply: [UInt8]) -> Bool { reply.count >= 12 && reply[2] & 0x02 != 0 }

    public struct Reply: Equatable, Sendable {
        public var rcode: String
        public var answers: [DnsAnswer]
    }

    /// Checks that `reply` answers the query (`id` unless nil, `name`, `type`) and returns its rcode
    /// and the A, AAAA, CNAME, MX, TXT, NS and PTR records of the answer section.
    public static func parseReply(_ reply: [UInt8], id: Int?, name: String, type: Int) throws -> Reply {
        let bad = { AppError(DiagCodes.dnsError, "the server sent an invalid response") }
        if reply.count < 12 { throw bad() }
        let flags = u16(reply, 2)
        if (id != nil && u16(reply, 0) != id) || flags & 0x8000 == 0 { throw bad() }
        let qd = u16(reply, 4)
        let an = u16(reply, 6)
        var r = Reader(b: reply, pos: 12)
        do {
            if qd < 1 { throw AppError(DiagCodes.dnsError, "the response does not match the question") }
            let qname = try r.name()
            let qtype = try r.u16()
            _ = try r.u16()
            let want = name.hasSuffix(".") ? name : name + "."
            if qname.lowercased() != want.lowercased() || qtype != type {
                throw AppError(DiagCodes.dnsError, "the response does not match the question")
            }
            for _ in 0..<(qd - 1) { _ = try r.name(); _ = try r.u16(); _ = try r.u16() }
            let rc = flags & 0x0f
            var answers: [DnsAnswer] = []
            for _ in 0..<an {
                if answers.count >= Limits.dnsMaxAnswers { break }
                let owner = try r.name()
                let rtype = try r.u16()
                _ = try r.u16() // class
                let ttl = try r.u32()
                let len = try r.u16()
                let start = r.pos
                if start + len > reply.count { throw bad() }
                var value: String?
                switch rtype {
                case DnsType.a.code:
                    if len != 4 { throw bad() }
                    value = Ip.format(Array(reply[start..<start + 4]))
                case DnsType.aaaa.code:
                    if len != 16 { throw bad() }
                    value = Ip.format(Array(reply[start..<start + 16]))
                case DnsType.cname.code, DnsType.ns.code, DnsType.ptr.code:
                    var rr = Reader(b: reply, pos: start)
                    value = try rr.name()
                case DnsType.mx.code:
                    var rr = Reader(b: reply, pos: start)
                    let pref = try rr.u16()
                    let host = try rr.name()
                    value = "\(pref) \(host)"
                case DnsType.txt.code:
                    var parts: [String] = []
                    var p = start
                    while p < start + len {
                        let n = Int(reply[p])
                        if p + 1 + n > start + len { throw bad() }
                        parts.append(String(decoding: reply[(p + 1)..<(p + 1 + n)], as: UTF8.self))
                        p += 1 + n
                    }
                    value = truncateText(parts.joined(separator: " "))
                default:
                    value = nil
                }
                r.pos = start + len
                if let value = value { answers.append(DnsAnswer(name: owner, type: typeName(rtype), ttl: ttl, value: value)) }
            }
            return Reply(rcode: rcodes[rc] ?? "RCODE\(rc)", answers: answers)
        } catch is OutOfBounds {
            throw bad()
        }
    }

    /// At most `Limits.dnsMaxText` UTF-16 units, then "…".
    private static func truncateText(_ s: String) -> String {
        if s.utf16.count <= Limits.dnsMaxText { return s }
        var out = String.UnicodeScalarView()
        var units = 0
        for c in s.unicodeScalars {
            units += UTF16.width(c)
            if units > Limits.dnsMaxText { break }
            out.append(c)
        }
        return String(out) + "…"
    }

    private static func u16(_ b: [UInt8], _ at: Int) -> Int { Int(b[at]) << 8 | Int(b[at + 1]) }

    private struct OutOfBounds: Error {}

    private struct Reader {
        let b: [UInt8]
        var pos: Int

        mutating func u8() throws -> Int {
            if pos >= b.count { throw OutOfBounds() }
            defer { pos += 1 }
            return Int(b[pos])
        }

        mutating func u16() throws -> Int {
            let hi = try u8()
            let lo = try u8()
            return hi << 8 | lo
        }

        mutating func u32() throws -> Int64 {
            let hi = Int64(try u16())
            let lo = Int64(try u16())
            return hi << 16 | lo
        }

        /// A possibly compressed name, absolute with a trailing dot ("." for the root).
        mutating func name() throws -> String {
            var sb = ""
            var p = pos
            var jumped = false
            var jumps = 0
            while true {
                if p >= b.count { throw OutOfBounds() }
                let len = Int(b[p])
                if len == 0 {
                    if !jumped { pos = p + 1 }
                    return sb.isEmpty ? "." : sb
                } else if len & 0xc0 == 0xc0 {
                    jumps += 1
                    if p + 1 >= b.count || jumps > 32 { throw OutOfBounds() }
                    if !jumped { pos = p + 2 }
                    jumped = true
                    p = (len & 0x3f) << 8 | Int(b[p + 1])
                } else if len & 0xc0 != 0 {
                    throw OutOfBounds()
                } else {
                    if p + 1 + len > b.count { throw OutOfBounds() }
                    for c in b[(p + 1)...(p + len)] {
                        if c == 0x2e || c == 0x5c { sb += "\\" }
                        if c >= 0x21 && c <= 0x7e {
                            sb.unicodeScalars.append(Unicode.Scalar(c))
                        } else {
                            let d = String(c)
                            sb += "\\" + String(repeating: "0", count: 3 - d.count) + d
                        }
                    }
                    sb += "."
                    p += 1 + len
                }
            }
        }
    }
}
