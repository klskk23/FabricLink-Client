package com.fancywan.fabriclink.ui

import android.app.Application
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import com.fancywan.fabriclink.api.AppError
import com.fancywan.fabriclink.api.Profiles
import com.fancywan.fabriclink.state.AppRepository
import com.fancywan.fabriclink.state.FakeApi
import com.fancywan.fabriclink.state.FakeDiagnostics
import com.fancywan.fabriclink.state.FakeTunnel
import com.fancywan.fabriclink.state.MemoryCredentials
import com.fancywan.fabriclink.state.apiNode
import com.fancywan.fabriclink.store.SettingsStore
import com.fancywan.fabriclink.tunnel.LogBuffer
import com.fancywan.fabriclink.tunnel.TunnelError
import com.fancywan.fabriclink.tunnel.TunnelState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** Compose UI on the JVM (Robolectric) with the real repository over fakes. English unless noted. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, qualifiers = "w360dp-h740dp")
class AppUiTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val tmp = TemporaryFolder()

    private val ent = "Acme0001"
    private val api = FakeApi().apply { profiles[ent] = Profiles(ent, listOf(apiNode("a", "Tokyo"), apiNode("b", "Paris")), null) }
    private val creds = MemoryCredentials()
    private val tunnel = FakeTunnel()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var consent = true

    @After fun stop() = scope.cancel()

    @Volatile private var otherDevice: String? = null

    private fun repo() = AppRepository(
        api, SettingsStore(File(tmp.root, "settings.json")), creds, tunnel, "https://api.example.com", scope, Dispatchers.Unconfined,
        otherDevice = { otherDevice },
    )

    private fun show(signedIn: Boolean): AppRepository {
        val r = repo()
        if (signedIn) runBlocking {
            r.onboardEnterprise(ent)
            r.onboardCredentials("alice", "pw1")
        }
        compose.setContent { FabricLinkApp(r, VpnPreparer { consent }, FakeDiagnostics(), LogBuffer()) }
        return r
    }

    private fun primary(label: String) = compose.onNodeWithTag("primary-action").assert(hasText(label))

    @Test fun onboardingShowsErrorsWithDetailsThenSignsIn() {
        val r = show(signedIn = false)
        compose.onNodeWithText("Enter your enterprise code").assertIsDisplayed()
        compose.onNodeWithTag("enterprise").performTextInput("Nope")
        compose.onNodeWithText("Next").performClick()
        compose.onNodeWithText("No enterprise with this code. Check the code and try again.").assertIsDisplayed()
        compose.onNodeWithText("Details").performClick()
        compose.onNodeWithText("enterprise Nope not found").assertIsDisplayed()

        compose.onNodeWithTag("enterprise").performTextReplacement(ent)
        compose.onNodeWithText("Next").performClick()
        compose.onNodeWithText("Acme0001 · 2 servers").assertIsDisplayed()
        compose.onNodeWithText("Done").assertIsNotEnabled()
        compose.onNodeWithTag("username").performTextInput("alice")
        compose.onNodeWithTag("password").performTextInput("pw1")
        compose.onNodeWithText("Done").performClick()

        compose.onNodeWithTag("status-title").assert(hasText("Not connected"))
        primary("Connect").assertIsEnabled()
        compose.waitForIdle()
        assertTrue(r.state.value.onboarded)
        compose.waitForIdle()
        assertEquals("pw1", creds.load(ent, "alice"))
    }

    @Test fun primaryButtonFollowsTheTunnelState() {
        show(signedIn = true)
        compose.onNodeWithTag("node-a").assert(hasText("Tokyo"))
        primary("Connect").performClick()
        compose.waitForIdle()
        assertEquals("a", tunnel.requests.single().node.id)
        primary("Cancel")
        compose.onNodeWithTag("status-title").assert(hasText("Connecting…"))

        tunnel.set(TunnelState.CONNECTED)
        compose.onNodeWithTag("status-title").assert(hasText("Connected securely"))
        compose.onNodeWithText("10.8.0.6").assertIsDisplayed()
        compose.onNodeWithTag("traffic").assertExists()
        compose.onNodeWithText("Current").assertExists()

        tunnel.set(TunnelState.RECONNECTING, TunnelError("connection_lost", "OpenVPN stopped"))
        tunnel.status.value = tunnel.status.value.copy(attempt = 2)
        compose.onNodeWithText("Attempt 2 · The connection was lost.").assertIsDisplayed()
        primary("Disconnect").performClick()
        compose.waitForIdle()
        assertEquals(1, tunnel.disconnects)
        primary("Connect")
    }

    @Test fun everyPageShowsTheBrandHeaderNamedAfterThePage() {
        show(signedIn = true)
        for ((tab, title) in listOf("connection" to "Connection", "diagnostics" to "Diagnostics", "logs" to "Connection log", "settings" to "Settings")) {
            compose.onNodeWithTag("tab-$tab").performClick()
            compose.onNodeWithTag("page-header").assertIsDisplayed().assert(hasContentDescription(title)).assert(isHeading())
        }
    }

    @Test fun deniedVpnConsentIsShownAndNothingConnects() {
        consent = false
        show(signedIn = true)
        primary("Connect").performClick()
        compose.onNodeWithText("The VPN permission wasn’t granted.").assertIsDisplayed()
        compose.waitForIdle()
        assertTrue(tunnel.requests.isEmpty())
    }

    @Test fun anotherDeviceOnTheNodeAsksBeforeConnecting() {
        show(signedIn = true)
        otherDevice = "Pixel 8"
        primary("Connect").performClick()
        compose.onNodeWithText("This account is connected to this node on Pixel 8").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        compose.waitForIdle()
        assertTrue(tunnel.requests.isEmpty())
        primary("Connect").performClick()
        compose.onNodeWithTag("connect-anyway").performClick()
        compose.waitForIdle()
        assertEquals(1, tunnel.requests.size)
    }

    @Test fun takenOverShowsTheOtherDevice() {
        show(signedIn = true)
        primary("Connect").performClick()
        tunnel.set(TunnelState.FAILED, TunnelError("in_use_elsewhere", "taken over", "MacBook"))
        compose.onNodeWithText("This account connected to this node on MacBook; this device was disconnected.").assertIsDisplayed()
    }

    @Test fun authFailedOffersToReenterThePasswordAndRetries() {
        show(signedIn = true)
        primary("Connect").performClick()
        tunnel.set(TunnelState.FAILED, TunnelError("auth_failed", "the server rejected the username or password"))
        compose.onNodeWithTag("status-title").assert(hasText("Connection failed"))
        compose.onNodeWithText("The server rejected the username or password.").assertIsDisplayed()
        primary("Retry")
        compose.onNodeWithTag("reenter-password").performClick()
        compose.onNodeWithTag("retry-password").performTextInput("pw2")
        compose.onNodeWithText("Save and retry").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(listOf("pw1", "pw2"), tunnel.requests.map { it.password })
        compose.waitForIdle()
        assertEquals("pw2", creds.load(ent, "alice"))
        primary("Cancel")
    }

    @Test fun removedNodeDisappearsAfterRefresh() {
        val r = show(signedIn = true)
        compose.onNodeWithTag("node-b").performClick()
        compose.onNodeWithTag("node-b").assertIsSelected()
        api.profiles[ent] = Profiles(ent, listOf(apiNode("a", "Tokyo")), null)
        compose.onNodeWithTag("nodes").performScrollTo()
        compose.onNodeWithContentDescription("Refresh server list").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("node-b").assertDoesNotExist()
        assertEquals("a", r.state.value.selectedNode)
        compose.onNodeWithTag("node-a").assertIsSelected()

        api.error = AppError("network_unreachable", "java.net.ConnectException: refused")
        compose.onNodeWithContentDescription("Refresh server list").performClick()
        compose.onNodeWithText("Couldn’t refresh the server list: Can’t reach the server. Check your network connection.").assertIsDisplayed()
    }

    // Robolectric's default screen: on larger configured screens the dialog never reports idle under Robolectric.
    @Test @Config(qualifiers = "w320dp-h470dp")
    fun signOutFromSettingsReturnsToOnboarding() {
        val r = show(signedIn = true)
        compose.onNodeWithTag("tab-settings").performClick()
        compose.onNodeWithText("Acme0001 · 2 servers").assertIsDisplayed()
        compose.onNodeWithTag("switch-account").performClick()
        compose.onNodeWithTag("switch-username").performTextReplacement("bob")
        compose.onNodeWithTag("switch-password").performTextReplacement("pw-bob")
        compose.onNodeWithTag("switch-confirm").performClick()
        compose.onNodeWithText("bob").assertIsDisplayed()
        compose.waitForIdle()
        assertEquals("pw-bob", creds.load(ent, "bob"))

        compose.onNodeWithTag("sign-out").performClick()
        compose.onNodeWithText("Sign out of the enterprise?").assertIsDisplayed()
        compose.onNodeWithTag("sign-out-confirm").performClick()
        compose.onNodeWithText("Enter your enterprise code").assertIsDisplayed()
        compose.waitForIdle()
        assertTrue(creds.map.isEmpty())
        compose.waitForIdle()
        assertEquals(false, r.state.value.onboarded)
    }

    @Test @Config(qualifiers = "+zh-rCN")
    fun chinese() {
        show(signedIn = true)
        compose.onNodeWithTag("status-title").assert(hasText("未连接"))
        primary("连接")
        compose.onNodeWithText("节点").assertIsDisplayed()
        compose.onNodeWithText("2 个节点").assertIsDisplayed()
        compose.onNodeWithText("刚刚更新").assertIsDisplayed()
        tunnel.status.value = tunnel.status.value.copy(state = TunnelState.FAILED, error = TunnelError("auth_failed", "rejected"))
        compose.onNodeWithTag("status-title").assert(hasText("连接失败"))
        compose.onNodeWithText("服务器拒绝了用户名或密码。").assertIsDisplayed()
        primary("重试")
        compose.onNodeWithText("重新输入密码").assertIsDisplayed()
        compose.onNodeWithTag("tab-settings").performClick()
        compose.onNodeWithText("注销企业号").assertIsDisplayed()
    }

    @Test @Config(qualifiers = "+zh-rCN")
    fun chineseOnboarding() {
        show(signedIn = false)
        compose.onNodeWithText("输入企业号").assertIsDisplayed()
        compose.onNodeWithText("第 1 步，共 2 步").assertIsDisplayed()
        compose.onNodeWithTag("enterprise").performTextInput("Nope")
        compose.onNodeWithText("下一步").performClick()
        compose.onNodeWithText("企业不存在，请检查企业号。").assertIsDisplayed()
        compose.onNodeWithText("详情").assertIsDisplayed()
    }

    @Test fun english() {
        show(signedIn = true)
        compose.onNodeWithTag("status-title").assert(hasText("Not connected"))
        compose.onNodeWithText("Servers").assertIsDisplayed()
        compose.onNodeWithText("Updated just now").assertIsDisplayed()
    }
}
