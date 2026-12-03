import Foundation

public enum RouteType: Sendable { case unicast, `throw`, unreachable }

/// A route of a network: `prefix`/`length`; `.throw` is a route excluded from a VPN.
public struct RouteEntry: Equatable, Sendable {
    public var prefix: [UInt8]
    public var length: Int
    public var type: RouteType
    public init(_ prefix: [UInt8], _ length: Int, _ type: RouteType = .unicast) {
        self.prefix = prefix; self.length = length; self.type = type
    }
}

/// A network as diagnostics see it; `ifIndex` is the interface sockets are bound to.
public struct NetInfo: Equatable, Sendable {
    public var iface: String?
    public var routes: [RouteEntry]
    public var dns: [String]
    public var ifIndex: Int32?
    public init(iface: String?, routes: [RouteEntry] = [], dns: [String] = [], ifIndex: Int32? = nil) {
        self.iface = iface; self.routes = routes; self.dns = dns; self.ifIndex = ifIndex
    }
}

/// The app's networks: the VPN (if one is up), the local network that carries
/// traffic outside it, and the app's default network (the VPN while it is up).
public struct Networks: Equatable, Sendable {
    public var vpn: NetInfo?
    public var local: NetInfo?
    public init(vpn: NetInfo?, local: NetInfo?) { self.vpn = vpn; self.local = local }
    public var `default`: NetInfo? { vpn ?? local }
}

/// Which network a socket is bound to.
public enum DiagBinding: Sendable { case none, vpn, local }

public struct PathDecision: Equatable, Sendable {
    public var path: DiagPath
    public var binding: DiagBinding
    public init(_ path: DiagPath, _ binding: DiagBinding) { self.path = path; self.binding = binding }
}

/// The path to `target` for `route`, as on the desktop: "tunnel" when traffic goes
/// through the VPN, "local" (with the interface) when it leaves through the local
/// network, "unknown" otherwise. With `.auto` the VPN's routes decide (the longest
/// matching prefix; an excluded route leaves the VPN); the other routes bind the
/// socket and fail when that network is missing.
public func decidePath(_ target: [UInt8], _ route: Route, _ nets: Networks) throws -> PathDecision {
    switch route {
    case .tunnel:
        guard let vpn = nets.vpn else { throw AppError(DiagCodes.notConnected, "the VPN is not connected") }
        return PathDecision(DiagPath(.tunnel, iface: vpn.iface, forced: true), .vpn)
    case .local:
        guard let local = nets.local else { throw AppError(DiagCodes.noLocalNetwork, "no network outside the VPN is available") }
        return PathDecision(DiagPath(.local, iface: local.iface, forced: true), .local)
    case .auto:
        break
    }
    let kind = nets.vpn.flatMap { vpnRouteType($0.routes, target) }
    let path: DiagPath
    if kind == .unicast, let vpn = nets.vpn {
        path = DiagPath(.tunnel, iface: vpn.iface)
    } else if kind == .unreachable {
        path = DiagPath(.unknown)
    } else if let local = nets.local {
        path = DiagPath(.local, iface: local.iface)
    } else {
        path = DiagPath(.unknown)
    }
    return PathDecision(path, .none)
}

/// The type of the most specific route of `routes` covering `target`, or nil when none does.
public func vpnRouteType(_ routes: [RouteEntry], _ target: [UInt8]) -> RouteType? {
    routes.filter { $0.prefix.count == target.count && Ip.inPrefix(target, $0.prefix, $0.length) }
        .max(by: { $0.length < $1.length })?.type
}
