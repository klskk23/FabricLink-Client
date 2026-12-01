package com.fancywan.fabriclink.tunnel

/** Wait before automatic restart [attempt] (1-based): 1 s, 2 s, 4 s ... at most 30 s. */
fun backoffMillis(attempt: Int): Long = minOf(1000L shl (attempt - 1).coerceIn(0, 5), 30_000L)

/** What an OpenVPN3 Core event means for the tunnel state. */
sealed interface EventEffect {
    data object None : EventEffect
    data object Connected : EventEffect
    data object Reconnecting : EventEffect
    /** The core stops and retrying cannot help. */
    data class Fatal(val error: TunnelError) : EventEffect
}

/** Maps an OpenVPN3 ClientAPI event (name, error and fatal flags, info text). */
fun classifyEvent(name: String, fatal: Boolean, info: String): EventEffect = when {
    name == "CONNECTED" -> EventEffect.Connected
    name == "RECONNECTING" -> EventEffect.Reconnecting
    !fatal -> EventEffect.None // includes non-fatal errors: the core reconnects by itself
    name == "AUTH_FAILED" -> EventEffect.Fatal(TunnelError("auth_failed", "the server rejected the username or password"))
    name == "DYNAMIC_CHALLENGE" -> EventEffect.Fatal(TunnelError("unsupported_auth", "the server asked for unsupported credentials: $name"))
    else -> EventEffect.Fatal(TunnelError("openvpn_error", if (info.isBlank()) name else "$name: ${info.trim()}"))
}

/**
 * Turns cumulative byte counters into rates, measured over at least [minWindowMs]
 * (same rule as the desktop service).
 */
class RateMeter(private val minWindowMs: Long = 500) {
    data class Sample(val rxBytes: Long, val txBytes: Long, val rxRate: Long?, val txRate: Long?)

    private var lastAt = -1L
    private var lastRx = 0L
    private var lastTx = 0L

    /** Rates are null when this sample does not close a window (keep the previous rates). */
    fun sample(rx: Long, tx: Long, nowMs: Long): Sample {
        if (lastAt < 0 || rx < lastRx || tx < lastTx) {
            lastAt = nowMs; lastRx = rx; lastTx = tx
            return Sample(rx, tx, null, null)
        }
        val dt = nowMs - lastAt
        if (dt < minWindowMs) return Sample(rx, tx, null, null)
        val rr = (rx - lastRx) * 1000 / dt
        val tr = (tx - lastTx) * 1000 / dt
        lastAt = nowMs; lastRx = rx; lastTx = tx
        return Sample(rx, tx, rr, tr)
    }

    fun reset() { lastAt = -1 }
}

/**
 * Decides when the underlying (non-VPN) default network changed so the session
 * should reconnect at once instead of waiting for keepalive timeouts.
 */
class NetworkChangeTracker {
    private var current: String? = null
    private var seen = false

    /** Feed the current best non-VPN network (null when none). Returns true to reconnect. */
    fun update(network: String?): Boolean {
        val prev = current
        val hadOne = seen
        current = network
        if (network == null) return false
        seen = true
        return hadOne && network != prev
    }
}

/** The network address of [address]/[prefix] (host bits cleared), as Android's VpnService.Builder.addRoute requires. */
fun networkAddress(address: ByteArray, prefix: Int): ByteArray {
    val out = address.copyOf()
    for (i in out.indices) {
        val bits = (prefix - i * 8).coerceIn(0, 8)
        out[i] = (out[i].toInt() and (0xff shl (8 - bits)).and(0xff)).toByte()
    }
    return out
}
