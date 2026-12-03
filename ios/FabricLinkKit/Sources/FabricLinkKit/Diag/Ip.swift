import Foundation

/// IP literals without touching DNS.
public enum Ip {
    /// 4 or 16 bytes for an IPv4 or IPv6 literal (an IPv6 zone such as "%en0" is ignored), else nil.
    public static func parse(_ text: String) -> [UInt8]? {
        var s = text.trimmingCharacters(in: .whitespacesAndNewlines)
        if s.contains(":") {
            if let zone = s.firstIndex(of: "%"), zone > s.startIndex { s = String(s[..<zone]) }
            return parse6(s)
        }
        return parse4(s)
    }

    private static func isDigit(_ c: UInt8) -> Bool { c >= 0x30 && c <= 0x39 }

    private static func isHex(_ c: UInt8) -> Bool { isDigit(c) || (c >= 0x61 && c <= 0x66) || (c >= 0x41 && c <= 0x46) }

    private static func parse4<S: StringProtocol>(_ s: S) -> [UInt8]? {
        let parts = s.split(separator: ".", omittingEmptySubsequences: false)
        if parts.count != 4 { return nil }
        var out = [UInt8](repeating: 0, count: 4)
        for (i, p) in parts.enumerated() {
            let d = Array(p.utf8)
            if d.isEmpty || d.count > 3 || !d.allSatisfy(isDigit) { return nil }
            if d.count > 1 && d[0] == 0x30 { return nil } // no octal-looking forms
            let v = d.reduce(0) { $0 * 10 + Int($1 - 0x30) }
            if v > 255 { return nil }
            out[i] = UInt8(v)
        }
        return out
    }

    private static func parse6(_ s: String) -> [UInt8]? {
        if s.isEmpty { return nil }
        let halves = s.components(separatedBy: "::")
        if halves.count > 2 { return nil }
        func groups(_ part: String) -> [Substring]? {
            if part.isEmpty { return [] }
            let g = part.split(separator: ":", omittingEmptySubsequences: false)
            return g.contains(where: { $0.isEmpty }) ? nil : g
        }
        guard let head = groups(halves[0]) else { return nil }
        var tail: [Substring] = []
        if halves.count == 2 {
            guard let t = groups(halves[1]) else { return nil }
            tail = t
        }
        var words: [Int] = []
        func add(_ list: [Substring], last: Bool) -> Bool {
            for (i, g) in list.enumerated() {
                if last && i == list.count - 1 && g.contains(".") {
                    guard let v4 = parse4(g) else { return false }
                    words.append(Int(v4[0]) << 8 | Int(v4[1]))
                    words.append(Int(v4[2]) << 8 | Int(v4[3]))
                    continue
                }
                let d = Array(g.utf8)
                if d.count > 4 || !d.allSatisfy(isHex) { return false }
                guard let w = Int(g, radix: 16) else { return false }
                words.append(w)
            }
            return true
        }
        if halves.count == 2 {
            if !add(head, last: false) { return nil }
            let headWords = words.count
            if !add(tail, last: true) { return nil }
            let missing = 8 - words.count
            if missing < 1 { return nil }
            words.insert(contentsOf: repeatElement(0, count: missing), at: headWords)
        } else {
            if !add(head, last: true) { return nil }
            if words.count != 8 { return nil }
        }
        var out = [UInt8](repeating: 0, count: 16)
        for (i, w) in words.enumerated() {
            out[2 * i] = UInt8(truncatingIfNeeded: w >> 8)
            out[2 * i + 1] = UInt8(truncatingIfNeeded: w)
        }
        return out
    }

