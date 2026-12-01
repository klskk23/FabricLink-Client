package com.fancywan.fabriclink

import android.app.Application
import android.content.Context
import com.fancywan.fabriclink.api.ClientApi
import com.fancywan.fabriclink.state.AppRepository
import com.fancywan.fabriclink.state.TunnelControl
import com.fancywan.fabriclink.store.AesGcmCredentialStore
import com.fancywan.fabriclink.store.SettingsStore
import com.fancywan.fabriclink.tunnel.ConnectRequest
import com.fancywan.fabriclink.tunnel.SavedConnection
import com.fancywan.fabriclink.vpn.VpnController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File

/**
 * Creates the app state once per process and starts the node refresh. Also runs
 * when the system starts the VPN service by itself (always-on), which then
 * connects the selected node with the saved account.
 */
class FabricApp : Application() {
    lateinit var repository: AppRepository
        private set

    override fun onCreate() {
        super.onCreate()
        repository = createRepository(this)
        VpnController.saved = SavedConnection { repository.savedRequest() }
        repository.startAutoRefresh()
    }

    companion object {
        fun createRepository(context: Context): AppRepository {
            val app = context.applicationContext
            val tunnel = object : TunnelControl {
                override val status get() = VpnController.status
                override fun connect(req: ConnectRequest) = VpnController.connect(app, req)
                override fun disconnect() = VpnController.disconnect()
            }
            return AppRepository(
                api = ClientApi(),
                settingsStore = SettingsStore(File(app.filesDir, "settings.json")),
                credentials = AesGcmCredentialStore.android(app),
                tunnel = tunnel,
                defaultServer = BuildConfig.DEFAULT_SERVER,
                scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
                io = Dispatchers.IO,
            )
        }
    }
}
