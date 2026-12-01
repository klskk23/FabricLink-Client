package com.fancywan.fabriclink

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.net.VpnService
import android.provider.Settings
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import com.fancywan.fabriclink.diag.AndroidPlatform
import com.fancywan.fabriclink.diag.DiagnosticsEngine
import com.fancywan.fabriclink.ui.FabricLinkApp
import com.fancywan.fabriclink.ui.VpnPreparer
import com.fancywan.fabriclink.update.InstallPreparer
import com.fancywan.fabriclink.vpn.VpnController
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

class MainActivity : ComponentActivity(), VpnPreparer, InstallPreparer {
    private var vpnResult: CancellableContinuation<Boolean>? = null
    private var notificationResult: CancellableContinuation<Unit>? = null
    private var installResult: CancellableContinuation<Unit>? = null

    private val vpnConsent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        vpnResult?.resume(r.resultCode == RESULT_OK)
        vpnResult = null
    }

    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        notificationResult?.resume(Unit)
        notificationResult = null
    }

    private val unknownSources = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        installResult?.resume(Unit)
        installResult = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val app = application as FabricApp
        val diagnostics = DiagnosticsEngine(AndroidPlatform(applicationContext))
        setContent { FabricLinkApp(app.repository, this, diagnostics, VpnController.logs, app.updater, this) }
        if (savedInstanceState == null) app.updater.checkIfDue()
    }

    /** The "install unknown apps" permission for this app, asked for in the system settings when missing. */
    override suspend fun allowInstalls(): Boolean {
        if (packageManager.canRequestPackageInstalls()) return true
        suspendCancellableCoroutine { c ->
            installResult = c
            unknownSources.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
        }
        return packageManager.canRequestPackageInstalls()
    }

    /** Asks for the notification permission once (Android 13+), then for the VPN consent when needed. */
    override suspend fun prepare(): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            val prefs = getSharedPreferences("ui", MODE_PRIVATE)
            if (!prefs.getBoolean(NOTIFICATIONS_ASKED, false)) {
                prefs.edit().putBoolean(NOTIFICATIONS_ASKED, true).apply()
                suspendCancellableCoroutine { c ->
                    notificationResult = c
                    notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
        }
        val consent = VpnService.prepare(this) ?: return true
        return suspendCancellableCoroutine { c ->
            vpnResult = c
            vpnConsent.launch(consent)
        }
    }

    private companion object {
        const val NOTIFICATIONS_ASKED = "notifications_asked"
    }
}
