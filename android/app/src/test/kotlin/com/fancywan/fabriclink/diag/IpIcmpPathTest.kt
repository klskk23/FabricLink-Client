package com.fancywan.fabriclink.diag

import com.fancywan.fabriclink.api.AppError
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class IpTest {
    @Test fun parsesAndFormatsLiterals() {
        assertArrayEquals(byteArrayOf(192.toByte(), 0, 2, 1), Ip.parse("192.0.2.1"))
        for (bad in listOf("192.0.2", "192.0.2.256", "01.2.3.4", "1.2.3.4.5", "a.b.c.d", "", "1::2::3", "12345::", "1:2:3:4:5:6:7:8:9", "example.com")) {
            assertNull(bad, Ip.parse(bad))
        }
        val cases = mapOf(
            "2001:db8::1" to "2001:db8::1",
            "2001:0DB8:0000:0000:0000:0000:0000:0001" to "2001:db8::1",
            "::" to "::",
            "::1" to "::1",
            "fe80::1%wlan0" to "fe80::1",
            "1:0:0:2:0:0:0:3" to "1:0:0:2::3",
            "1:0:2:0:3:0:4:0" to "1:0:2:0:3:0:4:0",
            "::ffff:192.0.2.1" to "::ffff:c000:201",
        )
        for ((input, out) in cases) assertEquals(input, out, Ip.format(Ip.parse(input)!!))
    }

    @Test fun reverseNames() {
        assertEquals("1.2.0.192.in-addr.arpa.", Ip.reverseName(Ip.parse("192.0.2.1")!!))
        assertEquals("1.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.8.b.d.0.1.0.0.2.ip6.arpa.", Ip.reverseName(Ip.parse("2001:db8::1")!!))
    }

    @Test fun targets() {
        assertEquals("example.com", Ip.normalizeTarget(" example.com "))
        assertEquals("2001:db8::1", Ip.normalizeTarget("[2001:db8::1]"))
        for (bad in listOf("", "   ", "a b", "-x.com", "a..b", "a".repeat(64) + ".com", "x".repeat(254))) {
            assertEquals(bad, "invalid_target", assertThrows(AppError::class.java) { Ip.normalizeTarget(bad) }.code)
        }
    }

    @Test fun prefixes() {
        val p = Ip.parse("10.8.0.0")!!
        assertTrue(Ip.inPrefix(Ip.parse("10.8.3.4")!!, p, 16))
        assertFalse(Ip.inPrefix(Ip.parse("10.9.0.1")!!, p, 16))
        assertTrue(Ip.inPrefix(Ip.parse("203.0.113.9")!!, Ip.parse("0.0.0.0")!!, 0))
        assertTrue(Ip.inPrefix(Ip.parse("10.8.0.1")!!, Ip.parse("10.8.0.0")!!, 31))
        assertFalse(Ip.inPrefix(Ip.parse("10.8.0.2")!!, Ip.parse("10.8.0.0")!!, 31))
        assertFalse(Ip.inPrefix(Ip.parse("::1")!!, p, 0))
    }
}

class IcmpTest {
    @Test fun echoRequests() {
        val v4 = Icmp.echoRequest(false, 0x1234, 7, Icmp.payload(4))
        assertArrayEquals(byteArrayOf(8, 0), v4.copyOfRange(0, 2))
        assertArrayEquals(byteArrayOf(0x12, 0x34, 0, 7, 'a'.code.toByte(), 'b'.code.toByte(), 'c'.code.toByte(), 'd'.code.toByte()), v4.copyOfRange(4, 12))
        assertEquals(0, Icmp.checksum(v4)) // a valid checksum sums to zero
        val v6 = Icmp.echoRequest(true, 1, 0x0102, ByteArray(0))
        assertEquals(128, v6[0].toInt() and 0xff)
        assertEquals(0, v6[2].toInt() or v6[3].toInt()) // the kernel fills the ICMPv6 checksum
        assertEquals(0x0102, Icmp.requestSeq(true, v6))
        assertEquals(23, Icmp.payload(30).toSet().size)
    }

