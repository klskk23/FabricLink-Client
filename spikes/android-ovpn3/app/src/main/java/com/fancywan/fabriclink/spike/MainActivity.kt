package com.fancywan.fabriclink.spike

import android.app.Activity
import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import android.util.Log

/**
 * Headless driver for the spike. `am start -n .../.MainActivity --es cmd connect|disconnect`.
 * The profile and credentials are read from the app's external files dir (pushed by adb).
 */
class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val cmd = intent.getStringExtra("cmd") ?: "connect"
        if (cmd == "connect") {
            val consent = VpnService.prepare(this)
            if (consent != null) {
                Log.i(TAG, "VPN consent required")
                startActivityForResult(consent, 1)
                return
            }
        }
        dispatch(cmd)
    }

    @Deprecated("Activity result API is unnecessary for the spike")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        Log.i(TAG, "VPN consent result=$resultCode")
        if (resultCode == RESULT_OK) dispatch("connect") else finish()
    }

    private fun dispatch(cmd: String) {
        startForegroundService(Intent(this, SpikeVpnService::class.java).setAction(cmd))
        finish()
    }

    companion object { const val TAG = "FLSPIKE" }
}
