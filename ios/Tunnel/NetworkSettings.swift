import FLOpenVPN
import Foundation
import NetworkExtension

/// Turns what OpenVPN3 Core asked for into the system's tunnel settings.
enum NetworkSettings {
    static func make(_ s: FLTunnelSettings) -> NEPacketTunnelNetworkSettings {
        let ns = NEPacketTunnelNetworkSettings(tunnelRemoteAddress: s.remoteAddress ?? "127.0.0.1")

        // A family that is redirected or blocked needs its default route in the
        // tunnel even without an address of that family, or its traffic would
        // leave outside the VPN; a placeholder address carries the route.
        var v4 = s.addresses.filter { !$0.ipv6 }
        if v4.isEmpty && (s.rerouteIPv4 || s.blockIPv4) { v4 = [FLIPPrefix(address: placeholderV4, prefixLength: 32, ipv6: false)] }
        if !v4.isEmpty {
            let ip = NEIPv4Settings(addresses: v4.map(\.address), subnetMasks: v4.map { mask($0.prefixLength) })
            var routes = s.routes.filter { !$0.ipv6 }.map { NEIPv4Route(destinationAddress: $0.address, subnetMask: mask($0.prefixLength)) }
            // A blocked family is routed into the tunnel, where the core drops it.
            if s.rerouteIPv4 || s.blockIPv4 { routes.append(.default()) }
            ip.includedRoutes = routes
            ip.excludedRoutes = s.excludedRoutes.filter { !$0.ipv6 }.map { NEIPv4Route(destinationAddress: $0.address, subnetMask: mask($0.prefixLength)) }
            ns.ipv4Settings = ip
        }
        // No IPv6 from the server: iOS would send IPv6 outside the VPN, so it is
        // routed into the tunnel and refused there (`rejectsIPv6`), as Android
        // blocks such a family and the desktop uses --block-ipv6.
        let captureV6 = s.rerouteIPv6 || s.blockIPv6 || rejectsIPv6(s)
        var v6 = s.addresses.filter(\.ipv6)
        if v6.isEmpty && captureV6 { v6 = [FLIPPrefix(address: placeholderV6, prefixLength: 128, ipv6: true)] }
        if !v6.isEmpty {
            let ip = NEIPv6Settings(addresses: v6.map(\.address), networkPrefixLengths: v6.map { NSNumber(value: $0.prefixLength) })
            var routes = s.routes.filter(\.ipv6).map { NEIPv6Route(destinationAddress: $0.address, networkPrefixLength: NSNumber(value: $0.prefixLength)) }
            if captureV6 { routes.append(.default()) }
            ip.includedRoutes = routes
            ip.excludedRoutes = s.excludedRoutes.filter(\.ipv6).map { NEIPv6Route(destinationAddress: $0.address, networkPrefixLength: NSNumber(value: $0.prefixLength)) }
            ns.ipv6Settings = ip
        }
        if !s.dnsServers.isEmpty {
            let dns = NEDNSSettings(servers: s.dnsServers as [String])
            if !s.searchDomains.isEmpty { dns.searchDomains = s.searchDomains as [String] }
            if !s.matchDomains.isEmpty {
                dns.matchDomains = s.matchDomains as [String] // split DNS
            } else if s.rerouteIPv4 || s.rerouteIPv6 {
                dns.matchDomains = [""] // all queries use the tunnel's servers
            }
            ns.dnsSettings = dns
        }
        if s.mtu > 0 { ns.mtu = NSNumber(value: s.mtu) }
        return ns
    }

    /// The server gave no IPv6 address: the tunnel answers IPv6 with "no route".
    static func rejectsIPv6(_ s: FLTunnelSettings) -> Bool { !s.addresses.contains(where: \.ipv6) }

    /// RFC 7600's IPv4 dummy address and a unique-local IPv6 address.
    static let placeholderV4 = "192.0.0.8"
    static let placeholderV6 = "fd00::8"

    /// Dotted subnet mask for an IPv4 prefix length.
    static func mask(_ prefix: Int) -> String {
        let p = max(0, min(32, prefix))
        let m: UInt32 = p == 0 ? 0 : ~UInt32(0) << UInt32(32 - p)
        return [24, 16, 8, 0].map { String((m >> UInt32($0)) & 0xff) }.joined(separator: ".")
    }
}
