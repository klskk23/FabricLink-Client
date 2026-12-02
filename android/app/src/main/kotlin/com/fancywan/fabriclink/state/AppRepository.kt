package com.fancywan.fabriclink.state

import com.fancywan.fabriclink.api.AppError
import com.fancywan.fabriclink.api.Profiles
import com.fancywan.fabriclink.api.ProfilesApi
import com.fancywan.fabriclink.store.CredentialStore
import com.fancywan.fabriclink.store.Settings
import com.fancywan.fabriclink.store.SettingsStore
import com.fancywan.fabriclink.tunnel.ConnectRequest
import com.fancywan.fabriclink.tunnel.Node
import com.fancywan.fabriclink.tunnel.TunnelError
import com.fancywan.fabriclink.tunnel.TunnelState
import com.fancywan.fabriclink.tunnel.TunnelStatus
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** The tunnel as the app sees it (VpnController in the app, a fake in tests). */
interface TunnelControl {
    val status: StateFlow<TunnelStatus>

    /** Starts the tunnel; the VPN consent must have been given. */
    fun connect(req: ConnectRequest): TunnelError?
    fun disconnect(): TunnelError?
}

/** A node as shown in the list (no config). */
data class NodeItem(val id: String, val name: String, val offline: Boolean)

/** One point of the rate chart (bytes per second). */
data class RateSample(val rx: Long, val tx: Long)

/** Everything the UI shows. */
data class AppState(
    val onboarded: Boolean = false,
    val enterprise: String? = null,
    val username: String? = null,
    val nodes: List<NodeItem> = emptyList(),
    val selectedNode: String? = null,
    /** Unix seconds of the last successful refresh. */
    val lastRefresh: Long? = null,
    val refreshing: Boolean = false,
    val refreshError: AppError? = null,
    val status: TunnelStatus = TunnelStatus(),
) {
    val selected: NodeItem? get() = nodes.firstOrNull { it.id == selectedNode }
}

/** What the screens call; [AppRepository] in the app. */
interface AppModel {
    val state: StateFlow<AppState>

    /** Rates of the last [CHART_SECONDS] seconds while the tunnel is up, oldest first. */
    val samples: StateFlow<List<RateSample>>

    /** Onboarding step 1: checks the enterprise code and keeps its nodes; returns the node count. */
    suspend fun onboardEnterprise(code: String): Int

    /** Onboarding step 2: saves the account and finishes. */
    suspend fun onboardCredentials(username: String, password: String)
    suspend fun refresh()
    suspend fun selectNode(id: String)

    /** Connects [nodeId] (default: the selected node). The VPN consent must have been given. */
    /** Unless [force], fails with in_use_elsewhere when another device of the account is on the node. */
    suspend fun connect(nodeId: String? = null, force: Boolean = false)
    suspend fun disconnect()
    suspend fun updatePassword(password: String)
    suspend fun switchAccount(username: String, password: String)
    suspend fun logout()
}

const val CHART_SECONDS = 60

/**
 * The app state and the operations of the desktop app's commands: onboarding,
 * node refresh (with server migration), selection, connect, account changes.
 * Settings live in [settingsStore], the password in [credentials]; network and
 * storage run on [io]. Operations throw [AppError].
 */
