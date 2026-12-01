package com.fancywan.fabriclink.vpn

import android.content.Context
import android.content.Intent
import android.net.VpnService
import com.fancywan.fabriclink.tunnel.ConnectRequest
import com.fancywan.fabriclink.tunnel.LogBuffer
import com.fancywan.fabriclink.tunnel.MemorySavedConnection
import com.fancywan.fabriclink.tunnel.SavedConnection
import com.fancywan.fabriclink.tunnel.TunnelError
import com.fancywan.fabriclink.tunnel.TunnelManager
import com.fancywan.fabriclink.tunnel.TunnelStatus
import com.fancywan.fabriclink.tunnel.validate
import kotlinx.coroutines.flow.StateFlow

/** The app's entry point to the tunnel: state, log, connect and disconnect. */
object VpnController {
    val logs = LogBuffer(2000)
    internal val manager = TunnelManager(logs)
    val status: StateFlow<TunnelStatus> get() = manager.status

    /** Where the last request is kept for always-on starts; S2 replaces it with Keystore-backed storage. */
    @Volatile var saved: SavedConnection = MemorySavedConnection()

    @Volatile private var pending: ConnectRequest? = null

    /**
     * Validates [req] and starts the VPN service with it. The caller must have obtained the
     * VPN consent first ([VpnService.prepare] returned null). Returns an error instead of connecting.
     */
    fun connect(context: Context, req: ConnectRequest): TunnelError? {
        validate(req)?.let { return it }
        if (VpnService.prepare(context) != null) return TunnelError("vpn_permission", "the VPN permission has not been granted")
        saved.save(req)
        pending = req
        context.startForegroundService(Intent(context, FabricVpnService::class.java).setAction(FabricVpnService.ACTION_CONNECT))
        return null
    }

    fun disconnect(): TunnelError? = manager.disconnect()

    /** The request handed over by [connect] (taken once by the service). */
    internal fun takePending(): ConnectRequest? = pending.also { pending = null }
}
