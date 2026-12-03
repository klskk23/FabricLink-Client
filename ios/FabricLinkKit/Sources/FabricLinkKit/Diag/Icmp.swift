import Foundation

/// ICMP echo messages as datagram ("ping") sockets send and receive them, and
/// the Linux `sock_extended_err` (IP_RECVERR) that Android reads ICMP errors from.
public enum Icmp {
    public static let echoRequestV4 = 8
    public static let echoReplyV4 = 0
    public static let echoRequestV6 = 128
    public static let echoReplyV6 = 129

    // Linux socket options and constants (stable kernel ABI).
    public static let solIp = 0
    public static let solIpv6 = 41
    public static let ipRecvErr = 11
    public static let ipRecvTtl = 12
    public static let ipTtlCmsg = 2
    public static let ipv6RecvErr = 25
    public static let ipv6HopLimitCmsg = 52
    public static let msgErrQueue = 0x2000
    public static let soEeOriginLocal = 1
    public static let soEeOriginIcmp = 2
    public static let soEeOriginIcmp6 = 3

    public static func payload(_ size: Int) -> [UInt8] { (0..<max(size, 0)).map { UInt8(0x61 + $0 % 23) } }

    /// An echo request; the IPv4 checksum is filled in (the kernel recomputes it for datagram sockets).
    public static func echoRequest(v6: Bool, id: Int, seq: Int, data: [UInt8]) -> [UInt8] {
        var b = [UInt8](repeating: 0, count: 8)
        b[0] = UInt8(v6 ? echoRequestV6 : echoRequestV4)
        b[4] = UInt8(truncatingIfNeeded: id >> 8); b[5] = UInt8(truncatingIfNeeded: id)
        b[6] = UInt8(truncatingIfNeeded: seq >> 8); b[7] = UInt8(truncatingIfNeeded: seq)
        b.append(contentsOf: data)
        if !v6 {
            let sum = checksum(b)
            b[2] = UInt8(truncatingIfNeeded: sum >> 8); b[3] = UInt8(truncatingIfNeeded: sum)
        }
        return b
    }

    /// The Internet checksum (RFC 1071).
    public static func checksum(_ b: [UInt8]) -> Int {
        var sum = 0
        var i = 0
        while i + 1 < b.count {
            sum += Int(b[i]) << 8 | Int(b[i + 1])
            i += 2
        }
        if i < b.count { sum += Int(b[i]) << 8 }
        while sum >> 16 != 0 { sum = (sum & 0xffff) + (sum >> 16) }
        return ~sum & 0xffff
    }

    private static func seqOf(_ b: [UInt8]) -> Int { Int(b[6]) << 8 | Int(b[7]) }

    /// The sequence number of an echo reply read from the socket (the first `len` bytes, default all), else nil.
    public static func replySeq(v6: Bool, _ packet: [UInt8], len: Int? = nil) -> Int? {
        if (len ?? packet.count) < 8 { return nil }
        return Int(packet[0]) == (v6 ? echoReplyV6 : echoReplyV4) ? seqOf(packet) : nil
    }

    /// The sequence number of our echo request quoted in an ICMP error, else nil.
    public static func requestSeq(v6: Bool, _ packet: [UInt8], len: Int? = nil) -> Int? {
        if (len ?? packet.count) < 8 { return nil }
        return Int(packet[0]) == (v6 ? echoRequestV6 : echoRequestV4) ? seqOf(packet) : nil
    }

    public enum ByteOrder: Sendable {
        case littleEndian, bigEndian
        public static var native: ByteOrder { 1.littleEndian == 1 ? .littleEndian : .bigEndian }
    }

    /// `struct sock_extended_err` and the offender address after it (SO_EE_OFFENDER).
    public struct ExtendedError: Equatable, Sendable {
        public var errno: Int
        public var origin: Int
        public var type: Int
        public var code: Int
        public var offender: [UInt8]?
        public init(errno: Int, origin: Int, type: Int, code: Int, offender: [UInt8]?) {
            self.errno = errno; self.origin = origin; self.type = type; self.code = code; self.offender = offender
        }
    }

    private static let afInet = 2
    private static let afInet6 = 10 // Linux

    /// Parses the data of an IP_RECVERR / IPV6_RECVERR control message (host byte order, network-order address).
    public static func parseExtendedError(_ data: [UInt8], order: ByteOrder = .native) -> ExtendedError? {
        if data.count < 16 { return nil }
        func int(_ at: Int, _ n: Int) -> UInt32 {
            var v: UInt32 = 0
            for k in 0..<n {
                let byte = UInt32(data[order == .bigEndian ? at + k : at + n - 1 - k])
                v = v << 8 | byte
            }
            return v
        }
        let errno = Int(Int32(bitPattern: int(0, 4)))
        var offender: [UInt8]?
        if data.count >= 16 + 8 {
            switch Int(Int16(bitPattern: UInt16(int(16, 2)))) {
            case afInet: offender = Array(data[20..<24])
            case afInet6: if data.count >= 16 + 24 { offender = Array(data[24..<40]) }
            default: break
            }
        }
        return ExtendedError(errno: errno, origin: Int(data[4]), type: Int(data[5]), code: Int(data[6]), offender: offender)
    }

    /// What an ICMP error means for a probe.
    public static func errorStatus(_ e: ExtendedError) -> ProbeStatus {
        switch e.origin {
        case soEeOriginIcmp:
            switch e.type {
            case 11: return .ttlExceeded
            case 3: return .unreachable
            default: return .error
            }
        case soEeOriginIcmp6:
            switch e.type {
            case 3: return .ttlExceeded
            case 1: return .unreachable
            default: return .error
            }
        default:
            return .error
        }
    }
}

/// Rounds to microseconds, as the desktop reports times (half up, like Java's Math.round).
public func roundMs(_ v: Double) -> Double {
    let x = v * 1000
    var r = x.rounded(.down)
    if x - r >= 0.5 { r += 1 }
    return r / 1000
}

/// Ping totals over every reply of a run (also those no longer shown).
public struct PingSummary: Equatable, Sendable {
    public var sent = 0
    public var received = 0
    public var lossPercent = 0.0
    public var minMs = 0.0
    public var avgMs = 0.0
    public var maxMs = 0.0
    /// Sum of the round trips received.
    public var totalMs = 0.0

    public init() {}

    public func add(_ r: PingReply) -> PingSummary {
        let rtt = r.status == .reply ? r.rttMs : nil
        var s = PingSummary()
        s.sent = sent + 1
        s.received = received + (rtt != nil ? 1 : 0)
        s.totalMs = totalMs + (rtt ?? 0)
        s.lossPercent = roundMs(100.0 * Double(s.sent - s.received) / Double(s.sent))
        if let rtt = rtt, received == 0 || rtt < minMs { s.minMs = rtt } else { s.minMs = minMs }
        s.avgMs = s.received > 0 ? roundMs(s.totalMs / Double(s.received)) : 0
        if let rtt = rtt, rtt > maxMs { s.maxMs = rtt } else { s.maxMs = maxMs }
        return s
    }

    public static func of(_ replies: [PingReply]) -> PingSummary { replies.reduce(PingSummary()) { $0.add($1) } }
}
