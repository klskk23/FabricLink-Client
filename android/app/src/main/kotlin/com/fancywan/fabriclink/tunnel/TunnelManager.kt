package com.fancywan.fabriclink.tunnel

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Runs at most one tunnel. OpenVPN3 Core reconnects by itself after network
 * errors; on top of that a supervisor restarts the session with backoff when
 * `connect()` returns without a fatal error, and gives up on fatal ones
 * (AUTH_FAILED is never retried). The tunnel counts as connected only once the
 * core reported CONNECTED and the system's default network is the VPN.
 */
class TunnelManager(
    private val log: LogBuffer,
    private val backoff: (Int) -> Long = ::backoffMillis,
    private val clock: () -> Long = System::currentTimeMillis,
    private val statsIntervalMs: Long = 1000,
    private val stopTimeoutMs: Long = 15_000,
) {
    private val lock = Any()
    private val _status = MutableStateFlow(TunnelStatus(since = clock()))
    val status: StateFlow<TunnelStatus> = _status.asStateFlow()
    private var session: Session? = null // guarded by lock
    private val ticker = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "fabriclink-stats").apply { isDaemon = true }
    }
    private val checker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "fabriclink-takeover").apply { isDaemon = true }
    }

    /**
     * Runs when a connected tunnel is lost, while the core's reconnection is
     * paused (or before restarting it): an error ends the session instead,
     * because another device of the same account took the node (nodes allow
     * one client per account). Should return within about ten seconds.
     */
    @Volatile var takeOverCheck: ((node: Node, lostAt: Long) -> TunnelError?)? = null

    /** Starts a tunnel; a running one is stopped first. Returns an error when the request is invalid. */
    fun connect(req: ConnectRequest, host: TunnelHost): TunnelError? {
        validate(req)?.let { return it }
        val s: Session
        val prev: Session?
        synchronized(lock) {
            prev = session
            s = Session(req, host, prev)
            session = s
            _status.value = TunnelStatus(state = TunnelState.CONNECTING, node = req.node, since = clock())
        }
        prev?.requestStop()
        logf("connecting to \"${req.node.name}\"")
        thread(name = "fabriclink-tunnel", isDaemon = true) { run(s) }
        return null
    }

    /** Stops the tunnel; the state becomes idle once the core has stopped. */
    fun disconnect(): TunnelError? {
        val s = synchronized(lock) {
            val s = session ?: return TunnelError("not_connected", "no tunnel is running")
            setLocked(_status.value.copy(state = TunnelState.DISCONNECTING))
            s
        }
        logf("disconnect requested")
        s.requestStop()
        return null
    }

    /** The system's default network changed; re-check whether the VPN is now in use. */
    fun vpnNetworkChanged() {
        synchronized(lock) { session?.let { maybeConnectedLocked(it) } }
    }

    /** The underlying network changed (e.g. Wi-Fi to mobile data): reconnect now. */
    fun underlyingNetworkChanged() {
        val e = synchronized(lock) { session?.takeUnless { it.stopped }?.engine } ?: return
        logf("network changed; reconnecting")
        e.reconnect()
    }

    /** Whether a session is running (including while it stops). */
    val active: Boolean get() = synchronized(lock) { session != null }

    private fun logf(line: String) = log.add("fabriclink: $line")

    private fun setLocked(st: TunnelStatus) {
        _status.value = if (st.state != _status.value.state) st.copy(since = clock()) else st
    }

    private inline fun update(s: Session, fn: (TunnelStatus) -> TunnelStatus) = synchronized(lock) {
        if (session === s) setLocked(fn(_status.value))
    }

    private fun maybeConnectedLocked(s: Session) {
        val cur = _status.value
        if (session !== s || s.stopped || !s.coreConnected || cur.state == TunnelState.CONNECTED ||
            cur.state == TunnelState.DISCONNECTING || !s.host.vpnIsDefaultNetwork()
        ) return
        s.reachedConnected = true
        s.armed = true
        setLocked(cur.copy(state = TunnelState.CONNECTED, connectedAt = cur.connectedAt ?: clock(),
            tunnelIp = s.tunnelIp, attempt = 0, error = null))
        logf("connected")
    }

    private fun tick(s: Session, engine: Engine) {
        val (rx, tx) = engine.stats() ?: return
        val sample = synchronized(lock) { s.rates.sample(rx, tx, clock()) }
        update(s) {
            if (it.state == TunnelState.CONNECTED) {
                it.copy(rxBytes = rx, txBytes = tx, rxRate = sample.rxRate ?: it.rxRate, txRate = sample.txRate ?: it.txRate)
            } else {
                it.copy(rxBytes = rx, txBytes = tx, rxRate = 0, txRate = 0)
            }
        }
    }

    /** Keeps the session's core running until it is stopped or fails for a reason retrying cannot fix. */
    private fun run(s: Session) {
        var final: TunnelError? = null
        try {
            if (s.previous != null && !s.previous.done.await(stopTimeoutMs, TimeUnit.MILLISECONDS)) {
                logf("the previous tunnel did not stop in time")
            }
            var attempt = 0
            while (!s.stopped) {
                val engine = try {
                    s.host.createEngine(s.req, s)
                } catch (e: Exception) {
                    final = TunnelError("openvpn_error", e.message ?: e.toString())
                    break
                }
                synchronized(lock) {
                    s.engine = engine
                    s.coreConnected = false
                    s.reachedConnected = false
                    s.armed = false
                    if (s.stopped) engine.stop()
                }
                val stats = ticker.scheduleWithFixedDelay({ tick(s, engine) }, statsIntervalMs, statsIntervalMs, TimeUnit.MILLISECONDS)
                val result = try {
                    engine.run()
                } catch (e: Exception) {
                    EngineResult.Ended(true, e.message ?: e.toString())
                }
                stats.cancel(false)
                val (fatal, lostConnected) = synchronized(lock) {
                    s.engine = null
                    s.coreConnected = false
                    if (s.reachedConnected) attempt = 0
                    s.fatal to s.armed
                }
                engine.close()
                val check = takeOverCheck
                val takenOver = if (!s.stopped && fatal == null && result !is EngineResult.ConfigError && lostConnected && check != null) {
                    update(s) {
                        if (it.state == TunnelState.DISCONNECTING) it
                        else it.copy(state = TunnelState.RECONNECTING, rxRate = 0, txRate = 0)
                    }
                    runCatching { check(s.req.node, clock()) }.getOrNull()
                } else null
                when {
                    s.stopped -> {}
                    result is EngineResult.ConfigError -> final = TunnelError("openvpn_options", result.message)
                    fatal != null -> final = fatal
                    takenOver != null -> final = takenOver
                    else -> {
                        attempt++
                        val delay = backoff(attempt)
                        val msg = (result as? EngineResult.Ended)?.message.orEmpty()
                        val reason = if (msg.isBlank()) "OpenVPN stopped" else "OpenVPN stopped: $msg"
                        logf("$reason; reconnecting in ${delay / 1000.0}s (attempt $attempt)")
                        update(s) {
                            if (it.state == TunnelState.DISCONNECTING) it
                            else it.copy(state = TunnelState.RECONNECTING, attempt = attempt,
                                error = TunnelError("connection_lost", reason), rxRate = 0, txRate = 0)
                        }
                        if (!s.awaitStop(delay)) continue
                    }
                }
                break
            }
        } finally {
            synchronized(lock) {
                if (session === s) {
                    session = null
                    val f = final
                    if (f != null) {
                        logf("connection failed: ${f.message}")
                        setLocked(_status.value.copy(state = TunnelState.FAILED, error = f, connectedAt = null,
                            tunnelIp = null, rxRate = 0, txRate = 0))
                    } else {
                        logf("disconnected")
                        setLocked(TunnelStatus())
                    }
                }
            }
            s.done.countDown()
        }
    }

    private inner class Session(val req: ConnectRequest, val host: TunnelHost, val previous: Session?) : EngineListener {
        val done = CountDownLatch(1)
        private val stopSignal = CountDownLatch(1)
        // The following are guarded by lock.
        var engine: Engine? = null
        @Volatile var stopped = false
        var fatal: TunnelError? = null
        var coreConnected = false
        var reachedConnected = false
        var tunnelIp: String? = null
        var checking = false
        /**
         * Connected since the last take-over check: the next loss is checked.
         * Not re-armed by the core's own retries (resume() starts one with a
         * RECONNECTING event), only by connecting again.
         */
        var armed = false
        val rates = RateMeter()

        fun requestStop() {
            val e = synchronized(lock) {
                if (stopped) return
                stopped = true
                engine
            }
            stopSignal.countDown()
            e?.stop()
        }

        /** Waits up to [ms]; true when the session was stopped meanwhile. */
        fun awaitStop(ms: Long) = stopSignal.await(ms, TimeUnit.MILLISECONDS)

        override fun onEvent(name: String, error: Boolean, fatal: Boolean, info: String) {
            logf(if (info.isBlank()) "event $name" else "event $name: ${info.trim()}")
            when (val effect = classifyEvent(name, fatal, info)) {
                EventEffect.Connected -> synchronized(lock) {
                    coreConnected = true
                    maybeConnectedLocked(this)
                }
                EventEffect.Reconnecting -> {
                    val check = takeOverCheck
                    val e = synchronized(lock) {
                        coreConnected = false
                        update(this) {
                            if (it.state == TunnelState.DISCONNECTING) it
                            else it.copy(state = TunnelState.RECONNECTING, error = null, rxRate = 0, txRate = 0)
                        }
                        if (check != null && armed && !checking && !stopped) {
                            checking = true
                            armed = false
                            engine
                        } else null
                    }
                    if (e != null && check != null) checkTakeOver(e, check)
                }
                is EventEffect.Fatal -> synchronized(lock) { if (this.fatal == null) this.fatal = effect.error }
                EventEffect.None -> {}
            }
        }

        /** Pauses the core's reconnection while asking whether another device took the node. */
        private fun checkTakeOver(e: Engine, check: (Node, Long) -> TunnelError?) {
            val lost = clock()
            checker.execute {
                e.pause("take-over check")
                val err = runCatching { check(req.node, lost) }.getOrNull()
                val stop = synchronized(lock) {
                    checking = false
                    if (err != null && !stopped && fatal == null) fatal = err
                    err != null
                }
                if (stop) {
                    logf(err!!.message)
                    e.stop()
                } else {
                    e.resume()
                }
            }
        }

        override fun onLog(line: String) = log.add(line.trimEnd())

        override fun onTunnelAddress(ipv4: String) = synchronized(lock) { tunnelIp = ipv4 }
    }
}
