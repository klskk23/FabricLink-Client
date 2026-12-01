package com.fancywan.fabriclink.diag

import java.io.ByteArrayOutputStream

/** DNS messages: one-question queries (with EDNS0) and the answer section of replies. */
object DnsCodec {
    private const val CLASS_IN = 1
    private const val TYPE_OPT = 41
    const val EDNS_SIZE = 1232

    private val RCODES = mapOf(0 to "NOERROR", 1 to "FORMERR", 2 to "SERVFAIL", 3 to "NXDOMAIN", 4 to "NOTIMP", 5 to "REFUSED")

    fun typeName(code: Int): String = DnsType.entries.firstOrNull { it.code == code }?.name ?: "TYPE$code"

    /** The query name and type of [req], as the desktop: an IP is looked up as PTR only; no type means PTR for an IP, else A. */
    fun question(req: DnsRequest): Pair<String, DnsType> {
        val target = Ip.normalizeTarget(req.target)
        val ip = Ip.parse(target)
        val type = req.type ?: if (ip != null) DnsType.PTR else DnsType.A
        if (ip != null) {
            if (type != DnsType.PTR) throw diagError(DiagCodes.INVALID_REQUEST, "an IP address can only be looked up as PTR")
            return Ip.reverseName(ip) to type
        }
        return (if (target.endsWith(".")) target else "$target.") to type
    }

    /** A recursive query for [name] (absolute or relative) with an EDNS0 OPT record. */
    fun buildQuery(id: Int, name: String, type: Int): ByteArray {
        val out = ByteArrayOutputStream()
        fun u16(v: Int) { out.write(v shr 8 and 0xff); out.write(v and 0xff) }
        u16(id and 0xffff)
        u16(0x0100) // RD
        u16(1); u16(0); u16(0); u16(1)
        writeName(out, name)
        u16(type); u16(CLASS_IN)
        // OPT: root name, type, UDP payload size, extended rcode/version/flags, no data.
        out.write(0)
        u16(TYPE_OPT); u16(EDNS_SIZE); u16(0); u16(0); u16(0)
        return out.toByteArray()
    }

    private fun writeName(out: ByteArrayOutputStream, name: String) {
        val trimmed = name.removeSuffix(".")
        var total = 1
        if (trimmed.isNotEmpty()) {
            for (label in trimmed.split('.')) {
                val bytes = label.toByteArray(Charsets.US_ASCII)
                if (bytes.isEmpty() || bytes.size > 63) throw diagError(DiagCodes.INVALID_TARGET, "$name is not a valid DNS name")
                total += bytes.size + 1
                out.write(bytes.size)
                out.write(bytes)
            }
        }
        if (total > 255) throw diagError(DiagCodes.INVALID_TARGET, "$name is not a valid DNS name")
        out.write(0)
    }

    fun id(reply: ByteArray): Int? = if (reply.size >= 2) u16(reply, 0) else null

    /** The TC bit: the answer did not fit into the UDP reply. */
    fun truncated(reply: ByteArray): Boolean = reply.size >= 12 && (reply[2].toInt() and 0x02) != 0

    data class Reply(val rcode: String, val answers: List<DnsAnswer>)

