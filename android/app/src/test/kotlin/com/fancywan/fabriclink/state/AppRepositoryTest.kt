package com.fancywan.fabriclink.state

import com.fancywan.fabriclink.api.AppError
import com.fancywan.fabriclink.api.Profiles
import com.fancywan.fabriclink.store.Settings
import com.fancywan.fabriclink.store.SettingsStore
import com.fancywan.fabriclink.tunnel.TunnelError
import com.fancywan.fabriclink.tunnel.TunnelState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class AppRepositoryTest {
    @get:Rule val tmp = TemporaryFolder()

    private val api = FakeApi()
    private val creds = MemoryCredentials()
    private val tunnel = FakeTunnel()
    private val file by lazy { File(tmp.root, "settings.json") }
    private val ent = "Acme0001"
    private val default = "https://api.example.com"
    @Volatile private var otherDevice: String? = null

    private fun TestScope.repo(): AppRepository {
        val d = UnconfinedTestDispatcher(testScheduler)
        return AppRepository(api, SettingsStore(file), creds, tunnel, default, CoroutineScope(backgroundScope.coroutineContext + d), d, clock = { 1_000_000L },
            otherDevice = { otherDevice })
    }

    private suspend fun expect(code: String, fn: suspend () -> Unit) {
        try {
            fn()
            fail("expected $code")
        } catch (e: AppError) {
            assertEquals(code, e.code)
        }
    }

    private suspend fun AppRepository.signIn(user: String = "alice", pw: String = "pw1") {
        onboardEnterprise(ent)
        onboardCredentials(user, pw)
    }

    @Test fun onboardingChecksTheCodeThenSavesTheAccount() = runTest {
        api.profiles[ent] = Profiles(ent, listOf(apiNode("a"), apiNode("b")), null)
        val r = repo()
        expect("invalid_enterprise") { r.onboardEnterprise("  ") }
        expect("enterprise_not_found") { r.onboardEnterprise("Nope") }
        expect("not_onboarded") { r.onboardCredentials("alice", "pw") }
        assertEquals(2, r.onboardEnterprise(" $ent "))
        assertEquals("fetch $default $ent", api.calls.last())
        expect("invalid_credentials") { r.onboardCredentials(" ", "pw") }
        assertFalse(r.state.value.onboarded)
        r.onboardCredentials(" alice ", "pw1")
        val st = r.state.value
        assertTrue(st.onboarded)
        assertEquals(ent, st.enterprise)
        assertEquals("alice", st.username)
        assertEquals(listOf("a", "b"), st.nodes.map { it.id })
        assertEquals("a", st.selectedNode)
        assertEquals(1000L, st.lastRefresh)
        assertEquals("pw1", creds.load(ent, "alice"))
        // Persisted: a new process sees the account; the file has no password.
        val saved = SettingsStore(file).load()
        assertTrue(saved.onboarded)
        assertEquals(default, saved.server)
        assertFalse(file.readText().contains("pw1"))
    }

    @Test fun refreshFollowsMigrationAndUsesThePreviousAddressAsFallback() = runTest {
        api.profiles[ent] = Profiles(ent, listOf(apiNode("a")), null)
        val r = repo()
        r.signIn()
        api.profiles[ent] = Profiles(ent, listOf(apiNode("a")), "https://new.example.com")
        r.refresh()
        assertEquals("fallback $default null $ent", api.calls.last())
        var s = SettingsStore(file).load()
        assertEquals("https://new.example.com", s.server)
        assertEquals(default, s.previousServer)
        r.refresh()
        assertEquals("fallback https://new.example.com $default $ent", api.calls.last())
        s = SettingsStore(file).load()
        assertEquals("https://new.example.com", s.server)
    }

    @Test fun refreshErrorIsShownUntilTheNextSuccess() = runTest {
        api.profiles[ent] = Profiles(ent, listOf(apiNode("a")), null)
        val r = repo()
        r.signIn()
        api.error = AppError("network_unreachable", "connect failed")
        expect("network_unreachable") { r.refresh() }
        assertEquals("network_unreachable", r.state.value.refreshError?.code)
        assertFalse(r.state.value.refreshing)
        assertEquals(listOf("a"), r.state.value.nodes.map { it.id }) // cache kept
        api.error = null
        r.refresh()
        assertNull(r.state.value.refreshError)
    }

    @Test fun removedNodesDisappearAndCannotBeConnected() = runTest {
        api.profiles[ent] = Profiles(ent, listOf(apiNode("a"), apiNode("b")), null)
        val r = repo()
        r.signIn()
        r.selectNode("b")
        api.profiles[ent] = Profiles(ent, listOf(apiNode("a", "A renamed")), null)
        r.refresh()
        val st = r.state.value
        assertEquals(listOf(NodeItem("a", "A renamed", false)), st.nodes)
        assertEquals("a", st.selectedNode)
        expect("no_node") { r.connect("b") }
        expect("no_node") { r.connect("zzz") }
        expect("no_node") { r.selectNode("zzz") }
        assertTrue(tunnel.requests.isEmpty())
        // Connecting another node selects it.
        r.connect("a")
        assertEquals("a", r.state.value.selectedNode)
        assertEquals("a", SettingsStore(file).load().selectedNode)
    }

    @Test fun anotherDeviceOnTheNodeNeedsForce() = runTest {
        api.profiles[ent] = Profiles(ent, listOf(apiNode("a")), null)
        val r = repo()
        r.signIn()
        otherDevice = "Pixel 8"
        try {
            r.connect()
            fail("expected in_use_elsewhere")
        } catch (e: AppError) {
            assertEquals("in_use_elsewhere", e.code)
            assertEquals("Pixel 8", e.detail)
        }
        assertTrue(tunnel.requests.isEmpty())
        r.connect(force = true)
        assertEquals("a", tunnel.requests.single().node.id)
    }

    @Test fun connectUsesTheCachedConfigAndTheSavedPassword() = runTest {
        api.profiles[ent] = Profiles(ent, listOf(apiNode("a"), apiNode("b")), null)
        val r = repo()
        r.signIn()
        r.connect()
        val req = tunnel.requests.single()
        assertEquals(apiNode("a").config, req.profile)
        assertEquals("alice", req.username)
        assertEquals("pw1", req.password)
        assertEquals("a", req.node.id)
        assertEquals("A", req.node.name)
        assertEquals(TunnelState.CONNECTING, r.state.value.status.state)
        tunnel.connectError = TunnelError("profile_rejected", "profile contains a forbidden directive: line 2: up (runs a program)")
        expect("profile_rejected") { r.connect("b") }
    }

    @Test fun missingPasswordIsReported() = runTest {
        api.profiles[ent] = Profiles(ent, listOf(apiNode("a")), null)
        val r = repo()
        r.signIn()
        creds.map.clear()
        expect("no_credentials") { r.connect() }
        assertNull(r.savedRequest())
    }

    @Test fun authFailedThenNewPasswordAndRetry() = runTest {
        api.profiles[ent] = Profiles(ent, listOf(apiNode("a")), null)
        val r = repo()
        r.signIn()
        r.connect()
        tunnel.set(TunnelState.FAILED, TunnelError("auth_failed", "the server rejected the username or password"))
        assertEquals("auth_failed", r.state.value.status.error?.code)
        expect("invalid_credentials") { r.updatePassword("") }
        r.updatePassword("pw2")
        r.connect("a")
        assertEquals(listOf("pw1", "pw2"), tunnel.requests.map { it.password })
        assertEquals("pw2", creds.load(ent, "alice"))
    }

    @Test fun switchAccountWhileConnectedReconnectsWithTheNewAccount() = runTest {
        api.profiles[ent] = Profiles(ent, listOf(apiNode("a"), apiNode("b")), null)
        val r = repo()
        r.signIn()
        r.connect("b")
        tunnel.set(TunnelState.CONNECTED)
        expect("invalid_credentials") { r.switchAccount("bob", "") }
        r.switchAccount(" bob ", "pw-bob")
        assertEquals(1, tunnel.disconnects)
        assertEquals("bob", r.state.value.username)
        assertEquals(ent, r.state.value.enterprise)
        assertEquals(mapOf((ent to "bob") to "pw-bob"), creds.map)
        val last = tunnel.requests.last()
        assertEquals(2, tunnel.requests.size)
        assertEquals("bob" to "pw-bob", last.username to last.password)
        assertEquals("b", last.node.id)
        assertEquals("bob", SettingsStore(file).load().username)
    }

    @Test fun switchAccountWhileIdleOnlySaves() = runTest {
        api.profiles[ent] = Profiles(ent, listOf(apiNode("a")), null)
        val r = repo()
        r.signIn()
        r.switchAccount("alice", "pw-new")
        assertEquals(0, tunnel.disconnects)
        assertTrue(tunnel.requests.isEmpty())
        assertEquals("pw-new", creds.load(ent, "alice"))
    }

    @Test fun logoutDisconnectsForgetsTheAccountAndKeepsAMigratedServer() = runTest {
        api.profiles[ent] = Profiles(ent, listOf(apiNode("a")), "https://new.example.com")
        val r = repo()
        r.signIn()
        r.connect()
        tunnel.set(TunnelState.CONNECTED)
        r.logout()
        assertEquals(1, tunnel.disconnects)
        assertTrue(creds.map.isEmpty())
        val st = r.state.value
        assertFalse(st.onboarded)
        assertTrue(st.nodes.isEmpty())
        assertEquals(Settings(server = "https://new.example.com"), SettingsStore(file).load())
        assertNull(r.savedRequest())
        // The next onboarding uses the migrated address.
        r.onboardEnterprise(ent)
        assertEquals("fetch https://new.example.com $ent", api.calls.last())
    }

    @Test fun savedRequestForAlwaysOn() = runTest {
        api.profiles[ent] = Profiles(ent, listOf(apiNode("a"), apiNode("b")), null)
        val r = repo()
        assertNull(r.savedRequest())
        r.signIn()
        r.selectNode("b")
        // A new process (the system started the VPN service) reads the same storage.
        val again = repo()
        val req = again.savedRequest()!!
        assertEquals("b", req.node.id)
        assertEquals("alice" to "pw1", req.username to req.password)
        assertEquals(apiNode("b").config, req.profile)
        api.profiles[ent] = Profiles(ent, listOf(apiNode("a")), null)
        again.refresh()
        // The selected node was removed: always-on falls back to the first node.
        assertEquals("a", again.savedRequest()!!.node.id)
    }

    @Test fun autoRefreshAtStartAndEvery30Minutes() = runTest {
        api.profiles[ent] = Profiles(ent, listOf(apiNode("a")), null)
        val r = repo()
        r.startAutoRefresh()
        runCurrent()
        assertTrue(api.calls.isEmpty()) // not onboarded: nothing to refresh
        r.signIn()
        val before = api.calls.size
        advanceTimeBy(AppRepository.REFRESH_EVERY_MS + 1)
        assertEquals(before + 1, api.calls.size)
        advanceTimeBy(AppRepository.REFRESH_EVERY_MS)
        assertEquals(before + 2, api.calls.size)
    }

    @Test fun ratesAreSampledOnceASecondWhileConnected() = runTest {
        api.profiles[ent] = Profiles(ent, listOf(apiNode("a")), null)
        val r = repo()
        r.signIn()
        r.connect()
        advanceTimeBy(3001)
        assertTrue(r.samples.value.isEmpty())
        tunnel.set(TunnelState.CONNECTED)
        tunnel.status.value = tunnel.status.value.copy(rxRate = 2048, txRate = 512)
        advanceTimeBy(3001)
        assertEquals(List(3) { RateSample(2048, 512) }, r.samples.value)
        advanceTimeBy(120_000)
        assertEquals(CHART_SECONDS, r.samples.value.size)
        r.disconnect()
        runCurrent()
        assertTrue(r.samples.value.isEmpty())
        r.disconnect() // not connected: no error
    }
}
