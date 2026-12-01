package com.fancywan.fabriclink.diag

import com.fancywan.fabriclink.api.AppError
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random

/** A device whose networks, DNS servers and ICMP answers the test sets; records what was used. */
private class FakePlatform(var nets: Networks) : Platform {
    val calls = CopyOnWriteArrayList<String>()
    var exchange: (server: String, tcp: Boolean, query: ByteArray, id: Int) -> ByteArray = { s, _, _, _ -> throw diagError(DiagCodes.DNS_TIMEOUT, "$s timed out") }
    var system: (Binding) -> ByteArray? = { null }
    var addresses: Map<String, List<ByteArray>> = emptyMap()
    var probe: (seq: Int, ttl: Int) -> ProbeResult = { _, _ -> ProbeResult(ProbeStatus.TIMEOUT) }
    var names: Map<String, String> = emptyMap()
    var closed = 0

    override fun networks() = nets

    override suspend fun resolve(host: String, binding: Binding, nets: Networks): List<ByteArray> {
        calls += "resolve $host $binding"
        return addresses[host] ?: throw diagError(DiagCodes.NOT_FOUND, "$host does not resolve")
    }

    override fun openProber(dst: ByteArray, size: Int, binding: Binding, nets: Networks): Prober {
        calls += "prober ${Ip.format(dst)} $size $binding"
        return object : Prober {
            override suspend fun probe(seq: Int, ttl: Int, timeoutMs: Long) = this@FakePlatform.probe(seq, ttl)
            override fun close() { closed++ }
        }
    }

    override suspend fun dnsExchange(server: ByteArray, query: ByteArray, id: Int, tcp: Boolean, binding: Binding, nets: Networks): ByteArray {
        calls += "${if (tcp) "tcp" else "udp"} ${Ip.format(server)} $binding"
        return exchange(Ip.format(server), tcp, query, id)
    }

    override suspend fun systemQuery(query: ByteArray, binding: Binding, nets: Networks): ByteArray? {
        calls += "system $binding"
        return system(binding)
    }

    override suspend fun reverseName(address: ByteArray): String? = names[Ip.format(address)]
}

@OptIn(ExperimentalCoroutinesApi::class)
class EngineTest {
    private val ip = { s: String -> Ip.parse(s)!! }
    private val vpn = NetInfo("tun0", listOf(RouteEntry(ip("0.0.0.0"), 0)), dns = listOf("10.8.0.1", "10.8.0.2"))
    private val local = NetInfo("wlan0", listOf(RouteEntry(ip("0.0.0.0"), 0)), dns = listOf("192.168.1.1"))

    private fun TestScope.engine(p: Platform) =
        DiagnosticsEngine(p, StandardTestDispatcher(testScheduler), { testScheduler.currentTime * 1_000_000 }, Random(1))

    private fun reply(query: ByteArray, truncated: Boolean = false, a: String = "192.0.2.1"): ByteArray {
        val id = DnsCodec.id(query)!!
        return ReplyBuilder(id, "example.com.", 1, truncated = truncated).apply { if (!truncated) record(1, 60, ip(a)) }.build()
    }

    private suspend fun code(block: suspend () -> Unit): String = try {
        block()
        fail("no error")
        ""
    } catch (e: AppError) {
        e.code
    }

    @Test fun tunnelDnsRetriesOverTcpWhenTruncated() = runTest {
        val p = FakePlatform(Networks(vpn, local))
        p.exchange = { _, tcp, q, _ -> reply(q, truncated = !tcp) }
        val r = engine(p).dns(DnsRequest("example.com", resolver = ResolverChoice.TUNNEL))
        assertEquals(listOf("udp 10.8.0.1 NONE", "tcp 10.8.0.1 NONE"), p.calls)
        val x = r.results.single()
        assertEquals(Resolver.TUNNEL, x.resolver)
        assertEquals("10.8.0.1", x.server)
        assertEquals("NOERROR", x.rcode)
        assertEquals(listOf(DnsAnswer("example.com.", "A", 60, "192.0.2.1")), x.answers)
        assertEquals(DiagPath(PathKind.TUNNEL, "tun0"), x.path)
        assertEquals("example.com.", r.name)
    }

    @Test fun serversAreTriedInTurn() = runTest {
        val p = FakePlatform(Networks(vpn, local))
        p.exchange = { s, _, q, _ -> if (s == "10.8.0.1") throw diagError(DiagCodes.DNS_TIMEOUT, "timeout") else reply(q) }
        assertEquals("10.8.0.2", engine(p).dns(DnsRequest("example.com", resolver = ResolverChoice.TUNNEL)).results.single().server)

        p.exchange = { s, _, _, _ -> throw diagError(DiagCodes.DNS_ERROR, "$s refused") }
        val failed = engine(p).dns(DnsRequest("example.com", resolver = ResolverChoice.TUNNEL)).results.single()
        assertEquals("10.8.0.2", failed.server)
        assertEquals("dns_error", failed.error?.code)
        assertNull(failed.rcode)
    }

