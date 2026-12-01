package com.fancywan.fabriclink.debug

import android.app.Activity
import android.os.Bundle
import android.util.Log
import com.fancywan.fabriclink.api.AppError
import com.fancywan.fabriclink.diag.AndroidPlatform
import com.fancywan.fabriclink.diag.DiagPath
import com.fancywan.fabriclink.diag.DiagnosticsEngine
import com.fancywan.fabriclink.diag.DnsRequest
import com.fancywan.fabriclink.diag.DnsType
import com.fancywan.fabriclink.diag.PingRequest
import com.fancywan.fabriclink.diag.ResolverChoice
import com.fancywan.fabriclink.diag.Route
import com.fancywan.fabriclink.diag.RunEvent
import com.fancywan.fabriclink.diag.TraceRequest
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
 * `am start -n <pkg>/.debug.E2eActivity --es cmd connect|disconnect|status|probe [--es creds <file>]`,
 * and the diagnostics: `--es cmd dns|ping|trace --es target <host> [--es route auto|tunnel|local]
 * [--es resolver system|tunnel|custom|compare --es server <ip> --es type A] [--ei count n] [--ei hops n]
 * [--es recvmsg off]` (results under FLDIAG).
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
            "dns", "ping", "trace" -> diag(cmd)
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

    private fun diag(cmd: String) {
        val engine = DiagnosticsEngine(AndroidPlatform(this, useRecvmsg = intent.getStringExtra("recvmsg") != "off"))
        val target = intent.getStringExtra("target") ?: "1.1.1.1"
        val route = Route.valueOf((intent.getStringExtra("route") ?: "auto").uppercase())
        fun path(p: DiagPath) = "${p.kind.name.lowercase()}/${p.iface ?: "-"}${if (p.forced) "/forced" else ""}"
        fun log(msg: String) = Log.i("FLDIAG", msg)
        CoroutineScope(Dispatchers.Default).launch {
            try {
                when (cmd) {
                    "dns" -> {
                        val r = engine.dns(
                            DnsRequest(
                                target,
                                intent.getStringExtra("type")?.let { DnsType.valueOf(it.uppercase()) },
                                ResolverChoice.valueOf((intent.getStringExtra("resolver") ?: "system").uppercase()),
                                intent.getStringExtra("server") ?: "",
                                route,
                            ),
                        )
                        log("DNS name=${r.name} type=${r.type}")
                        for (x in r.results) {
                            log("DNS_RESULT resolver=${x.resolver} server=${x.server} rcode=${x.rcode} answers=${x.answers.size} ms=${x.durationMs} path=${path(x.path)} error=${x.error?.code}:${x.error?.message}")
                            for (a in x.answers) log("DNS_ANSWER ${a.name} ${a.type} ${a.ttl} ${a.value}")
                        }
                    }
                    "ping" -> engine.ping(PingRequest(target, count = intent.getIntExtra("count", 4), route = route)).collect { e ->
                        when (e) {
                            is RunEvent.Started -> log("PING_START address=${e.info.address} path=${path(e.info.path)}")
                            is RunEvent.Reply -> log("PING_REPLY seq=${e.reply.seq} status=${e.reply.status} rtt=${e.reply.rttMs} ttl=${e.reply.ttl} from=${e.reply.from}")
                            is RunEvent.Hop -> {}
                        }
                    }
                    "trace" -> engine.trace(TraceRequest(target, maxHops = intent.getIntExtra("hops", 30), route = route)).collect { e ->
                        when (e) {
                            is RunEvent.Started -> log("TRACE_START address=${e.info.address} path=${path(e.info.path)}")
                            is RunEvent.Hop -> log("TRACE_HOP ${e.hop.hop} address=${e.hop.address} reached=${e.hop.reached} probes=${e.hop.probes.joinToString(",") { "${it.status}:${it.rttMs}:${it.from}" }}")
                            is RunEvent.Reply -> {}
                        }
                    }
                }
                log("DIAG_DONE")
            } catch (e: AppError) {
                log("DIAG_ERROR code=${e.code} ${e.message}")
            } catch (e: Exception) {
                log("DIAG_ERROR exception=$e")
            }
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
