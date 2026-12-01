package com.fancywan.fabriclink

import android.graphics.Bitmap
import android.util.Log
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.fancywan.fabriclink.tunnel.TunnelState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.URL
import kotlin.concurrent.thread

/**
 * The app against a real server and VPN node, driven through the UI (local only, see
 * test/app-emulator.sh). Arguments: `enterprise` (code) and `auth` (a file in the app's
 * private files dir with the VPN username and password on two lines). Skipped without them. Results are
 * logged under FLAPP without addresses or credentials; screenshots go to the app's
 * external files dir (shots/).
 */
@RunWith(AndroidJUnit4::class)
class RealServerFlowTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private val args = InstrumentationRegistry.getArguments()
    private val app get() = compose.activity.application as FabricApp
    private fun str(id: Int) = compose.activity.getString(id)
    private fun log(msg: String) = Log.i("FLAPP", msg)

    private fun waitTag(tag: String, ms: Long = 30_000) =
        compose.waitUntil(ms) { compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty() }

    private fun waitState(vararg s: TunnelState, ms: Long = 90_000) {
        compose.waitUntil(ms) { app.repository.state.value.status.state in s }
        compose.waitForIdle()
    }

    private fun shot(name: String) {
        compose.waitForIdle()
        Thread.sleep(400)
        val bmp = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: return
        val dir = File(compose.activity.getExternalFilesDir(null), "shots").apply { mkdirs() }
        File(dir, "android-$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** Some traffic through the tunnel so the rates move. */
    private fun traffic() = thread {
        repeat(6) {
            runCatching { (URL("https://1.1.1.1/").openConnection()).apply { connectTimeout = 3000; readTimeout = 3000 }.getInputStream().use { it.readBytes() } }
            Thread.sleep(500)
        }
    }

    @Test fun onboardConnectDisconnect() {
        val enterprise = args.getString("enterprise")
        val authFile = args.getString("auth")
        assumeTrue("needs -e enterprise and -e auth", enterprise != null && authFile != null)
        val (user, password) = File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, authFile!!).readLines().map { it.trim() }.let { it[0] to it[1] }

        // Onboarding.
        waitTag("enterprise")
        shot("onboarding-1")
        compose.onNodeWithTag("enterprise").performTextInput(enterprise!!)
        compose.onNodeWithText(str(R.string.onboarding_next)).performClick()
        waitTag("username")
        compose.onNodeWithTag("username").performTextInput(user)
        shot("onboarding-2")
        compose.onNodeWithTag("password").performTextInput(password)
        compose.onNodeWithText(str(R.string.onboarding_finish)).performClick()
        waitTag("status-card")
        val st0 = app.repository.state.value
        log("RESULT onboarded=${st0.onboarded} nodes=${st0.nodes.size} offline=${st0.nodes.count { it.offline }} selected=${st0.selectedNode != null}")
        assertTrue(st0.onboarded && st0.nodes.isNotEmpty())
        compose.onNodeWithTag("primary-action").assert(hasText(str(R.string.home_connect)))
        shot("connection-idle")

        // Connect.
        compose.onNodeWithTag("primary-action").performClick()
        waitState(TunnelState.CONNECTED, TunnelState.FAILED)
        var st = app.repository.state.value.status
        log("RESULT connect state=${st.state.wire} error=${st.error?.code ?: "none"} ip=${if (st.tunnelIp != null) "set" else "none"}")
        assertEquals(TunnelState.CONNECTED, st.state)
        traffic().join()
        compose.waitUntil(15_000) { app.repository.samples.value.size >= 5 }
        compose.onNodeWithTag("status-title").assert(hasText(str(R.string.status_connected)))
        compose.onNodeWithTag("rate-down").assertExists()
        compose.onNodeWithTag("rate-chart").assertExists()
        st = app.repository.state.value.status
        log("RESULT traffic rx=${st.rxBytes} tx=${st.txBytes} samples=${app.repository.samples.value.size} max_rx_rate=${app.repository.samples.value.maxOf { it.rx }}")
        assertTrue(st.rxBytes > 0 && st.txBytes > 0)
        shot("connection-connected")

        // Disconnect.
        compose.onNodeWithTag("primary-action").performClick()
        waitState(TunnelState.IDLE, TunnelState.FAILED, ms = 30_000)
        log("RESULT disconnect state=${app.repository.state.value.status.state.wire}")
        assertEquals(TunnelState.IDLE, app.repository.state.value.status.state)

        // Wrong saved password: auth_failed, re-enter it, connected again.
        runBlocking { app.repository.updatePassword("$password-wrong") }
        compose.onNodeWithTag("primary-action").performClick()
        waitState(TunnelState.FAILED, TunnelState.CONNECTED)
        st = app.repository.state.value.status
        log("RESULT wrong-password state=${st.state.wire} error=${st.error?.code ?: "none"}")
        assertEquals("auth_failed", st.error?.code)
        shot("auth-failed")
        compose.onNodeWithTag("reenter-password").performClick()
        compose.onNodeWithTag("retry-password").performTextInput(password)
        compose.onNodeWithText(str(R.string.home_save_retry)).performScrollTo().performClick()
        // The retry starts asynchronously: wait for it to leave the previous failure first.
        compose.waitUntil(15_000) { app.repository.state.value.status.state != TunnelState.FAILED }
        waitState(TunnelState.CONNECTED, TunnelState.FAILED)
        log("RESULT retry state=${app.repository.state.value.status.state.wire}")
        assertEquals(TunnelState.CONNECTED, app.repository.state.value.status.state)
        compose.onNodeWithTag("primary-action").performClick()
        waitState(TunnelState.IDLE, TunnelState.FAILED, ms = 30_000)

        // Settings: account section and its dialogs (cancelled).
        compose.onNodeWithTag("tab-settings").performClick()
        shot("settings")
        compose.onNodeWithTag("switch-account").performClick()
        waitTag("switch-password")
        shot("switch-account")
        compose.onNodeWithText(str(R.string.common_cancel)).performClick()
        compose.onNodeWithTag("sign-out").performClick()
        waitTag("sign-out-confirm")
        shot("sign-out")
        compose.onNodeWithText(str(R.string.common_cancel)).performClick()
        compose.onNodeWithTag("tab-connection").performClick()
        log("RESULT done saved_request=${app.repository.savedRequest() != null}")
    }
}