    @Test fun customServerForcedLocal() = runTest {
        val p = FakePlatform(Networks(vpn, local))
        p.exchange = { _, _, q, _ -> reply(q) }
        val x = engine(p).dns(DnsRequest("example.com", resolver = ResolverChoice.CUSTOM, server = " 9.9.9.9 ", route = Route.LOCAL)).results.single()
        assertEquals(listOf("udp 9.9.9.9 LOCAL"), p.calls)
        assertEquals(DiagPath(PathKind.LOCAL, "wlan0", forced = true), x.path)
        assertEquals("invalid_request", code { engine(p).dns(DnsRequest("example.com", resolver = ResolverChoice.CUSTOM, server = "dns.example")) })
    }

    @Test fun systemResolverUsesTheNetworkOfTheRoute() = runTest {
        val p = FakePlatform(Networks(vpn, local))
        p.system = { b -> ReplyBuilder(4242, "example.com.", 1).record(1, 5, ip(if (b == Binding.LOCAL) "192.0.2.9" else "192.0.2.8")).build() }
        val auto = engine(p).dns(DnsRequest("example.com")).results.single()
        assertEquals("10.8.0.1", auto.server) // the VPN is the default network
        assertEquals(DiagPath(PathKind.TUNNEL, "tun0"), auto.path)
        assertEquals("192.0.2.8", auto.answers.single().value)
        val forced = engine(p).dns(DnsRequest("example.com", route = Route.LOCAL)).results.single()
        assertEquals("192.168.1.1", forced.server)
        assertEquals(DiagPath(PathKind.LOCAL, "wlan0", forced = true), forced.path)
        assertEquals("192.0.2.9", forced.answers.single().value)
        assertEquals(listOf("system NONE", "system LOCAL"), p.calls)
    }

    @Test fun systemResolverFallsBackToItsServers() = runTest {
        // Android < 10: no DnsResolver, so the default network's servers are asked directly.
        val p = FakePlatform(Networks(null, local))
        p.exchange = { _, _, q, _ -> reply(q) }
        val x = engine(p).dns(DnsRequest("example.com")).results.single()
        assertEquals(listOf("system NONE", "udp 192.168.1.1 NONE"), p.calls)
        assertEquals(DiagPath(PathKind.LOCAL, "wlan0"), x.path)
        assertEquals("no_system_dns", code { engine(FakePlatform(Networks(null, local.copy(dns = emptyList())))).dns(DnsRequest("example.com")) })
    }

    @Test fun compareKeepsAMissingTunnelAsAResult() = runTest {
        val p = FakePlatform(Networks(null, local))
        p.exchange = { _, _, q, _ -> reply(q) }
        val r = engine(p).dns(DnsRequest("example.com", resolver = ResolverChoice.COMPARE))
        assertEquals(listOf(Resolver.SYSTEM, Resolver.TUNNEL), r.results.map { it.resolver })
        assertEquals("NOERROR", r.results[0].rcode)
        assertEquals("no_tunnel_dns", r.results[1].error?.code)
        assertEquals(PathKind.UNKNOWN, r.results[1].path.kind)
        assertEquals("no_tunnel_dns", code { engine(p).dns(DnsRequest("example.com", resolver = ResolverChoice.TUNNEL)) })
        assertEquals("not_connected", code { engine(p).dns(DnsRequest("example.com", route = Route.TUNNEL)) })
    }

    @Test fun pingResolvesPrefersIpv4AndReportsEveryReply() = runTest {
        val p = FakePlatform(Networks(vpn, local))
        p.addresses = mapOf("host.example" to listOf(ip("2001:db8::5"), ip("192.0.2.5")))
        p.probe = { seq, ttl ->
            assertEquals(Limits.DEFAULT_TTL, ttl)
            if (seq == 2) ProbeResult(ProbeStatus.TIMEOUT) else ProbeResult(ProbeStatus.REPLY, "192.0.2.5", 12.34567, 57)
        }
        val events = engine(p).ping(PingRequest("host.example", count = 3, size = 100)).toList()
        assertEquals(RunEvent.Started(RunInfo("host.example", "192.0.2.5", DiagPath(PathKind.TUNNEL, "tun0"))), events[0])
        val replies = events.drop(1).map { (it as RunEvent.Reply).reply }.sortedBy { it.seq }
        assertEquals(
            listOf(
                PingReply(1, ProbeStatus.REPLY, 12.346, 57, "192.0.2.5"),
                PingReply(2, ProbeStatus.TIMEOUT),
                PingReply(3, ProbeStatus.REPLY, 12.346, 57, "192.0.2.5"),
            ),
            replies,
        )
        assertEquals(listOf("resolve host.example NONE", "prober 192.0.2.5 100 NONE"), p.calls)
        assertEquals(1, p.closed)
        // One request per interval.
        assertEquals(2000L, testScheduler.currentTime)
    }

