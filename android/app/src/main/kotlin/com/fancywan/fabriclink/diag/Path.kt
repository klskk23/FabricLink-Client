package com.fancywan.fabriclink.diag

enum class RouteType { UNICAST, THROW, UNREACHABLE }

/** A route of a network: [prefix]/[length]; THROW is a route excluded from a VPN. */
data class RouteEntry(val prefix: ByteArray, val length: Int, val type: RouteType = RouteType.UNICAST) {
    override fun equals(other: Any?) = other is RouteEntry && prefix.contentEquals(other.prefix) && length == other.length && type == other.type
    override fun hashCode() = prefix.contentHashCode() * 31 + length
}

/** A network as diagnostics see it; [handle] is the platform's network object. */
data class NetInfo(
    val iface: String?,
    val routes: List<RouteEntry> = emptyList(),
    val dns: List<String> = emptyList(),
    val handle: Any? = null,
)

/**
 * The app's networks: the VPN (if one is up), the local network that carries
 * traffic outside it, and the app's default network (the VPN while it is up).
 */
data class Networks(val vpn: NetInfo?, val local: NetInfo?) {
    val default: NetInfo? get() = vpn ?: local
}

/** Which network a socket is bound to. */
enum class Binding { NONE, VPN, LOCAL }

data class PathDecision(val path: DiagPath, val binding: Binding)

/**
 * The path to [target] for [route], as on the desktop: "tunnel" when traffic goes
 * through the VPN, "local" (with the interface) when it leaves through the local
 * network, "unknown" otherwise. With [Route.AUTO] the VPN's routes decide (the
 * longest matching prefix; an excluded route leaves the VPN); the other routes
 * bind the socket and fail when that network is missing.
 */
fun decidePath(target: ByteArray, route: Route, nets: Networks): PathDecision {
    when (route) {
        Route.TUNNEL -> {
            val vpn = nets.vpn ?: throw diagError(DiagCodes.NOT_CONNECTED, "the VPN is not connected")
            return PathDecision(DiagPath(PathKind.TUNNEL, vpn.iface, forced = true), Binding.VPN)
        }
        Route.LOCAL -> {
            val local = nets.local ?: throw diagError(DiagCodes.NO_LOCAL_NETWORK, "no network outside the VPN is available")
            return PathDecision(DiagPath(PathKind.LOCAL, local.iface, forced = true), Binding.LOCAL)
        }
        Route.AUTO -> {}
    }
    val vpn = nets.vpn
    val kind = if (vpn == null) null else vpnRouteType(vpn.routes, target)
    val path = when {
        kind == RouteType.UNICAST -> DiagPath(PathKind.TUNNEL, vpn!!.iface)
        kind == RouteType.UNREACHABLE -> DiagPath(PathKind.UNKNOWN)
        nets.local != null -> DiagPath(PathKind.LOCAL, nets.local.iface)
        else -> DiagPath(PathKind.UNKNOWN)
    }
    return PathDecision(path, Binding.NONE)
}

/** The type of the most specific route of [routes] covering [target], or null when none does. */
fun vpnRouteType(routes: List<RouteEntry>, target: ByteArray): RouteType? =
    routes.filter { it.prefix.size == target.size && Ip.inPrefix(target, it.prefix, it.length) }
        .maxByOrNull { it.length }?.type
