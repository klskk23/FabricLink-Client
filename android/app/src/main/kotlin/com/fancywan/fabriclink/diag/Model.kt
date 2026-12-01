package com.fancywan.fabriclink.diag

import com.fancywan.fabriclink.api.AppError

/** Limits shared with the desktop service. Requests outside a range are rejected, not clamped. */
object Limits {
    const val PING_DEFAULT_COUNT = 4
    const val PING_MAX_COUNT = 100
    const val PING_DEFAULT_INTERVAL_MS = 1000
    const val PING_MIN_INTERVAL_MS = 200
    const val PING_MAX_INTERVAL_MS = 10_000
    const val PING_DEFAULT_SIZE = 56
    const val PING_MAX_SIZE = 1400
    const val PING_DEFAULT_TIMEOUT_MS = 2000
    const val PING_MIN_TIMEOUT_MS = 200
    const val PING_MAX_TIMEOUT_MS = 5000
    const val PING_MAX_DURATION_MS = 10 * 60 * 1000L // continuous runs stop here

    const val TRACE_DEFAULT_HOPS = 30
    const val TRACE_MAX_HOPS = 64
    const val TRACE_PROBES = 3
    const val TRACE_PROBE_TIMEOUT_MS = 1500L
    const val TRACE_MAX_DURATION_MS = 3 * 60 * 1000L
    const val TRACE_NAME_TIMEOUT_MS = 1000L
    const val TRACE_PROBE_SIZE = 32

    const val DNS_SERVER_TIMEOUT_MS = 2000L
    const val DNS_SYSTEM_TIMEOUT_MS = 5000L
    const val DNS_MAX_SERVERS = 3
    const val DNS_MAX_ANSWERS = 50
    const val DNS_MAX_TEXT = 512
    const val RESOLVE_TIMEOUT_MS = 3000L
    const val DEFAULT_TTL = 64
    const val MAX_TARGET_LENGTH = 253
}

/** Error codes of diagnostics (thrown as [AppError]); the UI maps them to sentences. */
object DiagCodes {
    const val INVALID_REQUEST = "invalid_request"
    const val INVALID_TARGET = "invalid_target"
    const val NOT_FOUND = "dns_not_found"
    const val DNS_TIMEOUT = "dns_timeout"
    const val DNS_ERROR = "dns_error"
    const val NO_ADDRESS = "no_address"
    const val NO_TUNNEL_DNS = "no_tunnel_dns"
    const val NO_SYSTEM_DNS = "no_system_dns"
    const val PERMISSION = "permission"
    const val NOT_CONNECTED = "not_connected" // route "tunnel" without a VPN
    const val NO_LOCAL_NETWORK = "no_local_network" // route "local" without a non-VPN network
    const val BIND_FAILED = "bind_failed"
    const val INTERNAL = "internal"
}

internal fun diagError(code: String, message: String) = AppError(code, message)

/** Which network a test uses: the system's routing, or a socket bound to the VPN or to the local network. */
enum class Route { AUTO, TUNNEL, LOCAL }

enum class PathKind { TUNNEL, LOCAL, UNKNOWN }

/** How traffic to a target left the device; [forced] when the socket was bound to a network. */
data class DiagPath(val kind: PathKind, val iface: String? = null, val forced: Boolean = false)

enum class DnsType(val code: Int) { A(1), NS(2), CNAME(5), PTR(12), MX(15), TXT(16), AAAA(28) }

enum class Resolver { SYSTEM, TUNNEL, CUSTOM }

enum class ResolverChoice { SYSTEM, TUNNEL, CUSTOM, COMPARE }

data class DnsRequest(
    val target: String,
    /** Null: PTR for an IP, else A. */
    val type: DnsType? = null,
    val resolver: ResolverChoice = ResolverChoice.SYSTEM,
    val server: String = "",
    val route: Route = Route.AUTO,
)

data class DnsAnswer(val name: String, val type: String, val ttl: Long, val value: String)

data class DnsResult(
    val resolver: Resolver,
    val server: String,
    /** NOERROR, NXDOMAIN, SERVFAIL…; null on error. */
    val rcode: String?,
    val answers: List<DnsAnswer>,
    val durationMs: Double,
    val path: DiagPath,
    val error: AppError? = null,
)

data class DnsResponse(val target: String, val name: String, val type: DnsType, val results: List<DnsResult>)

enum class ProbeStatus { REPLY, TIMEOUT, TTL_EXCEEDED, UNREACHABLE, ERROR }

data class ProbeResult(val status: ProbeStatus, val from: String? = null, val rttMs: Double? = null, val ttl: Int? = null)

data class PingRequest(
    val target: String,
    val count: Int = Limits.PING_DEFAULT_COUNT,
    val continuous: Boolean = false,
    val intervalMs: Int = Limits.PING_DEFAULT_INTERVAL_MS,
    val size: Int = Limits.PING_DEFAULT_SIZE,
    val timeoutMs: Int = Limits.PING_DEFAULT_TIMEOUT_MS,
    val route: Route = Route.AUTO,
)

data class PingReply(val seq: Int, val status: ProbeStatus, val rttMs: Double? = null, val ttl: Int? = null, val from: String? = null)

data class TraceRequest(
    val target: String,
    val maxHops: Int = Limits.TRACE_DEFAULT_HOPS,
    /** Reverse DNS per hop; off by default as on the desktop (it slows every hop down). */
    val resolveNames: Boolean = false,
    val route: Route = Route.AUTO,
)

data class TraceProbe(val status: ProbeStatus, val rttMs: Double? = null, val from: String? = null)

data class TraceHop(
    val hop: Int,
    val address: String?,
    val hostname: String?,
    val probes: List<TraceProbe>,
    /** The target answered. */
    val reached: Boolean,
)

/** What a ping or traceroute runs against, known once the target is resolved. */
data class RunInfo(val target: String, val address: String, val path: DiagPath)

sealed interface RunEvent {
    data class Started(val info: RunInfo) : RunEvent
    data class Reply(val reply: PingReply) : RunEvent
    data class Hop(val hop: TraceHop) : RunEvent
}

/** Checks ping options against [Limits]; null when valid. */
fun pingProblem(req: PingRequest): String? = when {
    !req.continuous && req.count !in 1..Limits.PING_MAX_COUNT -> "count must be between 1 and ${Limits.PING_MAX_COUNT}"
    req.intervalMs !in Limits.PING_MIN_INTERVAL_MS..Limits.PING_MAX_INTERVAL_MS ->
        "interval must be between ${Limits.PING_MIN_INTERVAL_MS} and ${Limits.PING_MAX_INTERVAL_MS} ms"
    req.size !in 0..Limits.PING_MAX_SIZE -> "size must be between 0 and ${Limits.PING_MAX_SIZE}"
    req.timeoutMs !in Limits.PING_MIN_TIMEOUT_MS..Limits.PING_MAX_TIMEOUT_MS ->
        "timeout must be between ${Limits.PING_MIN_TIMEOUT_MS} and ${Limits.PING_MAX_TIMEOUT_MS} ms"
    else -> null
}
