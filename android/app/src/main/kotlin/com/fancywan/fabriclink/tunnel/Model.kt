package com.fancywan.fabriclink.tunnel

/** Tunnel states reported to the app; [wire] matches the desktop service. */
enum class TunnelState(val wire: String) {
    IDLE("idle"),
    CONNECTING("connecting"),
    CONNECTED("connected"),
    RECONNECTING("reconnecting"),
    DISCONNECTING("disconnecting"),
    FAILED("failed"),
}

/** The node being connected (from the client API). */
data class Node(val id: String, val name: String)

/** An error with a stable code the app maps to a message; [detail] fills it in (a device name). */
data class TunnelError(val code: String, val message: String, val detail: String? = null)

/** What the app sends to connect. [toString] never includes the password. */
data class ConnectRequest(
    val profile: String,
    val username: String,
    val password: String,
    val node: Node,
) {
    override fun toString() = "ConnectRequest(node=$node, username=$username, profile=${profile.length} chars)"
}

/** A snapshot of the tunnel. Times are epoch milliseconds; rates are bytes per second. */
data class TunnelStatus(
    val state: TunnelState = TunnelState.IDLE,
    val node: Node? = null,
    val since: Long = 0,
    val connectedAt: Long? = null,
    val tunnelIp: String? = null,
    val rxBytes: Long = 0,
    val txBytes: Long = 0,
    val rxRate: Long = 0,
    val txRate: Long = 0,
    /** Automatic restarts since the tunnel was last up. */
    val attempt: Int = 0,
    val error: TunnelError? = null,
)

/** Checks a connect request before anything is started; null means valid. */
fun validate(req: ConnectRequest): TunnelError? {
    Denylist.check(req.profile).firstOrNull()?.let {
        return TunnelError("profile_rejected", "profile contains a forbidden directive: $it")
    }
    if (req.profile.isBlank()) return TunnelError("invalid_request", "profile is empty")
    if (req.username.isEmpty() || (req.username + req.password).any { it == '\r' || it == '\n' || it == '\u0000' }) {
        return TunnelError("invalid_request", "username is empty or credentials contain control characters")
    }
    return null
}
