package com.fancywan.fabriclink.diag

import android.net.Network
import android.os.Build
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructCmsghdr
import android.system.StructMsghdr
import android.system.StructPollfd
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.io.FileDescriptor
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread
import kotlin.random.Random

/**
 * ICMP echo over a datagram ("ping") socket, which Android lets every app open
 * (no root, no raw socket). The TTL is set per probe (IP_TTL / IPV6_UNICAST_HOPS);
 * echo replies are read from the socket, and the ICMP errors routers send back
 * (time exceeded, unreachable) from its error queue (IP_RECVERR).
 *
 * On Android 13+ [Os.recvmsg] returns the control message naming the router
 * (SO_EE_OFFENDER) and the reply TTL. Older versions only have recvfrom: an
 * error still ends the probe with its round trip, but without the router's
 * address and type (taken as "TTL exceeded" below the default TTL, else
 * "unreachable"), and without reply TTLs.
 */
class IcmpProber(
    dst: ByteArray,
    size: Int,
    network: Network?,
    private val useRecvmsg: Boolean = Build.VERSION.SDK_INT >= 33,
) : Prober {
    private val v6 = dst.size == 16
    private val address = InetAddress.getByAddress(dst)
    private val dstText = Ip.format(dst)
    private val data = Icmp.payload(size)
    private val id = Random.nextInt(0x10000)
    private val level = if (v6) Icmp.SOL_IPV6 else Icmp.SOL_IP
    private val fd: FileDescriptor

    private class Waiter(val sent: Long, val ttl: Int, val result: CompletableDeferred<ProbeResult>)

    private val waiters = ConcurrentHashMap<Int, Waiter>()
    private val sendLock = Any()
    private var ttl = 0 // guarded by sendLock
    @Volatile private var closed = false

    init {
        fd = try {
            Os.socket(if (v6) OsConstants.AF_INET6 else OsConstants.AF_INET, OsConstants.SOCK_DGRAM,
                if (v6) OsConstants.IPPROTO_ICMPV6 else OsConstants.IPPROTO_ICMP)
        } catch (e: ErrnoException) {
            val denied = e.errno == OsConstants.EACCES || e.errno == OsConstants.EPERM
            throw diagError(if (denied) DiagCodes.PERMISSION else DiagCodes.INTERNAL, "opening an ICMP socket failed: ${e.message}")
        }
        try {
            network?.bindSocket(fd)
        } catch (e: Exception) {
            runCatching { Os.close(fd) }
            throw diagError(DiagCodes.BIND_FAILED, "binding the socket to the network failed: $e")
        }
        runCatching { Os.setsockoptInt(fd, level, if (v6) Icmp.IPV6_RECVERR else Icmp.IP_RECVERR, 1) }
        if (useRecvmsg) {
            runCatching { Os.setsockoptInt(fd, level, if (v6) OsConstants.IPV6_RECVHOPLIMIT else Icmp.IP_RECVTTL, 1) }
        }
        thread(name = "fabriclink-icmp", isDaemon = true) { read() }
    }

    override suspend fun probe(seq: Int, ttl: Int, timeoutMs: Long): ProbeResult {
        if (closed) return ProbeResult(ProbeStatus.ERROR)
        val s = seq and 0xffff
        val result = CompletableDeferred<ProbeResult>()
        val packet = Icmp.echoRequest(v6, id, s, data)
        try {
            synchronized(sendLock) {
                if (ttl != this.ttl) {
                    Os.setsockoptInt(fd, level, if (v6) OsConstants.IPV6_UNICAST_HOPS else OsConstants.IP_TTL, ttl)
                    this.ttl = ttl
                }
                waiters[s] = Waiter(System.nanoTime(), ttl, result)
                Os.sendto(fd, packet, 0, packet.size, 0, address, 0)
            }
        } catch (e: ErrnoException) {
            waiters.remove(s)
            val unreachable = e.errno == OsConstants.ENETUNREACH || e.errno == OsConstants.EHOSTUNREACH
            return ProbeResult(if (unreachable) ProbeStatus.UNREACHABLE else ProbeStatus.ERROR)
        } catch (e: Exception) {
            waiters.remove(s)
            return ProbeResult(ProbeStatus.ERROR)
        }
        return try {
            withTimeoutOrNull(timeoutMs) { result.await() } ?: ProbeResult(ProbeStatus.TIMEOUT)
        } finally {
            waiters.remove(s)
        }
    }

    override fun close() {
        closed = true
    }

    private fun complete(seq: Int, status: ProbeStatus, from: String?, ttl: Int?, received: Long) {
        val w = waiters.remove(seq) ?: return
        w.result.complete(ProbeResult(status, from, (received - w.sent) / 1e6, ttl))
    }

    /** Reads replies and errors until closed, then closes the socket. */
    private fun read() {
        val pfd = StructPollfd().also {
            it.fd = fd
            it.events = OsConstants.POLLIN.toShort()
        }
        val buf = ByteArray(2048)
        try {
            while (!closed) {
                pfd.revents = 0
                val n = try {
                    Os.poll(arrayOf(pfd), 200)
                } catch (e: ErrnoException) {
                    if (e.errno == OsConstants.EINTR) continue else break
                }
                if (n <= 0) continue
                val rev = pfd.revents.toInt()
                if (rev and OsConstants.POLLERR != 0) drainErrors(buf)
                if (rev and OsConstants.POLLIN != 0) readReply(buf)
                if (rev and OsConstants.POLLNVAL != 0) break
            }
        } finally {
            runCatching { Os.close(fd) }
        }
    }

    private fun control() = arrayOf(StructCmsghdr(0, 0, ByteArray(256)))

    private fun intOf(c: StructCmsghdr): Int? =
        c.cmsg_data.takeIf { it.size >= 4 }?.let { ByteBuffer.wrap(it).order(java.nio.ByteOrder.nativeOrder()).getInt(0) }

    private fun readReply(buf: ByteArray) {
        try {
            val n: Int
            val from: InetAddress?
            var replyTtl: Int? = null
            if (useRecvmsg) {
                val msg = StructMsghdr(InetSocketAddress(0), arrayOf(ByteBuffer.wrap(buf)), control(), 0)
                n = Os.recvmsg(fd, msg, MSG_DONTWAIT)
                from = (msg.msg_name as? InetSocketAddress)?.address
                msg.msg_control?.firstOrNull {
                    it.cmsg_level == level && it.cmsg_type == (if (v6) Icmp.IPV6_HOPLIMIT_CMSG else Icmp.IP_TTL_CMSG)
                }?.let { replyTtl = intOf(it) }
            } else {
                val src = InetSocketAddress(0)
                n = Os.recvfrom(fd, buf, 0, buf.size, MSG_DONTWAIT, src)
                from = src.address
            }
            val received = System.nanoTime()
            val seq = Icmp.replySeq(v6, buf, n) ?: return
            val fromText = from?.address?.let(Ip::format)
            if (fromText != null && fromText != dstText) return
            complete(seq, ProbeStatus.REPLY, dstText, replyTtl, received)
        } catch (e: ErrnoException) {
            // A pending ICMP error is reported once by a normal read; the error queue has the details.
        } catch (e: Exception) {
            // Keep reading.
        }
    }

    private fun drainErrors(buf: ByteArray) {
        repeat(64) {
            try {
                val received = System.nanoTime()
                if (useRecvmsg) {
                    val msg = StructMsghdr(InetSocketAddress(0), arrayOf(ByteBuffer.wrap(buf)), control(), 0)
                    val n = Os.recvmsg(fd, msg, Icmp.MSG_ERRQUEUE or MSG_DONTWAIT)
                    val seq = Icmp.requestSeq(v6, buf, n) ?: return@repeat
                    val ext = msg.msg_control?.firstOrNull {
                        it.cmsg_level == level && it.cmsg_type == (if (v6) Icmp.IPV6_RECVERR else Icmp.IP_RECVERR)
                    }?.let { Icmp.parseExtendedError(it.cmsg_data) }
                    val status = ext?.let(Icmp::errorStatus) ?: guess(seq)
                    complete(seq, status, ext?.offender?.let(Ip::format), null, received)
                } else {
                    val n = Os.recvfrom(fd, buf, 0, buf.size, Icmp.MSG_ERRQUEUE or MSG_DONTWAIT, null)
                    val seq = Icmp.requestSeq(v6, buf, n) ?: return@repeat
                    complete(seq, guess(seq), null, null, received)
                }
            } catch (e: ErrnoException) {
                return // EAGAIN: the queue is empty
            } catch (e: Exception) {
                return
            }
        }
    }

    /** Without the error's type: below the default TTL it is most likely a router's "time exceeded". */
    private fun guess(seq: Int): ProbeStatus =
        if ((waiters[seq]?.ttl ?: Limits.DEFAULT_TTL) < Limits.DEFAULT_TTL) ProbeStatus.TTL_EXCEEDED else ProbeStatus.UNREACHABLE

    private companion object {
        const val MSG_DONTWAIT = 0x40
    }
}
