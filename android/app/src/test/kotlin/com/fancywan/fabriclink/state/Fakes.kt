package com.fancywan.fabriclink.state

import com.fancywan.fabriclink.api.AppError
import com.fancywan.fabriclink.api.Node
import com.fancywan.fabriclink.api.Profiles
import com.fancywan.fabriclink.api.ProfilesApi
import com.fancywan.fabriclink.diag.Diagnostics
import com.fancywan.fabriclink.diag.DnsRequest
import com.fancywan.fabriclink.diag.DnsResponse
import com.fancywan.fabriclink.diag.PingRequest
import com.fancywan.fabriclink.diag.RunEvent
import com.fancywan.fabriclink.diag.TraceRequest
import com.fancywan.fabriclink.store.CredentialStore
import com.fancywan.fabriclink.tunnel.ConnectRequest
import com.fancywan.fabriclink.tunnel.TunnelError
import com.fancywan.fabriclink.tunnel.TunnelState
import com.fancywan.fabriclink.tunnel.TunnelStatus
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import java.util.concurrent.CopyOnWriteArrayList

fun apiNode(id: String, name: String = id.uppercase()) = Node(id, name, "openvpn", "client\nremote $id.example.invalid 1194\n", "t")

/** Answers from [profiles] per enterprise, or throws [error]; records every call. */
class FakeApi : ProfilesApi {
    val profiles = mutableMapOf<String, Profiles>()
    @Volatile var error: AppError? = null
    val calls = CopyOnWriteArrayList<String>()

    private fun answer(enterprise: String): Profiles {
        error?.let { throw it }
        return profiles[enterprise] ?: throw AppError("enterprise_not_found", "enterprise $enterprise not found")
    }

    override fun fetchProfiles(base: String, enterprise: String): Profiles {
        calls += "fetch $base $enterprise"
        return answer(enterprise)
    }

    override fun fetchWithFallback(base: String, previous: String?, enterprise: String): Profiles {
        calls += "fallback $base $previous $enterprise"
        return answer(enterprise)
    }
}

class MemoryCredentials : CredentialStore {
    val map = mutableMapOf<Pair<String, String>, String>()
    override fun save(enterprise: String, username: String, password: String) { map[enterprise to username] = password }
    override fun load(enterprise: String, username: String) =
        map[enterprise to username] ?: throw AppError("no_credentials", "no saved password")
    override fun delete(enterprise: String, username: String) { map.remove(enterprise to username) }
}

/** A tunnel whose state the test drives; connect goes to CONNECTING, disconnect to IDLE at once. */
class FakeTunnel : TunnelControl {
    override val status = MutableStateFlow(TunnelStatus())
    val requests = CopyOnWriteArrayList<ConnectRequest>()
    @Volatile var disconnects = 0
    @Volatile var connectError: TunnelError? = null

    override fun connect(req: ConnectRequest): TunnelError? {
        connectError?.let { return it }
        requests += req
        status.value = TunnelStatus(state = TunnelState.CONNECTING, node = req.node)
        return null
    }

    override fun disconnect(): TunnelError? {
        disconnects++
        if (status.value.state == TunnelState.IDLE) return TunnelError("not_connected", "no tunnel is running")
        status.value = TunnelStatus()
        return null
    }

    fun set(state: TunnelState, error: TunnelError? = null) {
        status.value = status.value.copy(state = state, error = error, connectedAt = if (state == TunnelState.CONNECTED) 1L else null,
            tunnelIp = if (state == TunnelState.CONNECTED) "10.8.0.6" else null)
    }
}

/** Diagnostics answering with what the test sets; records the requests. */
class FakeDiagnostics : Diagnostics {
    val dnsRequests = CopyOnWriteArrayList<DnsRequest>()
    val pingRequests = CopyOnWriteArrayList<PingRequest>()
    val traceRequests = CopyOnWriteArrayList<TraceRequest>()
    @Volatile var dns: (DnsRequest) -> DnsResponse = { throw AppError("dns_error", "no answer set") }
    @Volatile var ping: (PingRequest) -> Flow<RunEvent> = { emptyFlow() }
    @Volatile var trace: (TraceRequest) -> Flow<RunEvent> = { emptyFlow() }

    override suspend fun dns(req: DnsRequest): DnsResponse {
        dnsRequests += req
        return dns.invoke(req)
    }

    override fun ping(req: PingRequest): Flow<RunEvent> {
        pingRequests += req
        return ping.invoke(req)
    }

    override fun trace(req: TraceRequest): Flow<RunEvent> {
        traceRequests += req
        return trace.invoke(req)
    }
}
