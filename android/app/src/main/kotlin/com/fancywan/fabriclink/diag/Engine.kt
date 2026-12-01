package com.fancywan.fabriclink.diag

import com.fancywan.fabriclink.api.AppError
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import kotlin.random.Random

/** The Diagnostics page's tools. Failures are [AppError]s with [DiagCodes]. */
interface Diagnostics {
    suspend fun dns(req: DnsRequest): DnsResponse

    /** [RunEvent.Started] once the target is resolved, then one [RunEvent.Reply] per echo request; cancel to stop. */
    fun ping(req: PingRequest): Flow<RunEvent>

    /** [RunEvent.Started], then one [RunEvent.Hop] per TTL until the target answers or the hop limit; cancel to stop. */
    fun trace(req: TraceRequest): Flow<RunEvent>
}

/** Sends ICMP echo requests to one address. [probe] may run concurrently with distinct [seq]s and the same ttl. */
interface Prober : Closeable {
    suspend fun probe(seq: Int, ttl: Int, timeoutMs: Long): ProbeResult
}

/** What the engine needs from the device; [AndroidPlatform] in the app, a fake in tests. Failures are [AppError]s. */
interface Platform {
    fun networks(): Networks

    /** Addresses of [host] from the system resolver of [binding]'s network. */
    suspend fun resolve(host: String, binding: Binding, nets: Networks): List<ByteArray>

    fun openProber(dst: ByteArray, size: Int, binding: Binding, nets: Networks): Prober

    /** One DNS query over UDP ([tcp] false) or TCP to port 53 of [server], answered by the reply with [id]. */
    suspend fun dnsExchange(server: ByteArray, query: ByteArray, id: Int, tcp: Boolean, binding: Binding, nets: Networks): ByteArray

    /** The system resolver of [binding]'s network sends [query]; null when the platform cannot (Android < 10). */
    suspend fun systemQuery(query: ByteArray, binding: Binding, nets: Networks): ByteArray?

    /** The host name of [address] (reverse DNS), or null. */
    suspend fun reverseName(address: ByteArray): String?
}