    @Test fun checksumOddLength() {
        // RFC 1071 example words 0001 f203 f4f5 f6f7 sum to ddf2 (after the carry), checksum 220d.
        assertEquals(0x220d, Icmp.checksum(byteArrayOf(0x00, 0x01, 0xf2.toByte(), 0x03, 0xf4.toByte(), 0xf5.toByte(), 0xf6.toByte(), 0xf7.toByte())))
        assertEquals(0xfffe, Icmp.checksum(byteArrayOf(0x00, 0x01)))
        assertEquals(0xfeff, Icmp.checksum(byteArrayOf(0x01)))
    }

    @Test fun repliesAndQuotedRequests() {
        val reply4 = byteArrayOf(0, 0, 0, 0, 0, 9, 0x01, 0x02)
        assertEquals(0x0102, Icmp.replySeq(false, reply4))
        assertNull(Icmp.replySeq(true, reply4))
        assertNull(Icmp.replySeq(false, reply4, 6))
        assertEquals(5, Icmp.replySeq(true, byteArrayOf(129.toByte(), 0, 0, 0, 0, 0, 0, 5)))
        assertNull(Icmp.requestSeq(false, reply4))
        assertEquals(3, Icmp.requestSeq(false, Icmp.echoRequest(false, 1, 3, ByteArray(8))))
    }

    private fun extErr(origin: Int, type: Int, code: Int, family: Int, addr: ByteArray, order: ByteOrder): ByteArray {
        val b = ByteBuffer.allocate(if (family == 10) 16 + 28 else 16 + 16).order(order)
        b.putInt(113) // EHOSTUNREACH
        b.put(origin.toByte()); b.put(type.toByte()); b.put(code.toByte()); b.put(0)
        b.putInt(0); b.putInt(0)
        b.putShort(family.toShort()); b.putShort(0)
        if (family == 10) b.putInt(0)
        b.put(addr)
        return b.array()
    }

    @Test fun extendedErrors() {
        for (order in listOf(ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN)) {
            val e4 = Icmp.parseExtendedError(extErr(2, 11, 0, 2, byteArrayOf(10, 0, 0, 1), order), order)!!
            assertEquals(113, e4.errno)
            assertEquals("10.0.0.1", Ip.format(e4.offender!!))
            assertEquals(ProbeStatus.TTL_EXCEEDED, Icmp.errorStatus(e4))
            val e6 = Icmp.parseExtendedError(extErr(3, 1, 4, 10, Ip.parse("2001:db8::9")!!, order), order)!!
            assertEquals("2001:db8::9", Ip.format(e6.offender!!))
            assertEquals(ProbeStatus.UNREACHABLE, Icmp.errorStatus(e6))
        }
        assertEquals(ProbeStatus.TTL_EXCEEDED, Icmp.errorStatus(Icmp.ExtendedError(0, 3, 3, 0, null)))
        assertEquals(ProbeStatus.UNREACHABLE, Icmp.errorStatus(Icmp.ExtendedError(0, 2, 3, 1, null)))
        assertEquals(ProbeStatus.ERROR, Icmp.errorStatus(Icmp.ExtendedError(90, 1, 0, 0, null))) // local (EMSGSIZE)
        assertEquals(ProbeStatus.ERROR, Icmp.errorStatus(Icmp.ExtendedError(0, 2, 12, 0, null)))
        assertNull(Icmp.parseExtendedError(ByteArray(8)))
        assertNull(Icmp.parseExtendedError(ByteArray(16))!!.offender)
    }
}

class PingSummaryTest {
    @Test fun summaryMath() {
        val s = PingSummary.of(
            listOf(
                PingReply(1, ProbeStatus.REPLY, 10.0),
                PingReply(2, ProbeStatus.TIMEOUT),
                PingReply(3, ProbeStatus.REPLY, 30.5),
                PingReply(4, ProbeStatus.REPLY, 2.25),
                PingReply(5, ProbeStatus.UNREACHABLE, 4.0), // an error's round trip is not a reply
                PingReply(6, ProbeStatus.REPLY, 20.0),
            ),
        )
        assertEquals(6, s.sent)
        assertEquals(4, s.received)
        assertEquals(33.333, s.lossPercent, 0.0)
        assertEquals(2.25, s.minMs, 0.0)
        assertEquals(30.5, s.maxMs, 0.0)
        assertEquals(15.688, s.avgMs, 0.0)
        val none = PingSummary.of(listOf(PingReply(1, ProbeStatus.TIMEOUT)))
        assertEquals(100.0, none.lossPercent, 0.0)
        assertEquals(0.0, none.minMs, 0.0)
        assertEquals(0.0, none.avgMs, 0.0)
        assertEquals(PingSummary(), PingSummary.of(emptyList()))
    }

