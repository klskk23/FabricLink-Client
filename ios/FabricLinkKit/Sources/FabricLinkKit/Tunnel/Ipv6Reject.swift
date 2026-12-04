import Foundation

/// Answers IPv6 packets with ICMPv6 "destination unreachable: no route" when
/// the server gives no IPv6: IPv6 is routed into the tunnel so it cannot leave
/// outside the VPN, and refused there so applications fall back to IPv4 at
/// once (as OpenVPN's --block-ipv6 does on the desktop).
public enum Ipv6Reject {
    static let headerLength = 40
    static let icmpv6 = 58
    /// RFC 4443: an error message carries as much of the packet as fits in the minimum MTU.
    static let minMTU = 1280

    /// The reply to `packet` (an IPv6 packet as read from the tunnel), or nil
    /// when none may be sent: not IPv6, an ICMPv6 error itself, or a multicast
    /// or unspecified address.
    public static func reply(to packet: [UInt8]) -> [UInt8]? {
        guard packet.count >= headerLength, packet[0] >> 4 == 6 else { return nil }
        let src = Array(packet[8..<24])
        let dst = Array(packet[24..<40])
        if dst[0] == 0xff || src[0] == 0xff || src.allSatisfy({ $0 == 0 }) { return nil }
        // Never an error about an error (ICMPv6 types below 128).
        if Int(packet[6]) == icmpv6 && packet.count > headerLength && packet[headerLength] < 128 { return nil }

        let quoted = Array(packet.prefix(minMTU - headerLength - 8))
        var icmp: [UInt8] = [1, 0, 0, 0, 0, 0, 0, 0] // type 1 (unreachable), code 0 (no route)
        icmp += quoted
        let sum = checksum(src: dst, dst: src, icmp)
        icmp[2] = UInt8(sum >> 8); icmp[3] = UInt8(sum & 0xff)

        var out = [UInt8](repeating: 0, count: headerLength)
        out[0] = 0x60
        out[4] = UInt8(icmp.count >> 8); out[5] = UInt8(icmp.count & 0xff)
        out[6] = UInt8(icmpv6)
        out[7] = 64
        out.replaceSubrange(8..<24, with: dst) // from the address that could not be reached
        out.replaceSubrange(24..<40, with: src)
        return out + icmp
    }

    /// ICMPv6 checksum over the pseudo-header (RFC 8200 section 8.1) and the message.
    static func checksum(src: [UInt8], dst: [UInt8], _ icmp: [UInt8]) -> Int {
        let n = icmp.count
        var pseudo = src + dst
        pseudo += [UInt8(n >> 24 & 0xff), UInt8(n >> 16 & 0xff), UInt8(n >> 8 & 0xff), UInt8(n & 0xff), 0, 0, 0, UInt8(icmpv6)]
        return Icmp.checksum(pseudo + icmp)
    }
}
