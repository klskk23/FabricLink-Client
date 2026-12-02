package com.fancywan.fabriclink.usage

import com.fancywan.fabriclink.tunnel.TunnelState
import com.fancywan.fabriclink.tunnel.TunnelStatus
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.OffsetDateTime

/**
 * Reports VPN usage to the FabricLink server for enterprises that ask for it
 * (Profiles.telemetry), like the desktop service: a session event when the
 * tunnel comes up or goes down, and per-minute traffic uploaded every
 * 5 minutes. Data waits in memory (at most 24 hours) while the server is
 * unreachable. Failures are only logged; reporting never affects the tunnel.
 */
class UsageReporter(
    private val status: () -> TunnelStatus,
    /** Where and as whom to report, read when a session starts; null = not reporting. */
    private val target: () -> Target?,
    private val http: UsageHttp,
    private val device: Device,
    /** Device credentials (one JSON file in app-private storage). */
    private val credFile: File,
    private val clock: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {},
    /** Debug builds may report to a plain-HTTP test server. */
    private val allowHttp: Boolean = false,
) {
    data class Target(val server: String, val enterprise: String, val username: String)
    /** [systemId] (ANDROID_ID) makes a reinstall register as the same device; it is only sent hashed. */
    data class Device(val name: String, val platform: String, val osVersion: String, val clientVersion: String, val systemId: String = "")

    /** Another device of the same account on a node; [startedAt] in epoch ms. */
    data class Conflict(val name: String, val platform: String, val startedAt: Long)

    private class Event(val t: Long, val k: String, val s: String, val node: String? = null, val ip: String? = null, val u: String? = null)
    private class Minute(val s: String, val t: Long, val m: LongArray)

    private val lock = Any()
    private var current: Target? = null
    private var off = false
    private var key: String? = null
    private var minStart = 0L
    private var baseRx = 0L
    private var baseTx = 0L
    private var lastRx = 0L
    private var lastTx = 0L
    private var peakRx = 0L
    private var peakTx = 0L
    private val events = ArrayList<Event>()
    private val minutes = ArrayList<Minute>()
    private var due = 0L // epoch ms of the next upload; 0 = none

    internal val queuedMinutes: Int get() = synchronized(lock) { minutes.size }
    internal val isOff: Boolean get() = synchronized(lock) { off }

    /** Takes one sample (call every second); true when an upload is due. */
    fun step(): Boolean {
        val st = status()
        val now = clock()
        synchronized(lock) {
            val up = st.state == TunnelState.CONNECTED
            when {
                up && key == null -> {
                    val t = target()?.takeIf { valid(it) }
                    if (t != current) {
                        events.clear(); minutes.clear()
                    }
                    current = t
                    off = false
                    if (t == null) return false
                    key = newKey()
                    minStart = now / 60_000 * 60
                    baseRx = st.rxBytes; baseTx = st.txBytes; lastRx = st.rxBytes; lastTx = st.txBytes
                    peakRx = 0; peakTx = 0
                    events += Event(now / 1000, "up", key!!, st.node?.id, st.tunnelIp, t.username)
                    soon(now)
                }
                up -> {
                    if (off || current == null) return false
                    if (st.rxBytes < lastRx || st.txBytes < lastTx) { baseRx = 0; baseTx = 0 }
                    lastRx = st.rxBytes; lastTx = st.txBytes
                    peakRx = maxOf(peakRx, st.rxRate); peakTx = maxOf(peakTx, st.txRate)
                    val m = now / 60_000 * 60
                    if (m > minStart) { closeMinute(); minStart = m }
                }
                key != null -> {
                    if (!off) {
                        closeMinute()
                        events += Event(now / 1000, "down", key!!)
                        soon(now)
                    }
                    key = null
                }
            }
            if (due == 0L && minutes.isNotEmpty()) due = now + UPLOAD_EVERY_MS
            return due != 0L && now >= due
        }
    }

    private fun closeMinute() {
        minutes += Minute(key!!, minStart, longArrayOf(lastRx - baseRx, lastTx - baseTx, peakRx, peakTx))
        val over = minutes.size - MAX_QUEUE
        if (over > 0) minutes.subList(0, over).clear()
        baseRx = lastRx; baseTx = lastTx; peakRx = 0; peakTx = 0
    }

    private fun soon(now: Long) {
        val at = now + EVENT_DELAY_MS
        if (due == 0L || at < due) due = at
    }

    /** Sends what is queued; on failure it is kept for the next period. */
    fun upload() {
        val t: Target
        val evs: List<Event>
        val mins: List<Minute>
        synchronized(lock) {
            due = clock() + UPLOAD_EVERY_MS
            t = current ?: return
            if (off || (events.isEmpty() && minutes.isEmpty())) {
                if (events.isEmpty() && minutes.isEmpty()) due = 0
                return
            }
            evs = events.take(MAX_EVENTS)
            mins = minutes.take(MAX_PER_UPLOAD)
        }
        val code = try {
            send(t, evs, mins)
        } catch (e: Exception) {
            log("usage: upload failed: ${e.message}")
            return
        }
        synchronized(lock) {
            when {
                code == 403 -> {
                    log("usage: reporting is off for this enterprise")
                    off = true; events.clear(); minutes.clear(); due = 0
                    return
                }
                code == 429 || code >= 500 || code == 0 -> {
                    log("usage: upload: HTTP $code")
                    return
                }
                code >= 400 -> log("usage: upload rejected ($code); dropping it")
            }
            if (current != t) return
            events.subList(0, minOf(evs.size, events.size)).clear()
            minutes.subList(0, minOf(mins.size, minutes.size)).clear()
            if (events.isEmpty() && minutes.isEmpty()) due = 0
        }
    }

    private fun send(t: Target, evs: List<Event>, mins: List<Minute>): Int {
        val creds = credentials(t) ?: return 403
        val body = JSONObject()
            .put("device", creds.first).put("now", clock() / 1000).put("username", t.username)
            .put("client_version", device.clientVersion).put("os_version", device.osVersion)
        if (evs.isNotEmpty()) body.put("events", JSONArray().apply {
            evs.forEach { e ->
                put(JSONObject().put("t", e.t).put("k", e.k).put("s", e.s).apply {
                    e.node?.let { put("node", it) }; e.ip?.let { put("ip", it) }; e.u?.let { put("u", it) }
                })
            }
        })
        if (mins.isNotEmpty()) {
            val runs = JSONArray()
            var run: JSONObject? = null
            var runEnd = 0L
            var runKey = ""
            for (m in mins) {
                if (run == null || runKey != m.s || runEnd != m.t) {
                    run = JSONObject().put("s", m.s).put("t", m.t).put("m", JSONArray())
                    runs.put(run); runKey = m.s
                }
                run.getJSONArray("m").put(JSONArray().apply { m.m.forEach { put(it) } })
                runEnd = m.t + 60
            }
            body.put("samples", runs)
        }
        val (code, _) = http.post("${t.server}/client/v1/telemetry", creds.second, body.toString())
        if (code == 404 || code == 401) {
            forget(t)
            throw IllegalStateException("device no longer known (HTTP $code)")
        }
        return code
    }

    /** The device id and token for [t], registering first; null when the server has reporting off. */
    private fun credentials(t: Target): Pair<String, String>? {
        val all = load()
        val k = credKey(t)
        all.optJSONObject(k)?.let { return it.getString("device") to it.getString("token") }
        val reg = JSONObject()
            .put("enterprise", t.enterprise).put("username", t.username).put("name", device.name)
            .put("platform", device.platform).put("os_version", device.osVersion)
            .put("client_version", device.clientVersion)
        fingerprint(device.systemId, t)?.let { reg.put("fingerprint", it) }
        val (code, raw) = http.post("${t.server}/client/v1/devices", null, reg.toString())
        if (code == 403) return null
        if (code != 201) throw IllegalStateException("register: HTTP $code")
        val o = JSONObject(raw)
        val id = o.getString("device")
        val token = o.getString("token")
        all.put(k, JSONObject().put("device", id).put("token", token))
        save(all)
        return id to token
    }

    /** Where reports go now, or null when this enterprise does not take them. */
    fun currentTarget(): Target? = target()?.takeIf { valid(it) }

    /**
     * The other devices of [t]'s account connected to [node] now (nodes allow
     * one client per account). Blocking; empty when reporting is off.
     */
    fun conflicts(t: Target, node: String): List<Conflict> {
        if (!valid(t) || node.isEmpty()) return emptyList()
        val creds = credentials(t) ?: return emptyList()
        val (code, raw) = http.post("${t.server}/client/v1/conflicts", creds.second,
            JSONObject().put("device", creds.first).put("node", node).put("username", t.username).toString())
        if (code == 404 || code == 401) {
            forget(t)
            throw IllegalStateException("device no longer known (HTTP $code)")
        }
        if (code != 200) return emptyList()
        val list = JSONObject(raw).optJSONArray("devices") ?: return emptyList()
        return (0 until list.length()).map { i ->
            val o = list.getJSONObject(i)
            val at = runCatching { OffsetDateTime.parse(o.optString("started_at")).toInstant().toEpochMilli() }.getOrDefault(0L)
            Conflict(o.optString("name"), o.optString("platform"), at)
        }
    }

    /**
     * The device that connected to [node] as this account around [lostAt]
     * (when the tunnel was lost), or null. Polls for up to ~6 s: a device
     * that just connected reports so ~3 s after it is up.
     */
    fun tookOver(node: String, lostAt: Long, sleep: (Long) -> Unit = Thread::sleep): Conflict? {
        val t = currentTarget() ?: return null
        if (isOff) return null
        val start = clock()
        for (at in KICK_POLLS_MS) {
            val wait = at - (clock() - start)
            if (wait > 0) sleep(wait)
            val list = try {
                conflicts(t, node)
            } catch (e: Exception) {
                log("usage: take-over check: ${e.message}")
                continue
            }
            list.firstOrNull { it.startedAt > lostAt - 2 * 60_000 }?.let { return it }
        }
        return null
    }

    private fun forget(t: Target) {
        val all = load()
        all.remove(credKey(t))
        save(all)
    }

    private fun load(): JSONObject = runCatching { JSONObject(credFile.readText()) }.getOrDefault(JSONObject())

    private fun save(o: JSONObject) {
        credFile.parentFile?.mkdirs()
        val tmp = File(credFile.path + ".tmp")
        tmp.writeText(o.toString())
        tmp.renameTo(credFile)
    }

    private fun valid(t: Target): Boolean {
        val u = runCatching { URI(t.server) }.getOrNull() ?: return false
        if (u.host.isNullOrEmpty() || u.userInfo != null || t.enterprise.isEmpty() || t.username.isEmpty()) return false
        return u.scheme == "https" || (u.scheme == "http" && (allowHttp || u.host == "127.0.0.1" || u.host == "localhost"))
    }

    companion object {
        const val UPLOAD_EVERY_MS = 5 * 60_000L
        const val EVENT_DELAY_MS = 3_000L
        const val MAX_QUEUE = 24 * 60
        val KICK_POLLS_MS = longArrayOf(0, 3_000, 6_000)
        private const val MAX_EVENTS = 200
        private const val MAX_PER_UPLOAD = 26 * 60

        private val random = SecureRandom()

        private fun newKey(): String = ByteArray(8).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it) }

        /** One device per server, enterprise and VPN account. */
        private fun credKey(t: Target): String =
            MessageDigest.getInstance("SHA-256").digest("${t.server}\u0000${t.enterprise}\u0000${t.username}".toByteArray())
                .take(16).joinToString("") { "%02x".format(it) }

        /** SHA-256 of the system id, server, enterprise and VPN username, each followed by a newline (same as the desktop). */
        fun fingerprint(systemId: String, t: Target): String? {
            if (systemId.isEmpty()) return null
            return MessageDigest.getInstance("SHA-256").digest("$systemId\n${t.server}\n${t.enterprise}\n${t.username}\n".toByteArray())
                .joinToString("") { "%02x".format(it) }
        }
    }
}

/** HTTP POST of a JSON body; returns the status and the response body. */
fun interface UsageHttp {
    fun post(url: String, token: String?, json: String): Pair<Int, String>
}
