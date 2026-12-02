package com.fancywan.fabriclink

import android.app.Application
import android.content.Context
import android.os.Build
import android.util.Log
import com.fancywan.fabriclink.api.ClientApi
import com.fancywan.fabriclink.state.AppRepository
import com.fancywan.fabriclink.state.TunnelControl
import com.fancywan.fabriclink.store.AesGcmCredentialStore
import com.fancywan.fabriclink.store.SettingsStore
import com.fancywan.fabriclink.tunnel.ConnectRequest
import com.fancywan.fabriclink.tunnel.SavedConnection
import com.fancywan.fabriclink.tunnel.TunnelError
import com.fancywan.fabriclink.update.AndroidInstaller
import com.fancywan.fabriclink.update.UpdateManifest
import com.fancywan.fabriclink.update.Updater
import com.fancywan.fabriclink.usage.UrlUsageHttp
import com.fancywan.fabriclink.usage.UsageReporter
import com.fancywan.fabriclink.vpn.VpnController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Creates the app state once per process and starts the node refresh. Also runs
 * when the system starts the VPN service by itself (always-on), which then
 * connects the selected node with the saved account.
 */
class FabricApp : Application() {
    lateinit var repository: AppRepository
        private set
    lateinit var updater: Updater
        private set

    override fun onCreate() {
        super.onCreate()
        repository = createRepository(this)
        VpnController.saved = SavedConnection { repository.savedRequest() }
        repository.startAutoRefresh()
        startUsageReporter(this)
        updater = createUpdater(this)
        if (updater.enabled) updater.cleanUp()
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
                otherDevice = ::otherDeviceOn,
                scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
                io = Dispatchers.IO,
            )
        }

        /**
         * Usage reports for enterprises that ask for them, sampled every second
         * on a background thread for as long as the process lives (it hosts the
         * VPN service, so reporting continues with the UI closed).
         */
        fun startUsageReporter(context: Context) {
            val app = context.applicationContext
            val settings = SettingsStore(File(app.filesDir, "settings.json"))
            val reporter = UsageReporter(
                status = { VpnController.status.value },
                target = {
                    val s = settings.load()
                    if (s.telemetry && s.enterprise != null && s.username != null) {
                        UsageReporter.Target(s.server ?: BuildConfig.DEFAULT_SERVER, s.enterprise, s.username)
                    } else null
                },
                http = UrlUsageHttp("FabricLink/${BuildConfig.VERSION_NAME} (android)"),
                device = UsageReporter.Device(deviceName(), "android", Build.VERSION.RELEASE ?: "", BuildConfig.VERSION_NAME, androidId(app)),
                credFile = File(app.filesDir, "usage-device.json"),
                log = { Log.i("FabricLink", it) },
                allowHttp = BuildConfig.DEBUG,
            )
            usage = reporter
            // Nodes allow one client per account: when another device of the
            // account took the node over, stop instead of kicking it back.
            VpnController.manager.takeOverCheck = { node, lostAt ->
                reporter.tookOver(node.id, lostAt)?.let {
                    TunnelError("in_use_elsewhere", "the account connected to this node from another device", it.name)
                }
            }
            Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "fabriclink-usage").apply { isDaemon = true } }
                .scheduleWithFixedDelay({
                    runCatching { if (reporter.step()) reporter.upload() }
                        .onFailure { Log.w("FabricLink", "usage: ${it.message}") }
                }, 1, 1, TimeUnit.SECONDS)
        }

        @Volatile private var usage: UsageReporter? = null
        private val conflictScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /** The name of another device of the account on [nodeId], asked for at most 3 s; null when none or unknown. */
        private suspend fun otherDeviceOn(nodeId: String): String? {
            val r = usage ?: return null
            val q = conflictScope.async { runCatching { r.currentTarget()?.let { r.conflicts(it, nodeId).firstOrNull()?.name } }.getOrNull() }
            return withTimeoutOrNull(3_000) { q.await() }
        }

        @Suppress("HardwareIds") // the fingerprint keeps a reinstall as the same device
        private fun androidId(context: Context): String =
            android.provider.Settings.Secure.getString(context.contentResolver, android.provider.Settings.Secure.ANDROID_ID).orEmpty()

        /** "Google Pixel 8" style name; the model alone when it already names the maker. */
        private fun deviceName(): String {
            val maker = Build.MANUFACTURER.orEmpty().replaceFirstChar { it.uppercase() }
            val model = Build.MODEL.orEmpty()
            return if (model.startsWith(maker, ignoreCase = true)) model else "$maker $model".trim()
        }

        /** Self-update with the address and key built in (off when either is missing). */
        fun createUpdater(context: Context): Updater {
            val app = context.applicationContext
            return Updater(
                url = BuildConfig.UPDATE_URL,
                publicKey = BuildConfig.UPDATE_PUBLIC_KEY,
                currentVersion = BuildConfig.VERSION_NAME,
                platform = UpdateManifest.platformKey(Build.SUPPORTED_ABIS.firstOrNull()),
                dir = File(app.cacheDir, "updates"),
                storeFile = File(app.filesDir, "update.json"),
                installer = AndroidInstaller(app),
                scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
                io = Dispatchers.IO,
                log = { Log.i("FabricLink", it) },
            )
        }
    }
}
