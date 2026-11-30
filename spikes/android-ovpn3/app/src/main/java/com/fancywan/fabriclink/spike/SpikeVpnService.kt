package com.fancywan.fabriclink.spike

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.util.Log
import net.openvpn.ovpn3.ClientAPI_Config
import net.openvpn.ovpn3.ClientAPI_Event
import net.openvpn.ovpn3.ClientAPI_LogInfo
import net.openvpn.ovpn3.ClientAPI_OpenVPNClient
import net.openvpn.ovpn3.ClientAPI_ProvideCreds
import net.openvpn.ovpn3.DnsOptions
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket

private const val TAG = "FLSPIKE"

/** Minimal VpnService driving OpenVPN3 Core through its TunBuilder callbacks. */
class SpikeVpnService : VpnService() {
    companion object { init { System.loadLibrary("ovpn3") } }

    private var client: Client? = null
    private var worker: Thread? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED)
        when (intent?.action) {
            "disconnect" -> { Log.i(TAG, "stop requested"); client?.stop() }
            else -> if (worker == null) connect()
        }
        return START_NOT_STICKY
    }

    private fun connect() {
        val dir = getExternalFilesDir(null) ?: error("no external files dir")
        val profile = File(dir, "profile.ovpn").readText()
        val (user, pass) = File(dir, "creds.txt").readLines()
        val c = Client()
        client = c
        worker = Thread {
            val cfg = ClientAPI_Config().apply {
                content = profile
                disableClientCert = true   // FancyWAN profiles authenticate with username/password only
                compressionMode = "asym"   // server pushes `comp-lzo no`, rejected in the default mode
                guiVersion = "fabriclink-spike 0.0.1"
            }
            val eval = c.eval_config(cfg)
            Log.i(TAG, "eval error=${eval.error} msg=${eval.message}")
            if (eval.error) return@Thread
            c.provide_creds(ClientAPI_ProvideCreds().apply { username = user; password = pass })
            val st = c.connect()
            Log.i(TAG, "connect() returned error=${st.error} status=${st.status} msg=${st.message}")
            c.tun?.close()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            Log.i(TAG, "SERVICE STOPPED")
        }.apply { start() }
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("vpn", "VPN", NotificationManager.IMPORTANCE_LOW))
        return Notification.Builder(this, "vpn").setContentTitle("FabricLink spike")
            .setSmallIcon(android.R.drawable.ic_lock_lock).build()
    }

    /** Verifies that ordinary (unprotected) sockets egress through the tunnel. */
    private fun probe() = Thread {
        Thread.sleep(3000)
        val cm = getSystemService(android.net.ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        Log.i(TAG, "PROBE default network is VPN=${caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)}")
        for (target in listOf("1.1.1.1" to 443, "8.8.8.8" to 53)) {
            try {
                Socket().use { s -> s.connect(InetSocketAddress(target.first, target.second), 5000)
                    Log.i(TAG, "PROBE tcp ${target.first}:${target.second} OK local=${s.localAddress.hostAddress}") }
            } catch (e: Exception) {
                Log.i(TAG, "PROBE tcp ${target.first}:${target.second} FAILED ${e.message}")
            }
        }
    }.start()

    inner class Client : ClientAPI_OpenVPNClient() {
        private var builder: Builder? = null
        var tun: ParcelFileDescriptor? = null

        override fun tun_builder_new(): Boolean { builder = Builder().setSession("FabricLink spike"); return true }
        override fun tun_builder_set_layer(layer: Int) = layer == 3
        override fun tun_builder_set_remote_address(address: String, ipv6: Boolean) = true
        override fun tun_builder_add_address(address: String, prefix_length: Int, gateway: String, ipv6: Boolean, net30: Boolean): Boolean {
            builder!!.addAddress(address, prefix_length); return true
        }
        override fun tun_builder_reroute_gw(ipv4: Boolean, ipv6: Boolean, flags: Long): Boolean {
            if (ipv4) builder!!.addRoute("0.0.0.0", 0)
            if (ipv6) builder!!.addRoute("::", 0)
            return true
        }
        override fun tun_builder_add_route(address: String, prefix_length: Int, metric: Int, ipv6: Boolean): Boolean {
            builder!!.addRoute(address, prefix_length); return true
        }
        override fun tun_builder_exclude_route(address: String, prefix_length: Int, metric: Int, ipv6: Boolean): Boolean {
            builder!!.excludeRoute(android.net.IpPrefix(java.net.InetAddress.getByName(address), prefix_length)); return true
        }
        override fun tun_builder_set_dns_options(dns: DnsOptions): Boolean {
            for (server in dns.servers.values) for (i in 0 until server.addresses.size)
                builder!!.addDnsServer(server.addresses[i].address)
            return true
        }
        override fun tun_builder_set_mtu(mtu: Int): Boolean { builder!!.setMtu(mtu); return true }
        override fun tun_builder_set_session_name(name: String) = true
        override fun tun_builder_set_allow_family(af: Int, allow: Boolean) = true
        override fun tun_builder_set_allow_local_dns(allow: Boolean) = true
        override fun tun_builder_establish(): Int {
            tun = builder!!.establish() ?: return -1
            Log.i(TAG, "tun established fd=${tun!!.fd}")
            return tun!!.fd
        }
        override fun tun_builder_teardown(disconnect: Boolean) { tun?.close(); tun = null }
        override fun socket_protect(socket: Int, remote: String, ipv6: Boolean) = protect(socket)
        override fun pause_on_connection_timeout() = false
        override fun event(ev: ClientAPI_Event) {
            Log.i(TAG, "EVENT ${ev.name} error=${ev.error} fatal=${ev.fatal} ${ev.info.replace(Regex("\\d+\\.\\d+\\.\\d+\\.\\d+"), "A.B.C.D")}")
            if (ev.name == "CONNECTED") probe()
        }
        override fun log(li: ClientAPI_LogInfo) { Log.d(TAG, "core: " + li.text.trimEnd()) }
    }
}
