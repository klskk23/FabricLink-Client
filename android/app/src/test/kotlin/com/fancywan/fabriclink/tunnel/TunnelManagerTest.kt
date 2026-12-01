package com.fancywan.fabriclink.tunnel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class TunnelManagerTest {
    private val req = ConnectRequest("client\nremote example.invalid 1194\n", "user", "pw-not-logged", Node("n1", "Node 1"))

    /** An engine whose run() blocks until stopped or ended by the test. */
    private class FakeEngine(val listener: EngineListener) : Engine {
        private val ended = LinkedBlockingQueue<EngineResult>()
        @Volatile var stopped = false
        @Volatile var closed = false
        @Volatile var reconnects = 0
        @Volatile var rx = 0L
        @Volatile var tx = 0L

        override fun run(): EngineResult = ended.take()
        override fun stop() { stopped = true; ended.offer(EngineResult.Ended(false, "")) }
        override fun reconnect() { reconnects++ }
        override fun stats() = rx to tx
        override fun close() { closed = true }
        fun end(r: EngineResult) = ended.offer(r)
        fun event(name: String, fatal: Boolean = false, info: String = "") = listener.onEvent(name, fatal, fatal, info)
    }

    private class FakeHost : TunnelHost {
        val engines = CopyOnWriteArrayList<FakeEngine>()
        @Volatile var vpnDefault = true
        override fun createEngine(req: ConnectRequest, listener: EngineListener) = FakeEngine(listener).also { engines += it }
        override fun vpnIsDefaultNetwork() = vpnDefault
        fun engine(n: Int): FakeEngine { await { engines.size > n }; return engines[n] }
    }

    private val log = LogBuffer()
    private val delays = CopyOnWriteArrayList<Int>()
    private val m = TunnelManager(log, backoff = { delays += it; 50L }, statsIntervalMs = 20)
    private val host = FakeHost()

    private fun state() = m.status.value.state

    @Test fun connectedOnlyOnceVpnIsTheDefaultNetwork() {
        host.vpnDefault = false
        assertNull(m.connect(req, host))
        assertEquals(TunnelState.CONNECTING, state())
        assertEquals(req.node, m.status.value.node)
        val e = host.engine(0)
        e.listener.onTunnelAddress("10.8.0.6")
        e.event("CONNECTED")
        assertEquals(TunnelState.CONNECTING, state())
        host.vpnDefault = true
        m.vpnNetworkChanged()
        val st = m.status.value
        assertEquals(TunnelState.CONNECTED, st.state)
        assertEquals("10.8.0.6", st.tunnelIp)
        assertNotNull(st.connectedAt)
    }

    @Test fun ratesWhileConnected() {
        m.connect(req, host)
        val e = host.engine(0)
        e.event("CONNECTED")
        e.rx = 1000; e.tx = 100
        await { m.status.value.rxBytes == 1000L }
        e.rx = 500_000; e.tx = 50_000
        await { m.status.value.rxRate > 0 && m.status.value.txRate > 0 }
        await { m.status.value.rxBytes == 500_000L && m.status.value.txBytes == 50_000L }
    }

    @Test fun reconnectingEventsFromTheCore() {
        m.connect(req, host)
        val e = host.engine(0)
        e.event("CONNECTED")
        e.event("TRANSPORT_ERROR", info = "timeout")
        assertEquals(TunnelState.CONNECTED, state())
        e.event("RECONNECTING")
        assertEquals(TunnelState.RECONNECTING, state())
        assertEquals(0L, m.status.value.rxRate)
        e.event("CONNECTED")
        assertEquals(TunnelState.CONNECTED, state())
        assertEquals(1, host.engines.size)
    }

    @Test fun authFailedIsNotRetried() {
        m.connect(req, host)
        val e = host.engine(0)
        e.event("AUTH_FAILED", fatal = true)
        e.end(EngineResult.Ended(false, ""))
        await { state() == TunnelState.FAILED }
        assertEquals("auth_failed", m.status.value.error?.code)
        Thread.sleep(200)
        assertEquals(1, host.engines.size)
        assertTrue(delays.isEmpty())
        assertTrue(e.closed)
        assertTrue(!m.active)
    }

    @Test fun otherFatalErrors() {
        m.connect(req, host)
        host.engine(0).event("CERT_VERIFY_FAIL", fatal = true, info = "bad cert")
        host.engine(0).end(EngineResult.Ended(false, ""))
        await { state() == TunnelState.FAILED }
        assertEquals(TunnelError("openvpn_error", "CERT_VERIFY_FAIL: bad cert"), m.status.value.error)
    }

    @Test fun configErrorFails() {
        m.connect(req, host)
        host.engine(0).end(EngineResult.ConfigError("option error"))
        await { state() == TunnelState.FAILED }
        assertEquals(TunnelError("openvpn_options", "option error"), m.status.value.error)
    }

    @Test fun nonFatalEndRestartsWithBackoff() {
        m.connect(req, host)
        host.engine(0).end(EngineResult.Ended(true, "tun setup failed"))
        val e1 = host.engine(1)
        assertEquals(listOf(1), delays)
        e1.end(EngineResult.Ended(false, ""))
        val e2 = host.engine(2)
        assertEquals(listOf(1, 2), delays)
        assertEquals(TunnelState.RECONNECTING, state())
        assertEquals(2, m.status.value.attempt)
        assertEquals("connection_lost", m.status.value.error?.code)
        // Reaching connected resets the attempt counter for the next restart.
        e2.event("CONNECTED")
        assertEquals(TunnelState.CONNECTED, state())
        assertEquals(0, m.status.value.attempt)
        assertNull(m.status.value.error)
        e2.end(EngineResult.Ended(false, ""))
        host.engine(3)
        assertEquals(listOf(1, 2, 1), delays)
    }

    @Test fun disconnect() {
        assertEquals("not_connected", m.disconnect()?.code)
        m.connect(req, host)
        val e = host.engine(0)
        e.event("CONNECTED")
        assertNull(m.disconnect())
        await { state() == TunnelState.IDLE }
        assertTrue(e.stopped)
        assertTrue(e.closed)
        assertNull(m.status.value.node)
        assertEquals(1, host.engines.size)
    }

    @Test fun disconnectDuringBackoff() {
        m.connect(req, host)
        host.engine(0).end(EngineResult.Ended(false, ""))
        await { state() == TunnelState.RECONNECTING }
        m.disconnect()
        await { state() == TunnelState.IDLE }
    }

    @Test fun connectAgainReplacesTheSession() {
        m.connect(req, host)
        val first = host.engine(0)
        first.event("CONNECTED")
        val other = req.copy(node = Node("n2", "Node 2"))
        assertNull(m.connect(other, host))
        val second = host.engine(1)
        assertTrue(first.stopped)
        assertEquals(TunnelState.CONNECTING, state())
        assertEquals(other.node, m.status.value.node)
        second.event("CONNECTED")
        assertEquals(TunnelState.CONNECTED, state())
    }

    @Test fun invalidRequestLeavesStateAlone() {
        assertEquals("profile_rejected", m.connect(req.copy(profile = "up /x\n"), host)?.code)
        assertEquals("invalid_request", m.connect(req.copy(username = ""), host)?.code)
        assertEquals(TunnelState.IDLE, state())
        assertTrue(host.engines.isEmpty())
    }

    @Test fun underlyingNetworkChangeReconnects() {
        m.underlyingNetworkChanged() // no session: nothing to do
        m.connect(req, host)
        val e = host.engine(0)
        m.underlyingNetworkChanged()
        assertEquals(1, e.reconnects)
    }

    @Test fun passwordNeverLogged() {
        m.connect(req, host)
        host.engine(0).event("AUTH_FAILED", fatal = true)
        host.engine(0).end(EngineResult.Ended(false, ""))
        await { state() == TunnelState.FAILED }
        assertTrue(log.tail(100).isNotEmpty())
        assertTrue(log.tail(100).none { it.line.contains(req.password) })
    }
}

fun await(timeoutMs: Long = 3000, cond: () -> Boolean) {
    val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    while (!cond()) {
        if (System.nanoTime() > end) throw AssertionError("condition not met in $timeoutMs ms")
        Thread.sleep(5)
    }
}