    /// Dotted IPv4 or RFC 5952 IPv6 text.
    public static func format(_ b: [UInt8]) -> String {
        if b.count == 4 { return b.map { String($0) }.joined(separator: ".") }
        precondition(b.count == 16, "not an IP address")
        let w = (0..<8).map { Int(b[2 * $0]) << 8 | Int(b[2 * $0 + 1]) }
        // The longest run of two or more zero groups becomes "::" (the first one on a tie).
        var bestStart = -1
        var bestLen = 0
        var i = 0
        while i < 8 {
            if w[i] == 0 {
                var j = i
                while j < 8 && w[j] == 0 { j += 1 }
                if j - i > bestLen && j - i >= 2 {
                    bestStart = i
                    bestLen = j - i
                }
                i = j
            } else {
                i += 1
            }
        }
        var sb = ""
        i = 0
        while i < 8 {
            if i == bestStart {
                sb += "::"
                i += bestLen
                continue
            }
            if !sb.isEmpty && !sb.hasSuffix(":") { sb += ":" }
            sb += String(w[i], radix: 16)
            i += 1
        }
        return sb
    }

    /// The PTR name of an address, e.g. "4.3.2.1.in-addr.arpa.".
    public static func reverseName(_ b: [UInt8]) -> String {
        if b.count == 4 { return "\(b[3]).\(b[2]).\(b[1]).\(b[0]).in-addr.arpa." }
        let hex = Array("0123456789abcdef")
        var sb = ""
        for v in b.reversed() {
            sb.append(hex[Int(v & 0x0f)]); sb += "."
            sb.append(hex[Int(v >> 4)]); sb += "."
        }
        return sb + "ip6.arpa."
    }

    private static func isHostChar(_ c: UInt8) -> Bool {
        (c >= 0x41 && c <= 0x5a) || (c >= 0x61 && c <= 0x7a) || isDigit(c) || c == 0x5f
    }

    /// Matches ^[A-Za-z0-9_](?:[A-Za-z0-9_.-]*[A-Za-z0-9_])?\.?$
    private static func isHost(_ t: String) -> Bool {
        var b = Array(t.utf8)
        if b.last == 0x2e { b.removeLast() }
        guard let first = b.first, let last = b.last, isHostChar(first), isHostChar(last) else { return false }
        return b.allSatisfy { isHostChar($0) || $0 == 0x2e || $0 == 0x2d }
    }

    /// A trimmed IP literal (brackets removed) or host name; throws invalid_target otherwise.
    public static func normalizeTarget(_ target: String) throws -> String {
        var t = target.trimmingCharacters(in: .whitespacesAndNewlines)
        if t.hasPrefix("[") && t.hasSuffix("]") { t = String(t.dropFirst().dropLast()) }
        if t.isEmpty { throw AppError(DiagCodes.invalidTarget, "target is empty") }
        if t.utf16.count > Limits.maxTargetLength {
            throw AppError(DiagCodes.invalidTarget, "target is longer than \(Limits.maxTargetLength) characters")
        }
        if parse(t) != nil { return t }
        if !isHost(t) || t.contains("..") { throw AppError(DiagCodes.invalidTarget, "\"\(t)\" is not a host name or IP address") }
        var trimmed = Substring(t)
        while trimmed.hasSuffix(".") { trimmed = trimmed.dropLast() }
        if trimmed.split(separator: ".", omittingEmptySubsequences: false).contains(where: { $0.utf8.count > 63 }) {
            throw AppError(DiagCodes.invalidTarget, "a label of \"\(t)\" is longer than 63 characters")
        }
        return t
    }

    /// True when `ip` lies in `prefix`/`length` (same family).
    public static func inPrefix(_ ip: [UInt8], _ prefix: [UInt8], _ length: Int) -> Bool {
        if ip.count != prefix.count || length < 0 || length > ip.count * 8 { return false }
        var bits = length
        var i = 0
        while bits > 0 {
            let mask: UInt8 = bits >= 8 ? 0xff : UInt8(truncatingIfNeeded: 0xff << (8 - bits))
            if ip[i] & mask != prefix[i] & mask { return false }
            bits -= 8
            i += 1
        }
        return true
    }
}