class AppRepository(
    private val api: ProfilesApi,
    private val settingsStore: SettingsStore,
    private val credentials: CredentialStore,
    private val tunnel: TunnelControl,
    private val defaultServer: String,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Another device of the account connected to a node (by id), or null. */
    private val otherDevice: suspend (nodeId: String) -> String? = { null },
) : AppModel {
    companion object {
        const val REFRESH_EVERY_MS = 30 * 60 * 1000L
        private const val STOP_WAIT_MS = 20_000L
    }

    private val lock = Mutex()
    @Volatile private var settings: Settings = settingsStore.load()
    private var pending: Triple<String, String, Profiles>? = null // guarded by lock
    @Volatile private var refreshing = false
    @Volatile private var refreshError: AppError? = null

    private val _state = MutableStateFlow(view())
    override val state: StateFlow<AppState> = _state.asStateFlow()
    private val _samples = MutableStateFlow<List<RateSample>>(emptyList())
    override val samples: StateFlow<List<RateSample>> = _samples.asStateFlow()

    init {
        scope.launch { tunnel.status.collect { publish() } }
        // Sample the rates once a second while the tunnel is up.
        scope.launch {
            tunnel.status.map { it.state == TunnelState.CONNECTED || it.state == TunnelState.RECONNECTING }
                .distinctUntilChanged()
                .collectLatest { up ->
                    _samples.value = emptyList()
                    while (up && isActive) {
                        delay(1000)
                        val st = tunnel.status.value
                        _samples.value = (_samples.value + RateSample(st.rxRate, st.txRate)).takeLast(CHART_SECONDS)
                    }
                }
        }
    }

    /** Refreshes the node list now and then every 30 minutes while the process lives. */
    fun startAutoRefresh() {
        scope.launch {
            while (isActive) {
                if (settings.onboarded) runCatching { refresh() }
                delay(REFRESH_EVERY_MS)
            }
        }
    }

    private fun view(): AppState {
        val s = settings
        return AppState(
            onboarded = s.onboarded,
            enterprise = s.enterprise,
            username = s.username,
            nodes = s.nodes.map { NodeItem(it.id, it.name, it.offline) },
            selectedNode = s.selectedNode,
            lastRefresh = s.lastRefresh,
            refreshing = refreshing,
            refreshError = refreshError,
            status = tunnel.status.value,
        )
    }

    private fun publish() { _state.value = view() }

    private fun serverOf(s: Settings) = s.server ?: defaultServer

    private suspend fun <T> onIo(fn: () -> T): T = withContext(io) {
        try {
            fn()
        } catch (e: AppError) {
            throw e
        } catch (e: Exception) {
            throw AppError("internal", e.toString())
        }
    }

    /** Saves [s] and makes it current (caller holds [lock]). */
    private suspend fun commit(s: Settings) {
        onIo {
            try {
                settingsStore.save(s)
            } catch (e: Exception) {
                throw AppError("storage", e.toString())
            }
        }
        settings = s
        publish()
    }

    private fun requireAccount(): Pair<String, String> {
        val s = settings
        val ent = s.enterprise
        val user = s.username
        if (ent == null || user == null) throw AppError("not_onboarded", "sign in first")
        return ent to user
    }

    override suspend fun onboardEnterprise(code: String): Int {
        val c = code.trim()
        if (c.isEmpty()) throw AppError("invalid_enterprise", "enter an enterprise code")
        val server = serverOf(settings)
        val p = onIo { api.fetchProfiles(server, c) }
        lock.withLock { pending = Triple(c, server, p) }
        return p.nodes.size
    }

    override suspend fun onboardCredentials(username: String, password: String): Unit = lock.withLock {
        val user = username.trim()
        if (user.isEmpty() || password.isEmpty()) throw AppError("invalid_credentials", "enter the username and password")
        val (code, server, profiles) = pending ?: throw AppError("not_onboarded", "enter the enterprise code first")
        onIo { credentials.save(code, user, password) }
        var s = Settings(server = server, enterprise = code, username = user).applyProfiles(profiles, clock() / 1000)
        profiles.migrationBaseUrl?.let { s = s.applyMigration(it) }
        commit(s)
        pending = null
        refreshError = null
        publish()
    }

    override suspend fun refresh() {
        val s0 = settings
        val ent = s0.enterprise ?: throw AppError("not_onboarded", "no enterprise")
        refreshing = true
        publish()
        try {
            val p = onIo { api.fetchWithFallback(serverOf(s0), s0.previousServer, ent) }
            lock.withLock {
                val cur = settings
                if (cur.enterprise != ent) return // signed out meanwhile
                var s = cur.applyProfiles(p, clock() / 1000)
                if (s.server == null) s = s.copy(server = serverOf(cur))
                p.migrationBaseUrl?.let { s = s.applyMigration(it) }
                commit(s)
                refreshError = null
            }
        } catch (e: AppError) {
            if (settings.enterprise == ent) refreshError = e
            throw e
        } finally {
            refreshing = false
            publish()
        }
    }

    override suspend fun selectNode(id: String): Unit = lock.withLock {
        val s = settings
        if (s.nodes.none { it.id == id }) throw AppError("no_node", "unknown node")
        if (s.selectedNode != id) commit(s.copy(selectedNode = id))
    }

    override suspend fun connect(nodeId: String?, force: Boolean) {
        val req = lock.withLock {
            val (ent, user) = requireAccount()
            val s = settings
            val id = nodeId ?: s.selectedNode ?: throw AppError("no_node", "no node selected")
            val node = s.nodes.firstOrNull { it.id == id } ?: throw AppError("no_node", "unknown node")
            if (node.offline) throw AppError("node_offline", "this node has been removed by the administrator")
            if (s.selectedNode != id) commit(s.copy(selectedNode = id))
            val password = onIo { credentials.load(ent, user) }
            ConnectRequest(node.config, user, password, Node(node.id, node.name))
        }
        if (!force) {
            otherDevice(req.node.id)?.let {
                throw AppError("in_use_elsewhere", "the account is connected to this node on another device", detail = it)
            }
        }
        tunnel.connect(req)?.let { throw AppError(it.code, it.message) }
    }

    override suspend fun disconnect() {
        val err = tunnel.disconnect()
        if (err != null && err.code != "not_connected") throw AppError(err.code, err.message)
    }

    override suspend fun updatePassword(password: String): Unit = lock.withLock {
        if (password.isEmpty()) throw AppError("invalid_credentials", "enter the password")
        val (ent, user) = requireAccount()
        onIo { credentials.save(ent, user, password) }
    }

    private fun tunnelActive() = tunnel.status.value.state.let {
        it == TunnelState.CONNECTING || it == TunnelState.CONNECTED || it == TunnelState.RECONNECTING
    }

    /** Stops the tunnel and waits until it is down. */
    private suspend fun stopTunnel() {
        tunnel.disconnect()
        withTimeoutOrNull(STOP_WAIT_MS) {
            tunnel.status.first { it.state == TunnelState.IDLE || it.state == TunnelState.FAILED }
        }
    }

    override suspend fun switchAccount(username: String, password: String) {
        val user = username.trim()
        if (user.isEmpty() || password.isEmpty()) throw AppError("invalid_credentials", "enter the username and password")
        requireAccount()
        // The running session still uses the old account.
        val reconnect = tunnelActive()
        if (reconnect) stopTunnel()
        lock.withLock {
            val (ent, old) = requireAccount()
            onIo {
                credentials.save(ent, user, password)
                if (old != user) runCatching { credentials.delete(ent, old) }
            }
            commit(settings.copy(username = user))
        }
        if (reconnect) connect(null)
    }

    override suspend fun logout() {
        val st = tunnel.status.value.state
        if (st != TunnelState.IDLE && st != TunnelState.FAILED) stopTunnel()
        lock.withLock {
            val s = settings
            if (s.enterprise != null && s.username != null) onIo { credentials.delete(s.enterprise, s.username) }
            // Keep a migrated server address: it applies to every enterprise.
            commit(Settings(server = s.server))
            pending = null
            refreshError = null
            publish()
        }
    }

    /**
     * The request the system-started service connects (always-on): the selected
     * node with the saved account, or null when something is missing.
     */
    fun savedRequest(): ConnectRequest? {
        val s = settings
        val ent = s.enterprise ?: return null
        val user = s.username ?: return null
        val node = s.nodes.firstOrNull { it.id == s.selectedNode && !it.offline } ?: return null
        val password = try {
            credentials.load(ent, user)
        } catch (e: AppError) {
            return null
        }
        return ConnectRequest(node.config, user, password, Node(node.id, node.name))
    }
}
