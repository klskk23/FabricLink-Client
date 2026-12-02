package com.fancywan.fabriclink.usage

import com.fancywan.fabriclink.tunnel.Node
import com.fancywan.fabriclink.tunnel.TunnelState
import com.fancywan.fabriclink.tunnel.TunnelStatus
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class UsageReporterTest {
    private class FakeServer : UsageHttp {
        var down = false
        var reportCode = 204
        var registerCode = 201
        var registrations = 0
        val regBodies = ArrayList<JSONObject>()
        var conflicts = "[]"
        val reports = ArrayList<JSONObject>()
        override fun post(url: String, token: String?, json: String): Pair<Int, String> {
            if (down) throw java.io.IOException("unreachable")
            return when {
                url.endsWith("/client/v1/devices") -> {
                    if (registerCode != 201) return registerCode to ""
                    registrations++
                    regBodies += JSONObject(json)
                    201 to """{"device":"0123456789abcdef","token":"tok"}"""
                }
                token != "tok" -> 401 to ""
                url.endsWith("/client/v1/conflicts") -> 200 to """{"devices":$conflicts}"""
                reportCode != 204 -> reportCode to ""
                else -> { reports += JSONObject(json); 204 to "" }
            }
        }
    }

    private class Sim(val server: FakeServer, var target: UsageReporter.Target? = UsageReporter.Target("https://fl.example.com", "Acme0001", "alice")) {
        var st = TunnelStatus()
        var now = 1_796_000_030_000L // 30 s past a minute
        val reporter = UsageReporter(
            status = { st }, target = { target }, http = server,
            device = UsageReporter.Device("Pixel 8", "android", "15", "1.0.0", "a1b2c3d4e5f60718"),
            credFile = Files.createTempDirectory("usage").resolve("dev.json").toFile(),
            clock = { now },
        )

        fun connect() { st = TunnelStatus(state = TunnelState.CONNECTED, node = Node("node-1", "SH"), tunnelIp = "10.8.0.2") }

        fun tick(rate: Long) {
            now += 1000
            if (st.state == TunnelState.CONNECTED) {
                st = st.copy(rxBytes = st.rxBytes + rate, txBytes = st.txBytes + rate / 10, rxRate = rate, txRate = rate / 10)
            }
            if (reporter.step()) reporter.upload()
        }
    }

    private fun rxOf(reports: List<JSONObject>): Pair<Long, Int> {
        var rx = 0L
        var n = 0
        for (r in reports) {
            val runs = r.optJSONArray("samples") ?: continue
            for (i in 0 until runs.length()) {
                val m = runs.getJSONObject(i).getJSONArray("m")
                for (j in 0 until m.length()) { rx += m.getJSONArray(j).getLong(0); n++ }
            }
        }
        return rx to n
    }

    private fun eventsOf(reports: List<JSONObject>) = reports.flatMap { r ->
        val e = r.optJSONArray("events") ?: return@flatMap emptyList<String>()
        (0 until e.length()).map { e.getJSONObject(it).getString("k") }
    }

    @Test fun sessionIsReportedExactly() {
        val f = FakeServer()
        val s = Sim(f)
        s.connect()
        s.tick(0)
        repeat(12 * 60) { s.tick(1000) }
        s.st = TunnelStatus(state = TunnelState.IDLE)
        repeat(5) { s.tick(0) }
        assertEquals(1, f.registrations)
        val (rx, minutes) = rxOf(f.reports)
        assertEquals(12 * 60 * 1000L, rx)
        assertEquals(13, minutes)
        assertEquals(listOf("up", "down"), eventsOf(f.reports))
        val up = f.reports.first().getJSONArray("events").getJSONObject(0)
        assertEquals("node-1", up.getString("node"))
        assertEquals("alice", up.getString("u"))
        assertNull(f.reports.first().optJSONArray("samples"))
    }

    @Test fun backlogIsSentAfterOutage() {
        val f = FakeServer()
        val s = Sim(f)
        s.connect()
        s.tick(0)
        f.down = true
        repeat(30 * 60) { s.tick(500) }
        f.down = false
        repeat(6 * 60) { s.tick(500) }
        val (rx, _) = rxOf(f.reports)
        val want = 500L * (36 * 60)
        assertTrue("delivered $rx of $want", rx in (want - 60 * 500)..want)
        assertTrue(s.reporter.queuedMinutes <= 1)
    }

    @Test fun stopsWhenReportingIsTurnedOff() {
        val f = FakeServer()
        val s = Sim(f)
        s.connect()
        repeat(10) { s.tick(100) }
        f.reportCode = 403
        repeat(7 * 60) { s.tick(100) }
        assertTrue(s.reporter.isOff)
        assertEquals(0, s.reporter.queuedMinutes)
    }

    @Test fun noTargetMeansNoReports() {
        val f = FakeServer()
        val s = Sim(f, target = null)
        s.connect()
        repeat(6 * 60) { s.tick(100) }
        assertEquals(0, f.registrations)
        assertTrue(f.reports.isEmpty())
    }

    @Test fun refusedRegistrationMeansOff() {
        val f = FakeServer().apply { registerCode = 403 }
        val s = Sim(f)
        s.connect()
        repeat(10) { s.tick(100) }
        assertTrue(s.reporter.isOff)
        assertFalse(f.reports.isNotEmpty())
    }

    @Test fun plainHttpOnlyForLocalTestServers() {
        val f = FakeServer()
        val s = Sim(f, target = UsageReporter.Target("http://fl.example.com", "A", "u"))
        s.connect()
        repeat(10) { s.tick(100) }
        assertEquals(0, f.registrations)
    }

    @Test fun queueIsBounded() {
        val f = FakeServer().apply { down = true }
        val s = Sim(f)
        s.connect()
        repeat((UsageReporter.MAX_QUEUE + 30) * 60) {
            s.now += 1000
            s.st = s.st.copy(rxBytes = s.st.rxBytes + 10)
            s.reporter.step()
        }
        assertEquals(UsageReporter.MAX_QUEUE, s.reporter.queuedMinutes)
    }

    @Test fun fingerprintAndOneDevicePerAccount() {
        val server = FakeServer()
        val sim = Sim(server)
        val alice = sim.target!!
        assertTrue(sim.reporter.conflicts(alice, "node-1").isEmpty())
        assertEquals(UsageReporter.fingerprint("a1b2c3d4e5f60718", alice), server.regBodies[0].getString("fingerprint"))
        assertEquals(64, server.regBodies[0].getString("fingerprint").length)
        sim.reporter.conflicts(alice, "node-1")
        assertEquals(1, server.registrations)
        val bob = alice.copy(username = "bob")
        sim.reporter.conflicts(bob, "node-1")
        assertEquals(2, server.registrations)
        assertTrue(server.regBodies[1].getString("fingerprint") != server.regBodies[0].getString("fingerprint"))
        assertNull(UsageReporter.fingerprint("", alice))
    }

    @Test fun tookOverOnlyByARecentConnection() {
        val server = FakeServer()
        val sim = Sim(server)
        val lost = 1_796_000_000_000L
        val noSleep: (Long) -> Unit = {}
        assertNull(sim.reporter.tookOver("node-1", lost, noSleep))
        val old = java.time.Instant.ofEpochMilli(lost - 3_600_000).toString()
        server.conflicts = """[{"name":"OLD-PC","platform":"windows","started_at":"$old"}]"""
        assertNull(sim.reporter.tookOver("node-1", lost, noSleep))
        val recent = java.time.Instant.ofEpochMilli(lost + 2_000).toString()
        server.conflicts = """[{"name":"MacBook","platform":"macos","started_at":"$recent"}]"""
        assertEquals("MacBook", sim.reporter.tookOver("node-1", lost, noSleep)?.name)
        sim.target = null
        assertNull(sim.reporter.tookOver("node-1", lost, noSleep))
    }
}
