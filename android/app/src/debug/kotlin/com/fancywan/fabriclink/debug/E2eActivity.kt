package com.fancywan.fabriclink.debug

import android.app.Activity
import android.os.Bundle
import android.util.Log
import com.fancywan.fabriclink.tunnel.ConnectRequest
import com.fancywan.fabriclink.tunnel.Node
import com.fancywan.fabriclink.tunnel.TunnelStatus
import com.fancywan.fabriclink.vpn.VpnController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.launch
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.concurrent.thread

private const val TAG = "FLE2E"

/**
 * Debug-only driver for the emulator e2e test:
 * `am start -n <pkg>/.debug.E2eActivity --es cmd connect|disconnect|status|probe [--es creds <file>]`.
 * The profile and credentials are read from files/e2e/ in the app's private storage.
 * Results are logged under the FLE2E tag.
 */
class E2eActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Monitor.start()
        when (val cmd = intent.getStringExtra("cmd")) {
            "connect" -> connect()
            "disconnect" -> Log.i(TAG, "DISCONNECT err=${VpnController.disconnect()?.code ?: "none"}")
            "status" -> Log.i(TAG, "STATUS ${line(VpnController.status.value)}")
            "probe" -> probe(intent.getStringExtra("host") ?: "1.1.1.1", intent.getIntExtra("port", 443))
            else -> Log.i(TAG, "unknown cmd $cmd")
        }
        finish()
    }

    private fun connect() {
        val dir = File(filesDir, "e2e")
        val creds = File(dir, intent.getStringExtra("creds") ?: "creds.txt").readLines()
        val req = ConnectRequest(
            profile = File(dir, "profile.ovpn").readText(),
            username = creds.getOrElse(0) { "" }.trim(),
            password = creds.getOrElse(1) { "" }.trim(),
            node = Node("e2e", "E2E node"),
        )
        Log.i(TAG, "CONNECT err=${VpnController.connect(this, req)?.code ?: "none"}")
    }

    private fun probe(host: String, port: Int) = thread {
        try {
            Socket().use { s ->
                s.connect(InetSocketAddress(host, port), 5000)
                Log.i(TAG, "PROBE tcp $host:$port OK local=${s.localAddress.hostAddress}")
            }
        } catch (e: Exception) {
            Log.i(TAG, "PROBE tcp $host:$port FAILED ${e.javaClass.simpleName}")
        }
    }

    private object Monitor {
        private var started = false

        @Synchronized fun start() {
            if (started) return
            started = true
            VpnController.logs.sink = { Log.d("FLE2E-log", it.line) }
            CoroutineScope(Dispatchers.Default).launch {
                VpnController.status.distinctUntilChangedBy { Triple(it.state, it.error, it.attempt) }
                    .collect { Log.i(TAG, "STATE ${line(it)}") }
            }
        }
    }
}

private fun line(st: TunnelStatus) =
    "state=${st.state.wire} error=${st.error?.code ?: "none"} attempt=${st.attempt} ip=${st.tunnelIp ?: "none"} " +
        "connected_at=${st.connectedAt ?: 0} rx=${st.rxBytes} tx=${st.txBytes} rx_rate=${st.rxRate} tx_rate=${st.txRate}"
