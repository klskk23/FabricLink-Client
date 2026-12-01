package com.fancywan.fabriclink.diag

import com.fancywan.fabriclink.api.AppError
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/** Builds DNS replies for tests: the question of a query, then answer records. */
class ReplyBuilder(val id: Int, val name: String, val type: Int, val rcode: Int = 0, val truncated: Boolean = false) {
    private val records = ByteArrayOutputStream()
    private var count = 0

    /** A record whose owner is a pointer to the question name (offset 12). */
    fun record(type: Int, ttl: Long, data: ByteArray, owner: ByteArray = byteArrayOf(0xc0.toByte(), 12)): ReplyBuilder {
        records.write(owner)
        records.write(u16(type)); records.write(u16(1))
        records.write(byteArrayOf((ttl shr 24).toByte(), (ttl shr 16).toByte(), (ttl shr 8).toByte(), ttl.toByte()))
        records.write(u16(data.size)); records.write(data)
        count++
        return this
    }

    fun build(): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(u16(id))
        out.write(u16(0x8180 or rcode or (if (truncated) 0x0200 else 0)))
        out.write(u16(1)); out.write(u16(count)); out.write(u16(0)); out.write(u16(0))
        out.write(name(name))
        out.write(u16(type)); out.write(u16(1))
        out.write(records.toByteArray())
        return out.toByteArray()
    }

    companion object {
        fun u16(v: Int) = byteArrayOf((v shr 8).toByte(), v.toByte())
        fun name(n: String): ByteArray {
            val out = ByteArrayOutputStream()
            for (l in n.removeSuffix(".").split('.').filter { it.isNotEmpty() }) {
                out.write(l.length); out.write(l.toByteArray())
            }
            out.write(0)
            return out.toByteArray()
        }
    }
}

class DnsCodecTest {
    @Test fun queryHasQuestionAndEdns() {
        val q = DnsCodec.buildQuery(0x1234, "example.com.", DnsType.AAAA.code)
        assertEquals(0x12, q[0].toInt()); assertEquals(0x34, q[1].toInt())
        assertEquals(0x01, q[2].toInt()) // RD
        assertEquals(1, q[5].toInt()) // QDCOUNT
        assertEquals(1, q[11].toInt()) // ARCOUNT (OPT)
        val name = ReplyBuilder.name("example.com")
        assertArrayEquals(name, q.copyOfRange(12, 12 + name.size))
        assertEquals(28, q[12 + name.size + 1].toInt())
        // OPT: root, type 41, payload size 1232.
        val opt = q.copyOfRange(q.size - 11, q.size)
        assertEquals(0, opt[0].toInt()); assertEquals(41, opt[2].toInt())
        assertEquals(DnsCodec.EDNS_SIZE, ((opt[3].toInt() and 0xff) shl 8) or (opt[4].toInt() and 0xff))
    }

    @Test fun invalidNamesAreRejected() {
        assertThrows(AppError::class.java) { DnsCodec.buildQuery(1, "a".repeat(64) + ".com.", 1) }
        assertThrows(AppError::class.java) { DnsCodec.buildQuery(1, "a..b.", 1) }
    }

    @Test fun questionFollowsTheDesktopRules() {
        assertEquals("example.com." to DnsType.A, DnsCodec.question(DnsRequest("  example.com ")))
        assertEquals("example.com." to DnsType.MX, DnsCodec.question(DnsRequest("example.com.", DnsType.MX)))
        assertEquals("4.3.2.1.in-addr.arpa." to DnsType.PTR, DnsCodec.question(DnsRequest("1.2.3.4")))
        assertEquals("invalid_request", assertThrows(AppError::class.java) { DnsCodec.question(DnsRequest("1.2.3.4", DnsType.A)) }.code)
        assertEquals("invalid_target", assertThrows(AppError::class.java) { DnsCodec.question(DnsRequest("not a host")) }.code)
    }

