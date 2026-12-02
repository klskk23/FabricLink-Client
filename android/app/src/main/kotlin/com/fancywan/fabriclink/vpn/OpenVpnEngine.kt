package com.fancywan.fabriclink.vpn

import android.app.PendingIntent
import android.net.IpPrefix
import android.net.VpnService
import android.os.Build
import com.fancywan.fabriclink.tunnel.ConnectRequest
import com.fancywan.fabriclink.tunnel.Engine
import com.fancywan.fabriclink.tunnel.EngineListener
import com.fancywan.fabriclink.tunnel.EngineResult
import com.fancywan.fabriclink.tunnel.networkAddress
import net.openvpn.ovpn3.ClientAPI_Config
import net.openvpn.ovpn3.ClientAPI_Event
import net.openvpn.ovpn3.ClientAPI_LogInfo
import net.openvpn.ovpn3.ClientAPI_OpenVPNClient
import net.openvpn.ovpn3.ClientAPI_ProvideCreds
import net.openvpn.ovpn3.DnsOptions
import java.net.InetAddress

/** One OpenVPN3 Core session whose tun interface is built by [service]. */
class OpenVpnEngine(
    private val service: VpnService,
    private val req: ConnectRequest,
    private val listener: EngineListener,
    private val guiVersion: String,
    private val configureIntent: PendingIntent?,
) : Engine {
    companion object {
        init { System.loadLibrary("ovpn3") }
        private const val AF_INET = 2
        private const val AF_INET6 = 10
    }

    private val client = Client()
    private var closed = false // guarded by this

    override fun run(): EngineResult {
        val cfg = ClientAPI_Config().apply {
            content = req.profile
            disableClientCert = true // FabricLink profiles authenticate with username/password only
            compressionMode = "asym" // the servers push `comp-lzo no`, rejected in the default mode
            guiVersion = this@OpenVpnEngine.guiVersion
            enableRouteEmulation = Build.VERSION.SDK_INT < 33 // excludeRoute exists from Android 13
        }
        val eval = client.eval_config(cfg)
        if (eval.error) return EngineResult.ConfigError(eval.message)
        val creds = ClientAPI_ProvideCreds().apply { username = req.username; password = req.password }
        val st = client.provide_creds(creds)
        creds.delete()
        if (st.error) return EngineResult.ConfigError(st.message)
        val res = client.connect()
        return EngineResult.Ended(res.error, listOf(res.status, res.message).filter { it.isNotBlank() }.joinToString(": "))
    }

    @Synchronized override fun stop() { if (!closed) client.stop() }

    @Synchronized override fun reconnect() { if (!closed) client.reconnect(0) }

    @Synchronized override fun pause(reason: String) { if (!closed) client.pause(reason) }

    @Synchronized override fun resume() { if (!closed) client.resume() }

    @Synchronized override fun stats(): Pair<Long, Long>? {
        if (closed) return null
        val s = client.transport_stats()
        return s.bytesIn to s.bytesOut
    }

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        client.delete()
    }

    /** OpenVPN3 Core callbacks; all run on the thread inside [run]. */
    private inner class Client : ClientAPI_OpenVPNClient() {
        private var builder: VpnService.Builder? = null

        private inline fun build(what: String, fn: VpnService.Builder.() -> Unit): Boolean {
            val b = builder ?: return false
            return try {
                b.fn()
                true
            } catch (e: Exception) {
                listener.onLog("fabriclink: tun $what rejected: ${e.message}")
                false
            }
        }

        override fun tun_builder_new(): Boolean {
            builder = service.Builder().setSession(req.node.name).also { b ->
                configureIntent?.let { b.setConfigureIntent(it) }
            }
            return true
        }

        override fun tun_builder_set_layer(layer: Int) = layer == 3
        override fun tun_builder_set_remote_address(address: String, ipv6: Boolean) = true
        override fun tun_builder_set_route_metric_default(metric: Int) = true

        override fun tun_builder_add_address(address: String, prefix_length: Int, gateway: String, ipv6: Boolean, net30: Boolean) =
            build("address") {
                addAddress(address, prefix_length)
                if (!ipv6) listener.onTunnelAddress(address)
            }

        override fun tun_builder_reroute_gw(ipv4: Boolean, ipv6: Boolean, flags: Long) = build("default route") {
            if (ipv4) addRoute("0.0.0.0", 0)
            if (ipv6) addRoute("::", 0)
        }

        override fun tun_builder_add_route(address: String, prefix_length: Int, metric: Int, ipv6: Boolean) = build("route") {
            addRoute(network(address, prefix_length), prefix_length)
        }

        override fun tun_builder_exclude_route(address: String, prefix_length: Int, metric: Int, ipv6: Boolean) =
            Build.VERSION.SDK_INT >= 33 && build("excluded route") {
                excludeRoute(IpPrefix(network(address, prefix_length), prefix_length))
            }

        override fun tun_builder_set_dns_options(dns: DnsOptions) = build("DNS") {
            for (server in dns.servers.values) for (a in server.addresses) addDnsServer(a.address)
            for (d in dns.search_domains) addSearchDomain(d.domain)
        }

        override fun tun_builder_set_mtu(mtu: Int) = build("MTU") { setMtu(mtu) }

        // The session is named after the node (tun_builder_new); pushed names are ignored.
        override fun tun_builder_set_session_name(name: String) = true

        /** A blocked family is routed into the tunnel, where the core drops it. */
        override fun tun_builder_set_allow_family(af: Int, allow: Boolean) = allow || build("blocked family") {
            when (af) {
                AF_INET -> addRoute("0.0.0.0", 0)
                AF_INET6 -> addRoute("::", 0)
            }
        }

        override fun tun_builder_set_allow_local_dns(allow: Boolean) = true

        // Not supported by FabricLink; accepted and ignored so a pushed option does not abort the session.
        override fun tun_builder_add_wins_server(address: String) = true
        override fun tun_builder_add_proxy_bypass(bypass_host: String) = true
        override fun tun_builder_set_proxy_auto_config_url(url: String) = true
        override fun tun_builder_set_proxy_http(host: String, port: Int) = true
        override fun tun_builder_set_proxy_https(host: String, port: Int) = true

        /** The core owns the returned descriptor and closes it on teardown. */
        override fun tun_builder_establish(): Int {
            val b = builder ?: return -1
            return try {
                b.establish()?.detachFd() ?: -1
            } catch (e: Exception) {
                listener.onLog("fabriclink: tun interface not created: ${e.message}")
                -1
            } finally {
                builder = null
            }
        }

        override fun tun_builder_teardown(disconnect: Boolean) { builder = null }

        override fun socket_protect(socket: Int, remote: String, ipv6: Boolean) = service.protect(socket)

        override fun pause_on_connection_timeout() = false

        override fun event(ev: ClientAPI_Event) = listener.onEvent(ev.name, ev.error, ev.fatal, ev.info)

        override fun log(li: ClientAPI_LogInfo) = listener.onLog(li.text)
    }

    private fun network(address: String, prefix: Int): InetAddress =
        InetAddress.getByAddress(networkAddress(InetAddress.getByName(address).address, prefix))
}