    @Test fun limits() {
        assertNull(pingProblem(PingRequest("x")))
        assertNull(pingProblem(PingRequest("x", count = 0, continuous = true)))
        assertTrue(pingProblem(PingRequest("x", count = 101))!!.contains("count"))
        assertTrue(pingProblem(PingRequest("x", intervalMs = 199))!!.contains("interval"))
        assertTrue(pingProblem(PingRequest("x", size = 1401))!!.contains("size"))
        assertTrue(pingProblem(PingRequest("x", timeoutMs = 5001))!!.contains("timeout"))
    }
}

class PathTest {
    private val v4 = { s: String -> Ip.parse(s)!! }
    private val vpn = NetInfo(
        "tun0",
        listOf(
            RouteEntry(v4("0.0.0.0"), 0),
            RouteEntry(v4("10.8.0.0"), 24),
            RouteEntry(v4("198.51.100.0"), 24, RouteType.THROW),
            RouteEntry(Ip.parse("::")!!, 0, RouteType.UNREACHABLE),
        ),
    )
    private val local = NetInfo("wlan0", listOf(RouteEntry(v4("0.0.0.0"), 0)))

    @Test fun systemRoutingFollowsTheVpnRoutes() {
        val nets = Networks(vpn, local)
        assertEquals(PathDecision(DiagPath(PathKind.TUNNEL, "tun0"), Binding.NONE), decidePath(v4("1.1.1.1"), Route.AUTO, nets))
        // An excluded route leaves the VPN.
        assertEquals(DiagPath(PathKind.LOCAL, "wlan0"), decidePath(v4("198.51.100.7"), Route.AUTO, nets).path)
        // A blocked family is neither.
        assertEquals(DiagPath(PathKind.UNKNOWN), decidePath(Ip.parse("2001:db8::1")!!, Route.AUTO, nets).path)
        // Split tunnel: only the pushed routes go through the VPN.
        val split = Networks(vpn.copy(routes = listOf(RouteEntry(v4("10.8.0.0"), 16))), local)
        assertEquals(PathKind.TUNNEL, decidePath(v4("10.8.9.9"), Route.AUTO, split).path.kind)
        assertEquals(DiagPath(PathKind.LOCAL, "wlan0"), decidePath(v4("1.1.1.1"), Route.AUTO, split).path)
        // No VPN: the local network; no network at all: unknown.
        assertEquals(DiagPath(PathKind.LOCAL, "wlan0"), decidePath(v4("1.1.1.1"), Route.AUTO, Networks(null, local)).path)
        assertEquals(DiagPath(PathKind.UNKNOWN), decidePath(v4("1.1.1.1"), Route.AUTO, Networks(null, null)).path)
    }

    @Test fun forcedRoutesBindAndFailWithoutTheirNetwork() {
        val nets = Networks(vpn, local)
        assertEquals(PathDecision(DiagPath(PathKind.LOCAL, "wlan0", forced = true), Binding.LOCAL), decidePath(v4("1.1.1.1"), Route.LOCAL, nets))
        assertEquals(PathDecision(DiagPath(PathKind.TUNNEL, "tun0", forced = true), Binding.VPN), decidePath(v4("198.51.100.7"), Route.TUNNEL, nets))
        assertEquals("not_connected", assertThrows(AppError::class.java) { decidePath(v4("1.1.1.1"), Route.TUNNEL, Networks(null, local)) }.code)
        assertEquals("no_local_network", assertThrows(AppError::class.java) { decidePath(v4("1.1.1.1"), Route.LOCAL, Networks(vpn, null)) }.code)
    }

    @Test fun longestPrefixWins() {
        val routes = listOf(RouteEntry(v4("0.0.0.0"), 0, RouteType.THROW), RouteEntry(v4("10.0.0.0"), 8), RouteEntry(v4("10.1.0.0"), 16, RouteType.THROW))
        assertEquals(RouteType.UNICAST, vpnRouteType(routes, v4("10.2.0.1")))
        assertEquals(RouteType.THROW, vpnRouteType(routes, v4("10.1.0.1")))
        assertEquals(RouteType.THROW, vpnRouteType(routes, v4("8.8.8.8")))
        assertNull(vpnRouteType(routes, Ip.parse("::1")!!))
    }
}