    /**
     * Checks that [reply] answers the query ([id] unless null, [name], [type]) and returns its rcode
     * and the A, AAAA, CNAME, MX, TXT, NS and PTR records of the answer section.
     */
    fun parseReply(reply: ByteArray, id: Int?, name: String, type: Int): Reply {
        val bad = { diagError(DiagCodes.DNS_ERROR, "the server sent an invalid response") }
        if (reply.size < 12) throw bad()
        val flags = u16(reply, 2)
        if ((id != null && u16(reply, 0) != id) || flags and 0x8000 == 0) throw bad()
        val qd = u16(reply, 4)
        val an = u16(reply, 6)
        val r = Reader(reply, 12)
        try {
            if (qd < 1) throw diagError(DiagCodes.DNS_ERROR, "the response does not match the question")
            val qname = r.name()
            val qtype = r.u16()
            r.u16()
            if (!qname.equals(name.let { if (it.endsWith(".")) it else "$it." }, ignoreCase = true) || qtype != type) {
                throw diagError(DiagCodes.DNS_ERROR, "the response does not match the question")
            }
            repeat(qd - 1) { r.name(); r.u16(); r.u16() }
            val rc = flags and 0x0f
            val answers = ArrayList<DnsAnswer>()
            for (i in 0 until an) {
                if (answers.size >= Limits.DNS_MAX_ANSWERS) break
                val owner = r.name()
                val rtype = r.u16()
                r.u16() // class
                val ttl = r.u32()
                val len = r.u16()
                val start = r.pos
                if (start + len > reply.size) throw bad()
                val value: String? = when (rtype) {
                    DnsType.A.code -> if (len == 4) Ip.format(reply.copyOfRange(start, start + 4)) else throw bad()
                    DnsType.AAAA.code -> if (len == 16) Ip.format(reply.copyOfRange(start, start + 16)) else throw bad()
                    DnsType.CNAME.code, DnsType.NS.code, DnsType.PTR.code -> Reader(reply, start).name()
                    DnsType.MX.code -> {
                        val rr = Reader(reply, start)
                        val pref = rr.u16()
                        "$pref ${rr.name()}"
                    }
                    DnsType.TXT.code -> {
                        val parts = ArrayList<String>()
                        var p = start
                        while (p < start + len) {
                            val n = reply[p].toInt() and 0xff
                            if (p + 1 + n > start + len) throw bad()
                            parts += String(reply, p + 1, n, Charsets.UTF_8)
                            p += 1 + n
                        }
                        parts.joinToString(" ").let { if (it.length > Limits.DNS_MAX_TEXT) it.take(Limits.DNS_MAX_TEXT) + "…" else it }
                    }
                    else -> null
                }
                r.pos = start + len
                if (value != null) answers += DnsAnswer(owner, typeName(rtype), ttl, value)
            }
            return Reply(RCODES[rc] ?: "RCODE$rc", answers)
        } catch (e: IndexOutOfBoundsException) {
            throw bad()
        }
    }

    private fun u16(b: ByteArray, at: Int) = ((b[at].toInt() and 0xff) shl 8) or (b[at + 1].toInt() and 0xff)

    private class Reader(val b: ByteArray, var pos: Int) {
        fun u8(): Int {
            if (pos >= b.size) throw IndexOutOfBoundsException()
            return b[pos++].toInt() and 0xff
        }

        fun u16(): Int = (u8() shl 8) or u8()
        fun u32(): Long = (u16().toLong() shl 16) or u16().toLong()

        /** A possibly compressed name, absolute with a trailing dot ("." for the root). */
        fun name(): String {
            val sb = StringBuilder()
            var p = pos
            var jumped = false
            var jumps = 0
            while (true) {
                if (p >= b.size) throw IndexOutOfBoundsException()
                val len = b[p].toInt() and 0xff
                when {
                    len == 0 -> {
                        if (!jumped) pos = p + 1
                        return if (sb.isEmpty()) "." else sb.toString()
                    }
                    len and 0xc0 == 0xc0 -> {
                        if (p + 1 >= b.size || ++jumps > 32) throw IndexOutOfBoundsException()
                        if (!jumped) pos = p + 2
                        jumped = true
                        p = ((len and 0x3f) shl 8) or (b[p + 1].toInt() and 0xff)
                    }
                    len and 0xc0 != 0 -> throw IndexOutOfBoundsException()
                    else -> {
                        if (p + 1 + len > b.size) throw IndexOutOfBoundsException()
                        for (i in p + 1..p + len) {
                            val c = b[i].toInt() and 0xff
                            if (c == '.'.code || c == '\\'.code) sb.append('\\')
                            if (c in 0x21..0x7e) sb.append(c.toChar()) else sb.append(String.format(java.util.Locale.ROOT, "\\%03d", c))
                        }
                        sb.append('.')
                        p += 1 + len
                    }
                }
            }
        }
    }
}