    @Test fun parsesEveryRecordType() {
        val r = ReplyBuilder(7, "example.com.", DnsType.A.code)
            .record(DnsType.A.code, 300, byteArrayOf(192.toByte(), 0, 2, 1))
            .record(DnsType.AAAA.code, 60, Ip.parse("2001:db8::1")!!)
            .record(DnsType.CNAME.code, 5, ReplyBuilder.name("www.example.net"))
            .record(DnsType.NS.code, 5, byteArrayOf(2, 'n'.code.toByte(), 's'.code.toByte(), 0xc0.toByte(), 12))
            .record(DnsType.PTR.code, 5, ReplyBuilder.name("host.example"))
            .record(DnsType.MX.code, 5, ReplyBuilder.u16(10) + ReplyBuilder.name("mail.example.com"))
            .record(DnsType.TXT.code, 5, byteArrayOf(2, 'h'.code.toByte(), 'i'.code.toByte(), 3, 'y'.code.toByte(), 'o'.code.toByte(), 'u'.code.toByte()))
            .record(6, 5, ByteArray(22)) // SOA: skipped
            .build()
        val p = DnsCodec.parseReply(r, 7, "example.com.", DnsType.A.code)
        assertEquals("NOERROR", p.rcode)
        assertEquals(
            listOf(
                DnsAnswer("example.com.", "A", 300, "192.0.2.1"),
                DnsAnswer("example.com.", "AAAA", 60, "2001:db8::1"),
                DnsAnswer("example.com.", "CNAME", 5, "www.example.net."),
                DnsAnswer("example.com.", "NS", 5, "ns.example.com."),
                DnsAnswer("example.com.", "PTR", 5, "host.example."),
                DnsAnswer("example.com.", "MX", 5, "10 mail.example.com."),
                DnsAnswer("example.com.", "TXT", 5, "hi you"),
            ),
            p.answers,
        )
    }

    @Test fun rcodesAndLimits() {
        assertEquals("NXDOMAIN", DnsCodec.parseReply(ReplyBuilder(1, "x.test.", 1, rcode = 3).build(), 1, "x.test", 1).rcode)
        assertEquals("REFUSED", DnsCodec.parseReply(ReplyBuilder(1, "x.test.", 1, rcode = 5).build(), 1, "x.test.", 1).rcode)
        assertEquals("RCODE9", DnsCodec.parseReply(ReplyBuilder(1, "x.test.", 1, rcode = 9).build(), 1, "x.test.", 1).rcode)
        val many = ReplyBuilder(1, "x.test.", 1)
        repeat(60) { many.record(1, 1, byteArrayOf(10, 0, 0, it.toByte())) }
        assertEquals(Limits.DNS_MAX_ANSWERS, DnsCodec.parseReply(many.build(), 1, "x.test.", 1).answers.size)
        val long = ByteArray(1 + 255) { if (it == 0) 255.toByte() else 'a'.code.toByte() }
        val txt = DnsCodec.parseReply(ReplyBuilder(1, "x.test.", 16).record(16, 1, long + long + long).build(), 1, "x.test.", 16).answers[0].value
        assertEquals(Limits.DNS_MAX_TEXT + 1, txt.length)
        assertTrue(txt.endsWith("…"))
    }

    @Test fun mismatchedOrBrokenRepliesAreErrors() {
        val ok = ReplyBuilder(5, "a.test.", 1).record(1, 1, byteArrayOf(1, 2, 3, 4)).build()
        fun code(b: ByteArray, id: Int? = 5, name: String = "a.test.", type: Int = 1) =
            assertThrows(AppError::class.java) { DnsCodec.parseReply(b, id, name, type) }.code
        assertEquals("dns_error", code(ok, id = 6))
        assertEquals("dns_error", code(ok, name = "b.test."))
        assertEquals("dns_error", code(ok, type = 28))
        assertEquals("dns_error", code(ok.copyOf(ok.size - 2)))
        assertEquals("dns_error", code(ByteArray(5)))
        // A query (QR clear) is not a response.
        assertEquals("dns_error", code(DnsCodec.buildQuery(5, "a.test.", 1)))
        // The system resolver's id is not checked.
        assertEquals(1, DnsCodec.parseReply(ok, null, "A.TEST.", 1).answers.size)
        // A pointer loop does not hang.
        val loop = ReplyBuilder(5, "a.test.", 5).record(5, 1, byteArrayOf(0xc0.toByte(), 0), owner = byteArrayOf(0xc0.toByte(), 12)).build()
        val at = loop.size - 2
        loop[at] = (0xc0 or (at shr 8)).toByte(); loop[at + 1] = at.toByte()
        assertEquals("dns_error", code(loop, type = 5))
    }

    @Test fun truncationFlag() {
        assertTrue(DnsCodec.truncated(ReplyBuilder(1, "a.", 1, truncated = true).build()))
        assertFalse(DnsCodec.truncated(ReplyBuilder(1, "a.", 1).build()))
        assertNull(DnsCodec.id(ByteArray(1)))
    }
}
