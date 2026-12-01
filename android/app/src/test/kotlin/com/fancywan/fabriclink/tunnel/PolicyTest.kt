package com.fancywan.fabriclink.tunnel

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PolicyTest {
    @Test fun backoff() = assertEquals(
        listOf(1000L, 2000, 4000, 8000, 16000, 30000, 30000, 30000),
        (1..8).map(::backoffMillis),
    )

    @Test fun events() {
        assertEquals(EventEffect.Connected, classifyEvent("CONNECTED", false, "x"))
        assertEquals(EventEffect.Reconnecting, classifyEvent("RECONNECTING", false, ""))
        assertEquals(EventEffect.None, classifyEvent("TRANSPORT_ERROR", false, "timeout"))
        assertEquals(EventEffect.None, classifyEvent("RESOLVE", false, ""))
        assertEquals(EventEffect.Fatal(TunnelError("auth_failed", "the server rejected the username or password")),
            classifyEvent("AUTH_FAILED", true, "bad"))
        assertEquals("unsupported_auth", (classifyEvent("DYNAMIC_CHALLENGE", true, "") as EventEffect.Fatal).error.code)
        assertEquals(EventEffect.Fatal(TunnelError("openvpn_error", "CERT_VERIFY_FAIL: no peer")),
            classifyEvent("CERT_VERIFY_FAIL", true, " no peer "))
        assertEquals(EventEffect.Fatal(TunnelError("openvpn_error", "CLIENT_HALT")), classifyEvent("CLIENT_HALT", true, ""))
    }

    @Test fun rates() {
        val m = RateMeter()
        assertEquals(RateMeter.Sample(100, 50, null, null), m.sample(100, 50, 0))
        assertEquals(RateMeter.Sample(200, 60, null, null), m.sample(200, 60, 400)) // window < 0.5 s
        assertEquals(RateMeter.Sample(1100, 550, 1000, 500), m.sample(1100, 550, 1000))
        assertEquals(RateMeter.Sample(10, 5, null, null), m.sample(10, 5, 2000)) // counters reset: new baseline
        assertEquals(RateMeter.Sample(4010, 5, 8000, 0), m.sample(4010, 5, 2500))
    }

    @Test fun networkChanges() {
        val t = NetworkChangeTracker()
        assertFalse(t.update("wifi")) // baseline
        assertFalse(t.update("wifi"))
        assertTrue(t.update("cell"))
        assertFalse(t.update(null))
        assertTrue(t.update("cell")) // back after a loss
        assertFalse(NetworkChangeTracker().update(null))
    }

    @Test fun networkAddresses() {
        fun net(a: String, p: Int) = networkAddress(java.net.InetAddress.getByName(a).address, p)
        assertArrayEquals(byteArrayOf(10, 8, 0, 0), net("10.8.3.7", 16))
        assertArrayEquals(byteArrayOf(10, 8, 2, 0), net("10.8.3.7", 23))
        assertArrayEquals(byteArrayOf(1, 1, 1, 1), net("1.1.1.1", 32))
        assertArrayEquals(byteArrayOf(0, 0, 0, 0), net("192.168.1.1", 0))
        assertArrayEquals(java.net.InetAddress.getByName("fd00:1::").address, net("fd00:1::5", 64))
    }
}