    @Test fun continuousPingRunsUntilCancelled() = runTest {
        val p = FakePlatform(Networks(null, local))
        p.probe = { _, _ -> ProbeResult(ProbeStatus.REPLY, "192.0.2.5", 1.0) }
        val events = engine(p).ping(PingRequest("192.0.2.5", continuous = true, intervalMs = 200, route = Route.LOCAL)).take(6).toList()
        assertEquals(DiagPath(PathKind.LOCAL, "wlan0", forced = true), (events[0] as RunEvent.Started).info.path)
        assertEquals(listOf(1, 2, 3, 4, 5), events.drop(1).map { (it as RunEvent.Reply).reply.seq })
        assertEquals(1, p.closed)
        assertEquals(listOf("prober 192.0.2.5 56 LOCAL"), p.calls)
    }

    @Test fun traceStopsAtTheTarget() = runTest {
        val p = FakePlatform(Networks(vpn, local))
        p.probe = { seq, ttl ->
            when {
                ttl == 2 && seq % 3 == 0 -> ProbeResult(ProbeStatus.TIMEOUT)
                ttl < 3 -> ProbeResult(ProbeStatus.TTL_EXCEEDED, "10.0.0.$ttl", 5.0 * ttl)
                else -> ProbeResult(ProbeStatus.REPLY, "192.0.2.5", 30.0)
            }
        }
        p.names = mapOf("10.0.0.1" to "gw.example.", "192.0.2.5" to "host.example.")
        val events = engine(p).trace(TraceRequest("192.0.2.5", maxHops = 10)).toList()
        val hops = events.drop(1).map { (it as RunEvent.Hop).hop }
        assertEquals(listOf(1, 2, 3), hops.map { it.hop })
        assertEquals(listOf("10.0.0.1", "10.0.0.2", "192.0.2.5"), hops.map { it.address })
        assertEquals(listOf(false, false, true), hops.map { it.reached })
        assertEquals(listOf(ProbeStatus.TIMEOUT, ProbeStatus.TTL_EXCEEDED, ProbeStatus.TTL_EXCEEDED), hops[1].probes.map { it.status })
        assertEquals(listOf(null, 10.0, 10.0), hops[1].probes.map { it.rttMs })
        // Names are only looked up when asked for (off by default).
        assertTrue(hops.all { it.hostname == null })
        assertEquals("prober 192.0.2.5 ${Limits.TRACE_PROBE_SIZE} NONE", p.calls.single())

        val named = engine(p).trace(TraceRequest("192.0.2.5", resolveNames = true)).toList().drop(1).map { (it as RunEvent.Hop).hop }
        assertEquals(listOf("gw.example", null, "host.example"), named.map { it.hostname })
    }

    @Test fun traceGivesUpAtMaxHops() = runTest {
        val p = FakePlatform(Networks(vpn, local))
        val hops = engine(p).trace(TraceRequest("192.0.2.5", maxHops = 4)).toList().drop(1).map { (it as RunEvent.Hop).hop }
        assertEquals(4, hops.size)
        assertTrue(hops.all { it.address == null && !it.reached })
        assertEquals(1, p.closed)
    }

    @Test fun invalidRequestsFailBeforeStarting() = runTest {
        val p = FakePlatform(Networks(null, local))
        val e = engine(p)
        assertEquals("invalid_request", code { e.trace(TraceRequest("192.0.2.5", maxHops = 65)).toList() })
        assertEquals("invalid_request", code { e.ping(PingRequest("192.0.2.5", size = 1401)).toList() })
        assertEquals("invalid_target", code { e.ping(PingRequest("bad host")).toList() })
        assertEquals("not_connected", code { e.ping(PingRequest("example.com", route = Route.TUNNEL)).toList() })
        assertEquals("dns_not_found", code { e.ping(PingRequest("missing.example")).toList() })
        p.addresses = mapOf("v6.example" to emptyList())
        assertEquals("no_address", code { e.trace(TraceRequest("v6.example")).toList() })
        assertEquals(listOf("resolve missing.example NONE", "resolve v6.example NONE"), p.calls)
    }
}
