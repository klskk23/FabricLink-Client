package com.fancywan.fabriclink

import android.Manifest
import android.content.pm.PackageManager
import android.net.VpnService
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
import com.fancywan.fabriclink.vpn.VpnController
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

class MainActivity : ComponentActivity(), VpnPreparer {
    private var vpnResult: CancellableContinuation<Boolean>? = null
    private var notificationResult: CancellableContinuation<Unit>? = null

    private val vpnConsent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        vpnResult?.resume(r.resultCode == RESULT_OK)
        vpnResult = null
    }

    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        notificationResult?.resume(Unit)
        notificationResult = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val repository = (application as FabricApp).repository
        val diagnostics = DiagnosticsEngine(AndroidPlatform(applicationContext))
        setContent { FabricLinkApp(repository, this, diagnostics, VpnController.logs) }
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
