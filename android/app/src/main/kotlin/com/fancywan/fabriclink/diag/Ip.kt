package com.fancywan.fabriclink.diag

/** IP literals without touching DNS (InetAddress.getByName would resolve names). */
object Ip {
    /** 4 or 16 bytes for an IPv4 or IPv6 literal (an IPv6 zone such as "%wlan0" is ignored), else null. */
    fun parse(text: String): ByteArray? {
        var s = text.trim()
        if (s.contains(':')) {
            val zone = s.indexOf('%')
            if (zone > 0) s = s.substring(0, zone)
            return parse6(s)
        }
        return parse4(s)
    }

    private fun parse4(s: String): ByteArray? {
        val parts = s.split('.')
        if (parts.size != 4) return null
        val out = ByteArray(4)
        for ((i, p) in parts.withIndex()) {
            if (p.isEmpty() || p.length > 3 || !p.all { it in '0'..'9' }) return null
            if (p.length > 1 && p[0] == '0') return null // no octal-looking forms
            val v = p.toInt()
            if (v > 255) return null
            out[i] = v.toByte()
        }
        return out
    }

    private fun parse6(s: String): ByteArray? {
        if (s.isEmpty()) return null
        val halves = s.split("::")
        if (halves.size > 2) return null
        fun groups(part: String): List<String>? = if (part.isEmpty()) emptyList() else part.split(':').takeIf { g -> g.none { it.isEmpty() } }
        val head = groups(halves[0]) ?: return null
        val tail = if (halves.size == 2) groups(halves[1]) ?: return null else emptyList()
        val words = ArrayList<Int>()
        fun add(list: List<String>, last: Boolean): Boolean {
            for ((i, g) in list.withIndex()) {
                if (last && i == list.size - 1 && g.contains('.')) {
                    val v4 = parse4(g) ?: return false
                    words += ((v4[0].toInt() and 0xff) shl 8) or (v4[1].toInt() and 0xff)
                    words += ((v4[2].toInt() and 0xff) shl 8) or (v4[3].toInt() and 0xff)
                    continue
                }
                if (g.length > 4 || !g.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }) return false
                words += g.toInt(16)
            }
            return true
        }
        val headWords: Int
        if (halves.size == 2) {
            if (!add(head, false)) return null
            headWords = words.size
            if (!add(tail, true)) return null
            val missing = 8 - words.size
            if (missing < 1) return null
            repeat(missing) { words.add(headWords, 0) }
        } else {
            if (!add(head, true)) return null
            if (words.size != 8) return null
        }
        val out = ByteArray(16)
        for ((i, w) in words.withIndex()) {
            out[2 * i] = (w shr 8).toByte()
            out[2 * i + 1] = w.toByte()
        }
        return out
    }

    /** Dotted IPv4 or RFC 5952 IPv6 text. */
    fun format(b: ByteArray): String {
        if (b.size == 4) return b.joinToString(".") { (it.toInt() and 0xff).toString() }
        require(b.size == 16) { "not an IP address" }
        val w = IntArray(8) { ((b[2 * it].toInt() and 0xff) shl 8) or (b[2 * it + 1].toInt() and 0xff) }
        // The longest run of two or more zero groups becomes "::" (the first one on a tie).
        var bestStart = -1
        var bestLen = 0
        var i = 0
        while (i < 8) {
            if (w[i] == 0) {
                var j = i
                while (j < 8 && w[j] == 0) j++
                if (j - i > bestLen && j - i >= 2) {
                    bestStart = i
                    bestLen = j - i
                }
                i = j
            } else {
                i++
            }
        }
        val sb = StringBuilder()
        i = 0
        while (i < 8) {
            if (i == bestStart) {
                sb.append("::")
                i += bestLen
                continue
            }
            if (sb.isNotEmpty() && !sb.endsWith(":")) sb.append(':')
            sb.append(Integer.toHexString(w[i]))
            i++
        }
        return sb.toString()
    }

    /** The PTR name of an address, e.g. "4.3.2.1.in-addr.arpa.". */
    fun reverseName(b: ByteArray): String {
        if (b.size == 4) return "${b[3].toInt() and 0xff}.${b[2].toInt() and 0xff}.${b[1].toInt() and 0xff}.${b[0].toInt() and 0xff}.in-addr.arpa."
        val hex = "0123456789abcdef"
        val sb = StringBuilder()
        for (i in b.indices.reversed()) {
            val v = b[i].toInt() and 0xff
            sb.append(hex[v and 0x0f]).append('.').append(hex[v shr 4]).append('.')
        }
        return sb.append("ip6.arpa.").toString()
    }

    private val HOST = Regex("^[A-Za-z0-9_](?:[A-Za-z0-9_.-]*[A-Za-z0-9_])?\\.?$")

    /** A trimmed IP literal (brackets removed) or host name; throws invalid_target otherwise. */
    fun normalizeTarget(target: String): String {
        var t = target.trim()
        if (t.startsWith("[") && t.endsWith("]")) t = t.substring(1, t.length - 1)
        if (t.isEmpty()) throw diagError(DiagCodes.INVALID_TARGET, "target is empty")
        if (t.length > Limits.MAX_TARGET_LENGTH) throw diagError(DiagCodes.INVALID_TARGET, "target is longer than ${Limits.MAX_TARGET_LENGTH} characters")
        if (parse(t) != null) return t
        if (!HOST.matches(t) || t.contains("..")) throw diagError(DiagCodes.INVALID_TARGET, "\"$t\" is not a host name or IP address")
        if (t.trimEnd('.').split('.').any { it.length > 63 }) {
            throw diagError(DiagCodes.INVALID_TARGET, "a label of \"$t\" is longer than 63 characters")
        }
        return t
    }

    /** True when [ip] lies in [prefix]/[length] (same family). */
    fun inPrefix(ip: ByteArray, prefix: ByteArray, length: Int): Boolean {
        if (ip.size != prefix.size || length < 0 || length > ip.size * 8) return false
        var bits = length
        var i = 0
        while (bits > 0) {
            val mask = if (bits >= 8) 0xff else (0xff shl (8 - bits)) and 0xff
            if ((ip[i].toInt() and mask) != (prefix[i].toInt() and mask)) return false
            bits -= 8
            i++
        }
        return true
    }
}