class DiagnosticsEngine(
    private val platform: Platform,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val nanos: () -> Long = System::nanoTime,
    private val random: Random = Random.Default,
) : Diagnostics {

    private fun elapsedMs(start: Long) = roundMs((nanos() - start) / 1e6)

    // ---- DNS --------------------------------------------------------------

    override suspend fun dns(req: DnsRequest): DnsResponse = withContext(io) {
        val (name, type) = DnsCodec.question(req)
        val custom = if (req.resolver == ResolverChoice.CUSTOM) {
            Ip.parse(req.server.trim()) ?: throw diagError(DiagCodes.INVALID_REQUEST, "the custom resolver needs a server IP address")
        } else null
        val nets = platform.networks()
        val compare = req.resolver == ResolverChoice.COMPARE
        val resolvers = when (req.resolver) {
            ResolverChoice.SYSTEM -> listOf(Resolver.SYSTEM)
            ResolverChoice.TUNNEL -> listOf(Resolver.TUNNEL)
            ResolverChoice.CUSTOM -> listOf(Resolver.CUSTOM)
            ResolverChoice.COMPARE -> listOf(Resolver.SYSTEM, Resolver.TUNNEL)
        }
        val results = resolvers.map { r ->
            try {
                when (r) {
                    Resolver.SYSTEM -> querySystem(name, type, req.route, nets)
                    Resolver.TUNNEL -> {
                        val servers = nets.vpn?.dns.orEmpty().mapNotNull { Ip.parse(it) }
                        if (servers.isEmpty()) throw diagError(DiagCodes.NO_TUNNEL_DNS, "the VPN is not connected or did not push DNS servers")
                        queryServers(r, servers, name, type, req.route, nets)
                    }
                    Resolver.CUSTOM -> queryServers(r, listOf(custom!!), name, type, req.route, nets)
                }
            } catch (e: AppError) {
                if (!compare) throw e
                DnsResult(r, "", null, emptyList(), 0.0, DiagPath(PathKind.UNKNOWN), e)
            }
        }
        DnsResponse(Ip.normalizeTarget(req.target), name, type, results)
    }

    /** The network whose resolver or sockets [route] uses; throws when it is missing. */
    private fun networkFor(route: Route, nets: Networks): Pair<NetInfo?, Binding> = when (route) {
        Route.AUTO -> nets.default to Binding.NONE
        Route.TUNNEL -> (nets.vpn ?: throw diagError(DiagCodes.NOT_CONNECTED, "the VPN is not connected")) to Binding.VPN
        Route.LOCAL -> (nets.local ?: throw diagError(DiagCodes.NO_LOCAL_NETWORK, "no network outside the VPN is available")) to Binding.LOCAL
    }

    /** The system resolver of the route's network; its first DNS server labels the result and decides the path. */
    private suspend fun querySystem(name: String, type: DnsType, route: Route, nets: Networks): DnsResult {
        val (net, binding) = networkFor(route, nets)
        val servers = net?.dns.orEmpty().mapNotNull { Ip.parse(it) }
        val id = random.nextInt(0x10000)
        val query = DnsCodec.buildQuery(id, name, type.code)
        val path = servers.firstOrNull()?.let { decidePath(it, route, nets).path }
            ?: when {
                net == null -> DiagPath(PathKind.UNKNOWN)
                net === nets.vpn -> DiagPath(PathKind.TUNNEL, net.iface, forced = route != Route.AUTO)
                else -> DiagPath(PathKind.LOCAL, net.iface, forced = route != Route.AUTO)
            }
        val start = nanos()
        val reply = try {
            platform.systemQuery(query, binding, nets)
        } catch (e: AppError) {
            return DnsResult(Resolver.SYSTEM, servers.firstOrNull()?.let(Ip::format).orEmpty(), null, emptyList(), elapsedMs(start), path, e)
        }
        if (reply == null) {
            if (servers.isEmpty()) throw diagError(DiagCodes.NO_SYSTEM_DNS, "no system DNS servers are configured")
            return queryServers(Resolver.SYSTEM, servers, name, type, route, nets)
        }
        val ms = elapsedMs(start)
        return try {
            // The system resolver may send the query with its own id.
            val parsed = DnsCodec.parseReply(reply, null, name, type.code)
            DnsResult(Resolver.SYSTEM, servers.firstOrNull()?.let(Ip::format).orEmpty(), parsed.rcode, parsed.answers, ms, path)
        } catch (e: AppError) {
            DnsResult(Resolver.SYSTEM, servers.firstOrNull()?.let(Ip::format).orEmpty(), null, emptyList(), ms, path, e)
        }
    }

    /** Tries each server (at most [Limits.DNS_MAX_SERVERS]) until one answers. */
    private suspend fun queryServers(
        resolver: Resolver, servers: List<ByteArray>, name: String, type: DnsType, route: Route, nets: Networks,
    ): DnsResult {
        var last: DnsResult? = null
        for (server in servers.take(Limits.DNS_MAX_SERVERS)) {
            val decision = decidePath(server, route, nets)
            val id = random.nextInt(0x10000)
            val query = DnsCodec.buildQuery(id, name, type.code)
            val start = nanos()
            try {
                var reply = platform.dnsExchange(server, query, id, false, decision.binding, nets)
                if (DnsCodec.truncated(reply)) reply = platform.dnsExchange(server, query, id, true, decision.binding, nets)
                val parsed = DnsCodec.parseReply(reply, id, name, type.code)
                return DnsResult(resolver, Ip.format(server), parsed.rcode, parsed.answers, elapsedMs(start), decision.path)
            } catch (e: AppError) {
                last = DnsResult(resolver, Ip.format(server), null, emptyList(), elapsedMs(start), decision.path, e)
            }
        }
        return last!!
    }

    // ---- ping and traceroute ------------------------------------------------

    private class Prepared(val info: RunInfo, val address: ByteArray, val prober: Prober)

    /** Resolves the target (IPv4 preferred, as the desktop's "auto"), decides the path and opens a prober. */
    private suspend fun prepare(target: String, route: Route, size: Int): Prepared {
        val t = Ip.normalizeTarget(target)
        val nets = platform.networks()
        val binding = networkFor(route, nets).second
        val address = Ip.parse(t) ?: run {
            val all = platform.resolve(t.removeSuffix("."), binding, nets)
            all.firstOrNull { it.size == 4 } ?: all.firstOrNull { it.size == 16 }
                ?: throw diagError(DiagCodes.NO_ADDRESS, "$t has no IP address")
        }
        val decision = decidePath(address, route, nets)
        val prober = platform.openProber(address, size, decision.binding, nets)
        return Prepared(RunInfo(t, Ip.format(address), decision.path), address, prober)
    }

    override fun ping(req: PingRequest): Flow<RunEvent> = channelFlow {
        pingProblem(req)?.let { throw diagError(DiagCodes.INVALID_REQUEST, it) }
        val p = prepare(req.target, req.route, req.size)
        p.prober.use { prober ->
            send(RunEvent.Started(p.info))
            coroutineScope {
                val start = nanos()
                var seq = 1
                while (true) {
                    val s = seq
                    launch {
                        val r = prober.probe(s and 0xffff, Limits.DEFAULT_TTL, req.timeoutMs.toLong())
                        val rtt = r.rttMs?.takeIf { r.status == ProbeStatus.REPLY }?.let(::roundMs)
                        send(RunEvent.Reply(PingReply(s, r.status, rtt, r.ttl, r.from)))
                    }
                    if (!req.continuous && seq >= req.count) break
                    delay(req.intervalMs.toLong())
                    if ((nanos() - start) / 1_000_000 >= Limits.PING_MAX_DURATION_MS) break
                    seq++
                }
            }
        }
    }.flowOn(io)

    override fun trace(req: TraceRequest): Flow<RunEvent> = channelFlow {
        if (req.maxHops !in 1..Limits.TRACE_MAX_HOPS) {
            throw diagError(DiagCodes.INVALID_REQUEST, "max hops must be between 1 and ${Limits.TRACE_MAX_HOPS}")
        }
        val p = prepare(req.target, req.route, Limits.TRACE_PROBE_SIZE)
        p.prober.use { prober ->
            send(RunEvent.Started(p.info))
            val start = nanos()
            for (hop in 1..req.maxHops) {
                if ((nanos() - start) / 1_000_000 >= Limits.TRACE_MAX_DURATION_MS) break
                val results = coroutineScope {
                    (0 until Limits.TRACE_PROBES).map { i ->
                        async { prober.probe(hop * Limits.TRACE_PROBES + i, hop, Limits.TRACE_PROBE_TIMEOUT_MS) }
                    }.awaitAll()
                }
                send(RunEvent.Hop(traceHop(hop, results, p.info.address, req.resolveNames)))
                if (results.any { reachedBy(it, p.info.address) }) break
            }
        }
    }.flowOn(io)

    private fun reachedBy(r: ProbeResult, dst: String) =
        r.from == dst && (r.status == ProbeStatus.REPLY || r.status == ProbeStatus.UNREACHABLE)

    private suspend fun traceHop(hop: Int, results: List<ProbeResult>, dst: String, resolveNames: Boolean): TraceHop {
        val address = results.firstNotNullOfOrNull { it.from }
        val hostname = if (resolveNames && address != null) {
            withTimeoutOrNull(Limits.TRACE_NAME_TIMEOUT_MS) { platform.reverseName(Ip.parse(address)!!) }?.removeSuffix(".")
        } else null
        val probes = results.map { r ->
            val timed = r.status == ProbeStatus.REPLY || r.status == ProbeStatus.TTL_EXCEEDED || r.status == ProbeStatus.UNREACHABLE
            TraceProbe(r.status, r.rttMs?.takeIf { timed }?.let(::roundMs), r.from)
        }
        return TraceHop(hop, address, hostname, probes, results.any { reachedBy(it, dst) })
    }
}
