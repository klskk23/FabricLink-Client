package com.fancywan.fabriclink.vpn

import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.fancywan.fabriclink.MainActivity
import com.fancywan.fabriclink.tunnel.ConnectRequest
import com.fancywan.fabriclink.tunnel.Engine
import com.fancywan.fabriclink.tunnel.EngineListener
import com.fancywan.fabriclink.tunnel.NetworkChangeTracker
import com.fancywan.fabriclink.tunnel.TunnelHost
import com.fancywan.fabriclink.tunnel.TunnelState
import com.fancywan.fabriclink.tunnel.TunnelStatus
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Hosts the OpenVPN3 session: builds the tun interface, protects the transport
 * socket, runs in the foreground while a tunnel is up and follows the system's
 * networks. Started by [VpnController.connect] or by the system (always-on).
 */
class FabricVpnService : VpnService(), TunnelHost {
    companion object {
        const val ACTION_CONNECT = "com.fancywan.fabriclink.action.CONNECT"
        const val ACTION_DISCONNECT = "com.fancywan.fabriclink.action.DISCONNECT"
    }

    private val manager get() = VpnController.manager
    private lateinit var cm: ConnectivityManager
    private lateinit var notification: TunnelNotification
    private val scope = MainScope()
    private val mainHandler = Handler(Looper.getMainLooper())
    /** A session was started by this service instance and has not ended yet (main thread). */
    private var running = false
    private val underlying = NetworkChangeTracker()
    private var underlyingNetwork: Network? = null

    /** Follows the app's default network to report "connected" only once it is the VPN. */
    private val defaultNetwork = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = manager.vpnNetworkChanged()
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = manager.vpnNetworkChanged()
        override fun onLost(network: Network) = manager.vpnNetworkChanged()
    }

    /** Follows the best non-VPN network to reconnect at once when it changes (called on the main thread). */
    private val underlyingNetworks = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = underlyingChanged(network)
        override fun onLost(network: Network) { if (network == underlyingNetwork) underlyingChanged(null) }
    }

    override fun onCreate() {
        super.onCreate()
        cm = getSystemService(ConnectivityManager::class.java)
        notification = TunnelNotification(this)
        cm.registerDefaultNetworkCallback(defaultNetwork)
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        if (Build.VERSION.SDK_INT >= 31) cm.registerBestMatchingNetworkCallback(req, underlyingNetworks, mainHandler)
        else cm.registerNetworkCallback(req, underlyingNetworks, mainHandler)
        scope.launch { manager.status.collect(::onStatus) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Always enter the foreground first: the system may have used startForegroundService.
        val n = notification.build(manager.status.value)
        if (Build.VERSION.SDK_INT >= 34) startForeground(TunnelNotification.ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED)
        else startForeground(TunnelNotification.ID, n)
        when (intent?.action) {
            ACTION_CONNECT -> start(VpnController.takePending())
            ACTION_DISCONNECT -> if (manager.disconnect() != null) stop()
            else -> start(VpnController.saved.load()) // started by the system: always-on VPN
        }
        return START_NOT_STICKY
    }

    private fun start(req: ConnectRequest?) {
        if (req == null) {
            VpnController.logs.add("fabriclink: no saved connection to start")
            if (!running) stop()
            return
        }
        val err = manager.connect(req, this)
        if (err != null) {
            VpnController.logs.add("fabriclink: ${err.message}")
            if (!running) stop()
            return
        }
        running = true
    }

    private fun onStatus(st: TunnelStatus) {
        if (!running) return
        if (st.state == TunnelState.IDLE || st.state == TunnelState.FAILED) {
            running = false
            stop()
        } else {
            notification.update(st)
        }
    }

    private fun stop() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun underlyingChanged(network: Network?) {
        underlyingNetwork = network
        if (underlying.update(network?.toString())) manager.underlyingNetworkChanged()
    }

    override fun onRevoke() {
        // Another VPN took over or the user revoked it in Settings; stop() follows once idle.
        VpnController.logs.add("fabriclink: VPN permission revoked")
        manager.disconnect()
    }

    override fun onDestroy() {
        scope.cancel()
        cm.unregisterNetworkCallback(defaultNetwork)
        cm.unregisterNetworkCallback(underlyingNetworks)
        if (running) manager.disconnect()
        super.onDestroy()
    }

    override fun createEngine(req: ConnectRequest, listener: EngineListener): Engine {
        val version = packageManager.getPackageInfo(packageName, 0).versionName
        val configure = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return OpenVpnEngine(this, req, listener, "FabricLink Android $version", configure)
    }

    override fun vpnIsDefaultNetwork(): Boolean {
        val n = cm.activeNetwork ?: return false
        return cm.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
    }
}
