package com.fancywan.fabriclink.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.graphics.drawable.Icon
import com.fancywan.fabriclink.MainActivity
import com.fancywan.fabriclink.R
import com.fancywan.fabriclink.tunnel.TunnelState
import com.fancywan.fabriclink.tunnel.TunnelStatus

/** The foreground-service notification: node name, state and a Disconnect action. */
class TunnelNotification(private val service: Service) {
    companion object {
        const val ID = 1
        private const val CHANNEL = "tunnel"
    }

    private val nm = service.getSystemService(NotificationManager::class.java)
    private var shown: Pair<TunnelState, String?>? = null

    fun build(st: TunnelStatus): Notification {
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, service.getString(R.string.channel_tunnel), NotificationManager.IMPORTANCE_LOW),
            )
        }
        val open = PendingIntent.getActivity(service, 0, Intent(service, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val disconnect = PendingIntent.getService(
            service, 1,
            Intent(service, FabricVpnService::class.java).setAction(FabricVpnService.ACTION_DISCONNECT),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val icon = Icon.createWithResource(service, R.drawable.ic_notification)
        return Notification.Builder(service, CHANNEL)
            .setSmallIcon(icon)
            .setContentTitle(st.node?.name ?: service.getString(R.string.app_name))
            .setContentText(service.getString(label(st.state)))
            .setContentIntent(open)
            .setOngoing(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE)
            .addAction(Notification.Action.Builder(icon, service.getString(R.string.action_disconnect), disconnect).build())
            .build()
    }

    /** Re-posts the notification when the state or node changed. */
    fun update(st: TunnelStatus) {
        val key = st.state to st.node?.name
        if (key == shown) return
        shown = key
        nm.notify(ID, build(st))
    }

    private fun label(s: TunnelState) = when (s) {
        TunnelState.IDLE -> R.string.state_idle
        TunnelState.CONNECTING -> R.string.state_connecting
        TunnelState.CONNECTED -> R.string.state_connected
        TunnelState.RECONNECTING -> R.string.state_reconnecting
        TunnelState.DISCONNECTING -> R.string.state_disconnecting
        TunnelState.FAILED -> R.string.state_failed
    }
}
