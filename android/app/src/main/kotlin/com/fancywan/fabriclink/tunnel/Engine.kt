package com.fancywan.fabriclink.tunnel

/** One OpenVPN3 Core session (one `connect()` call). Methods other than [run] may be called from any thread. */
interface Engine {
    /** Evaluates the profile, provides credentials and runs until the core stops. Blocking. */
    fun run(): EngineResult

    /** Asks the core to stop; [run] then returns. */
    fun stop()

    /** Asks the core to reconnect now (the underlying network changed). */
    fun reconnect()

    /** Transport byte counters (in, out), or null when unavailable. */
    fun stats(): Pair<Long, Long>?

    /** Frees native resources after [run] returned. */
    fun close()
}

sealed interface EngineResult {
    /** The profile or credentials were rejected before connecting. */
    data class ConfigError(val message: String) : EngineResult

    /** `connect()` returned; [error] is set when the core reported a setup error. */
    data class Ended(val error: Boolean, val message: String) : EngineResult
}

/** Callbacks from a running [Engine] (called on the core's thread). */
interface EngineListener {
    fun onEvent(name: String, error: Boolean, fatal: Boolean, info: String)
    fun onLog(line: String)
    /** The IPv4 address assigned to the tunnel interface. */
    fun onTunnelAddress(ipv4: String)
}

/** What the tunnel manager needs from the platform (the VpnService). */
interface TunnelHost {
    fun createEngine(req: ConnectRequest, listener: EngineListener): Engine

    /** True once the system's default network for this app is the VPN (M0 F6). */
    fun vpnIsDefaultNetwork(): Boolean
}

/** The last connect request, used when the system starts the VPN by itself (always-on). */
interface SavedConnection {
    fun load(): ConnectRequest?
    fun save(req: ConnectRequest)
    fun clear()
}

/** Placeholder until credentials are stored in the Keystore (S2): survives only while the process lives. */
class MemorySavedConnection : SavedConnection {
    @Volatile private var req: ConnectRequest? = null
    override fun load() = req
    override fun save(req: ConnectRequest) { this.req = req }
    override fun clear() { req = null }
}
