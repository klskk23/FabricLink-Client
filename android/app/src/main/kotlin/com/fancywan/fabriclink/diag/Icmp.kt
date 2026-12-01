package com.fancywan.fabriclink.diag

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * ICMP echo messages as datagram ("ping") sockets send and receive them: no IP
 * header, the kernel sets the identifier (and the checksums). ICMP errors for
 * our probes arrive on the socket's error queue (IP_RECVERR) as the echo request
 * we sent plus a `sock_extended_err` naming the router that answered.
 */
object Icmp {
    const val ECHO_REQUEST_V4 = 8
    const val ECHO_REPLY_V4 = 0
    const val ECHO_REQUEST_V6 = 128
    const val ECHO_REPLY_V6 = 129

    // Linux socket options and constants not in android.system.OsConstants (stable kernel ABI).
    const val SOL_IP = 0
    const val SOL_IPV6 = 41
    const val IP_RECVERR = 11
    const val IP_RECVTTL = 12
    const val IP_TTL_CMSG = 2
    const val IPV6_RECVERR = 25
    const val IPV6_HOPLIMIT_CMSG = 52
    const val MSG_ERRQUEUE = 0x2000
    const val SO_EE_ORIGIN_LOCAL = 1
    const val SO_EE_ORIGIN_ICMP = 2
    const val SO_EE_ORIGIN_ICMP6 = 3

    fun payload(size: Int) = ByteArray(size) { ('a'.code + it % 23).toByte() }

    /** An echo request; the IPv4 checksum is filled in (the kernel recomputes it for datagram sockets). */
    fun echoRequest(v6: Boolean, id: Int, seq: Int, data: ByteArray): ByteArray {
        val b = ByteArray(8 + data.size)
        b[0] = (if (v6) ECHO_REQUEST_V6 else ECHO_REQUEST_V4).toByte()
        b[4] = (id shr 8).toByte(); b[5] = id.toByte()
        b[6] = (seq shr 8).toByte(); b[7] = seq.toByte()
        data.copyInto(b, 8)
        if (!v6) {
            val sum = checksum(b)
            b[2] = (sum shr 8).toByte(); b[3] = sum.toByte()
        }
        return b
    }

    /** The Internet checksum (RFC 1071). */
    fun checksum(b: ByteArray): Int {
        var sum = 0L
        var i = 0
        while (i + 1 < b.size) {
            sum += ((b[i].toInt() and 0xff) shl 8) or (b[i + 1].toInt() and 0xff)
            i += 2
        }
        if (i < b.size) sum += (b[i].toInt() and 0xff) shl 8
        while (sum shr 16 != 0L) sum = (sum and 0xffff) + (sum shr 16)
        return (sum.inv() and 0xffff).toInt()
    }

    private fun seqOf(b: ByteArray) = ((b[6].toInt() and 0xff) shl 8) or (b[7].toInt() and 0xff)

    /** The sequence number of an echo reply read from the socket, else null. */
    fun replySeq(v6: Boolean, packet: ByteArray, len: Int = packet.size): Int? {
        if (len < 8) return null
        val type = packet[0].toInt() and 0xff
        return if (type == (if (v6) ECHO_REPLY_V6 else ECHO_REPLY_V4)) seqOf(packet) else null
    }

    /** The sequence number of our echo request quoted on the error queue, else null. */
    fun requestSeq(v6: Boolean, packet: ByteArray, len: Int = packet.size): Int? {
        if (len < 8) return null
        val type = packet[0].toInt() and 0xff
        return if (type == (if (v6) ECHO_REQUEST_V6 else ECHO_REQUEST_V4)) seqOf(packet) else null
    }

    /** `struct sock_extended_err` and the offender address after it (SO_EE_OFFENDER). */
    data class ExtendedError(val errno: Int, val origin: Int, val type: Int, val code: Int, val offender: ByteArray?)

    /** Parses the data of an IP_RECVERR / IPV6_RECVERR control message (host byte order, network-order address). */
    fun parseExtendedError(data: ByteArray, order: ByteOrder = ByteOrder.nativeOrder()): ExtendedError? {
        if (data.size < 16) return null
        val bb = ByteBuffer.wrap(data).order(order)
        val errno = bb.getInt(0)
        val origin = data[4].toInt() and 0xff
        val type = data[5].toInt() and 0xff
        val code = data[6].toInt() and 0xff
        var offender: ByteArray? = null
        if (data.size >= 16 + 8) {
            when (bb.getShort(16).toInt()) {
                AF_INET -> offender = data.copyOfRange(20, 24)
                AF_INET6 -> if (data.size >= 16 + 24) offender = data.copyOfRange(24, 40)
            }
        }
        return ExtendedError(errno, origin, type, code, offender)
    }

    private const val AF_INET = 2
    private const val AF_INET6 = 10

    /** What an ICMP error means for a probe. */
    fun errorStatus(e: ExtendedError): ProbeStatus = when (e.origin) {
        SO_EE_ORIGIN_ICMP -> when (e.type) {
            11 -> ProbeStatus.TTL_EXCEEDED
            3 -> ProbeStatus.UNREACHABLE
            else -> ProbeStatus.ERROR
        }
        SO_EE_ORIGIN_ICMP6 -> when (e.type) {
            3 -> ProbeStatus.TTL_EXCEEDED
            1 -> ProbeStatus.UNREACHABLE
            else -> ProbeStatus.ERROR
        }
        else -> ProbeStatus.ERROR
    }
}

/** Rounds to microseconds, as the desktop reports times. */
fun roundMs(v: Double): Double = Math.round(v * 1000) / 1000.0

/** Ping totals over every reply of a run (also those no longer shown). */
data class PingSummary(
    val sent: Int = 0,
    val received: Int = 0,
    val lossPercent: Double = 0.0,
    val minMs: Double = 0.0,
    val avgMs: Double = 0.0,
    val maxMs: Double = 0.0,
    /** Sum of the round trips received. */
    val totalMs: Double = 0.0,
) {
    fun add(r: PingReply): PingSummary {
        val rtt = r.rttMs.takeIf { r.status == ProbeStatus.REPLY }
        val sent2 = sent + 1
        val received2 = received + if (rtt != null) 1 else 0
        val total2 = totalMs + (rtt ?: 0.0)
        return PingSummary(
            sent = sent2,
            received = received2,
            lossPercent = roundMs(100.0 * (sent2 - received2) / sent2),
            minMs = if (rtt != null && (received == 0 || rtt < minMs)) rtt else minMs,
            avgMs = if (received2 > 0) roundMs(total2 / received2) else 0.0,
            maxMs = if (rtt != null && rtt > maxMs) rtt else maxMs,
            totalMs = total2,
        )
    }

    companion object {
        fun of(replies: List<PingReply>) = replies.fold(PingSummary()) { s, r -> s.add(r) }
    }
}
