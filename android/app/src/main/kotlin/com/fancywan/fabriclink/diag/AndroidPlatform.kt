package com.fancywan.fabriclink.diag

import android.content.Context
import android.net.ConnectivityManager
import android.net.DnsResolver
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.RouteInfo
import android.os.Build
import android.os.CancellationSignal
import android.system.ErrnoException
import android.system.OsConstants
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import java.io.Closeable
import java.io.DataInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlin.concurrent.thread
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** [Platform] on Android: networks from ConnectivityManager, sockets bound with [Network.bindSocket]. */
class AndroidPlatform(context: Context, private val useRecvmsg: Boolean = Build.VERSION.SDK_INT >= 33) : Platform {
    private val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java)

    @Suppress("DEPRECATION") // allNetworks: a snapshot is all diagnostics need
    override fun networks(): Networks {
        var vpn: NetInfo? = null
        var local: NetInfo? = null
        var best = -1
        val active = cm.activeNetwork
        for (n in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(n) ?: continue
            val lp = cm.getLinkProperties(n) ?: continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                if (vpn == null || n == active) vpn = info(n, lp)
                continue
            }
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
            // Without a VPN the active network is the system's choice; with one, the best validated network carries it.
            val score = (if (n == active) 100 else 0) +
                (if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) 10 else 0) +
                when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 3
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 2
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 1
                    else -> 0
                }
            if (score > best) {
                best = score
                local = info(n, lp)
            }
        }
        return Networks(vpn, local)
    }

    private fun info(n: Network, lp: LinkProperties) = NetInfo(
        iface = lp.interfaceName,
        routes = lp.routes.mapNotNull { r ->
            val d = r.destination ?: return@mapNotNull null
            val type = if (Build.VERSION.SDK_INT >= 29) {
                when (r.type) {
                    RouteInfo.RTN_THROW -> RouteType.THROW
                    RouteInfo.RTN_UNREACHABLE -> RouteType.UNREACHABLE
                    else -> RouteType.UNICAST
                }
            } else RouteType.UNICAST
            RouteEntry(d.address.address, d.prefixLength, type)
        },
        dns = lp.dnsServers.map { Ip.format(it.address) },
        handle = n,
    )

    private fun network(binding: Binding, nets: Networks): Network? = when (binding) {
        Binding.NONE -> null
        Binding.VPN -> nets.vpn?.handle as Network?
        Binding.LOCAL -> nets.local?.handle as Network?
    }

    override suspend fun resolve(host: String, binding: Binding, nets: Networks): List<ByteArray> {
        val net = network(binding, nets)
        return try {
            blocking(Limits.RESOLVE_TIMEOUT_MS, null) {
                (net?.getAllByName(host) ?: InetAddress.getAllByName(host)).map { it.address }
            }
        } catch (e: TimeoutCancellationException) {
            throw diagError(DiagCodes.DNS_TIMEOUT, "resolving $host timed out")
        } catch (e: UnknownHostException) {
            val timeout = e.cause?.message?.contains("EAI_AGAIN") == true
            throw diagError(if (timeout) DiagCodes.DNS_TIMEOUT else DiagCodes.NOT_FOUND, "$host does not resolve: ${e.message}")
        }
    }

    override fun openProber(dst: ByteArray, size: Int, binding: Binding, nets: Networks): Prober =
        IcmpProber(dst, size, network(binding, nets), useRecvmsg)

    override suspend fun dnsExchange(
        server: ByteArray, query: ByteArray, id: Int, tcp: Boolean, binding: Binding, nets: Networks,
    ): ByteArray {
        val net = network(binding, nets)
        val addr = InetSocketAddress(InetAddress.getByAddress(server), 53)
        val text = Ip.format(server)
        return try {
            if (tcp) {
                val s = Socket()
                blocking(Limits.DNS_SERVER_TIMEOUT_MS + 500, s) {
                    net?.bindSocket(s)
                    s.soTimeout = Limits.DNS_SERVER_TIMEOUT_MS.toInt()
                    s.connect(addr, Limits.DNS_SERVER_TIMEOUT_MS.toInt())
                    s.getOutputStream().write(byteArrayOf((query.size shr 8).toByte(), query.size.toByte()) + query)
                    val input = DataInputStream(s.getInputStream())
                    val reply = ByteArray(input.readUnsignedShort())
                    input.readFully(reply)
                    if (DnsCodec.id(reply) != id) throw diagError(DiagCodes.DNS_ERROR, "mismatched response from $text")
                    reply
                }
            } else {
                val s = DatagramSocket()
                blocking(Limits.DNS_SERVER_TIMEOUT_MS + 500, s) {
                    net?.bindSocket(s)
                    s.soTimeout = Limits.DNS_SERVER_TIMEOUT_MS.toInt()
                    s.connect(addr)
                    s.send(DatagramPacket(query, query.size))
                    val buf = ByteArray(65535)
                    var reply: ByteArray? = null
                    while (reply == null) {
                        val p = DatagramPacket(buf, buf.size)
                        s.receive(p)
                        if (p.length >= 2 && DnsCodec.id(buf) == id) reply = buf.copyOf(p.length)
                    }
                    reply
                }
            }
        } catch (e: TimeoutCancellationException) {
            throw diagError(DiagCodes.DNS_TIMEOUT, "$text did not answer within ${Limits.DNS_SERVER_TIMEOUT_MS} ms")
        } catch (e: SocketTimeoutException) {
            throw diagError(DiagCodes.DNS_TIMEOUT, "$text did not answer within ${Limits.DNS_SERVER_TIMEOUT_MS} ms")
        } catch (e: com.fancywan.fabriclink.api.AppError) {
            throw e
        } catch (e: Exception) {
            throw diagError(DiagCodes.DNS_ERROR, "querying $text failed: $e")
        }
    }

    override suspend fun systemQuery(query: ByteArray, binding: Binding, nets: Networks): ByteArray? {
        if (Build.VERSION.SDK_INT < 29) return null
        val net = network(binding, nets)
        return try {
            withTimeout(Limits.DNS_SYSTEM_TIMEOUT_MS) {
                suspendCancellableCoroutine { c ->
                    val signal = CancellationSignal()
                    c.invokeOnCancellation { signal.cancel() }
                    DnsResolver.getInstance().rawQuery(
                        net, query, DnsResolver.FLAG_NO_CACHE_LOOKUP, Runnable::run, signal,
                        object : DnsResolver.Callback<ByteArray> {
                            override fun onAnswer(answer: ByteArray, rcode: Int) = c.resume(answer)
                            override fun onError(error: DnsResolver.DnsException) {
                                val errno = (error.cause as? ErrnoException)?.errno
                                val code = if (errno == OsConstants.ETIMEDOUT) DiagCodes.DNS_TIMEOUT else DiagCodes.DNS_ERROR
                                c.resumeWithException(diagError(code, "system resolver: ${error.message ?: error.code}"))
                            }
                        },
                    )
                }
            }
        } catch (e: TimeoutCancellationException) {
            throw diagError(DiagCodes.DNS_TIMEOUT, "the system resolver did not answer within ${Limits.DNS_SYSTEM_TIMEOUT_MS} ms")
        }
    }

    override suspend fun reverseName(address: ByteArray): String? = try {
        blocking(Limits.TRACE_NAME_TIMEOUT_MS, null) {
            InetAddress.getByAddress(address).canonicalHostName.takeIf { Ip.parse(it) == null }
        }
    } catch (e: Exception) {
        null
    }

    /**
     * Runs blocking [fn] on its own thread; cancellation or [timeoutMs] return at once and close
     * [resource] (which unblocks a socket), throwing TimeoutCancellationException on timeout.
     */
    private suspend fun <T> blocking(timeoutMs: Long, resource: Closeable?, fn: () -> T): T = try {
        withTimeout(timeoutMs) {
            suspendCancellableCoroutine { c ->
                c.invokeOnCancellation { runCatching { resource?.close() } }
                thread(isDaemon = true, name = "fabriclink-diag") { c.resumeWith(runCatching(fn)) }
            }
        }
    } finally {
        runCatching { resource?.close() }
    }
}
