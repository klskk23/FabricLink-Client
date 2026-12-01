package com.fancywan.fabriclink

import android.graphics.Bitmap
import android.util.Log
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.fancywan.fabriclink.tunnel.TunnelState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Diagnostics, Logs and Settings against a real VPN node (local only, see
 * test/app-emulator.sh): signs in through the repository when needed, connects,
 * then runs DNS (system, tunnel, compare), ping (system routing and forced local)
 * and a traceroute through the UI. Arguments as RealServerFlowTest. Results are
 * logged under FLAPP (path labels, statuses, counts; no credentials); screenshots
 * go to the app's external files dir (shots/android-s3-*.png).
 */
@RunWith(AndroidJUnit4::class)
class DiagnosticsFlowTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private val args = InstrumentationRegistry.getArguments()
    private val app get() = compose.activity.application as FabricApp
    private fun str(id: Int) = compose.activity.getString(id)
    private fun log(msg: String) = Log.i("FLAPP", msg)

    private fun exists(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()
    private fun waitTag(tag: String, ms: Long = 30_000) = compose.waitUntil(ms) { exists(tag) }

    private fun SemanticsNodeInteraction.text(): String {
        val c = fetchSemanticsNode().config
        return (c.getOrNull(SemanticsProperties.Text)?.joinToString(" ") ?: "") + (c.getOrNull(SemanticsProperties.EditableText)?.text ?: "")
    }

    private fun texts(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().map { n ->
        n.config.getOrNull(SemanticsProperties.Text)?.joinToString(" ").orEmpty()
    }

    private fun shot(name: String) {
        compose.waitForIdle()
        Thread.sleep(500)
        val bmp = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: return
        val dir = File(compose.activity.getExternalFilesDir(null), "shots").apply { mkdirs() }
        File(dir, "android-s3-$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun choose(field: String, value: String) {
        compose.onNodeWithTag(field).performScrollTo().performClick()
        waitTag("$field-$value", 5_000)
        compose.onNodeWithTag("$field-$value").performClick()
        compose.waitForIdle()
    }

    /** Waits for the run status badge to leave "running". */
    private fun waitRun(ms: Long) {
        val running = str(R.string.dx_status_running)
        compose.waitUntil(ms) { exists("run-status") && compose.onNodeWithTag("run-status").text() != running }
    }

    @Test fun diagnosticsLogsSettings() {
        val enterprise = args.getString("enterprise")
        val authFile = args.getString("auth")
        assumeTrue("needs -e enterprise and -e auth", enterprise != null && authFile != null)
        if (!app.repository.state.value.onboarded) {
            val (user, password) = File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, authFile!!).readLines()
                .map { it.trim() }.let { it[0] to it[1] }
            runBlocking {
                app.repository.onboardEnterprise(enterprise!!)
                app.repository.onboardCredentials(user, password)
            }
        }
        waitTag("primary-action")
        if (app.repository.state.value.status.state != TunnelState.CONNECTED) {
            compose.onNodeWithTag("primary-action").performClick()
            compose.waitUntil(90_000) { app.repository.state.value.status.state in setOf(TunnelState.CONNECTED, TunnelState.FAILED) }
        }
        assertEquals(TunnelState.CONNECTED, app.repository.state.value.status.state)
        log("RESULT connected")

        // DNS: system, tunnel, then system vs tunnel.
        compose.onNodeWithTag("tab-diagnostics").performClick()
        shot("diagnostics")
        compose.onNodeWithTag("dns-target").performTextInput("example.com")
        compose.onNodeWithTag("dns-run").performClick()
        compose.waitUntil(20_000) { exists("dns-result-system") }
        log("RESULT dns system path=${texts("path-label")} answers=${texts("dns-answer").size} error=${exists("error")}")
        choose("dns-resolver", "tunnel")
        compose.onNodeWithTag("dns-run").performScrollTo().performClick()
        compose.waitUntil(20_000) { exists("dns-result-tunnel") }
        log("RESULT dns tunnel path=${texts("path-label")} answers=${texts("dns-answer").size} error=${exists("error")}")
        choose("dns-resolver", "compare")
        compose.onNodeWithTag("dns-run").performScrollTo().performClick()
        compose.waitUntil(20_000) { exists("dns-result-system") && exists("dns-result-tunnel") }
        log("RESULT dns compare path=${texts("path-label")} answers=${texts("dns-answer").size}")
        compose.onNodeWithTag("dns-result").performScrollTo()
        shot("dns-compare")
        choose("dns-resolver", "system")
        choose("dns-route", "local")
        compose.onNodeWithTag("dns-run").performScrollTo().performClick()
        compose.waitUntil(20_000) { exists("path-forced") }
        log("RESULT dns system forced-local path=${texts("path-label")} answers=${texts("dns-answer").size}")

        // Ping through the system's routing (the VPN), then bound to the local network.
        compose.onNodeWithTag("tool-ping").performScrollTo().performClick()
        compose.onNodeWithTag("ping-target").performTextInput("1.1.1.1")
        compose.onNodeWithTag("ping-run").performClick()
        waitRun(30_000)
        log("RESULT ping path=${texts("path-label")} status=${compose.onNodeWithTag("run-status").text()} sent/received=${compose.onNodeWithTag("ping-sent-received").text()}")
        compose.onNodeWithTag("ping-result").performScrollTo()
        shot("ping")
        choose("ping-route", "local")
        compose.onNodeWithTag("ping-run").performScrollTo().performClick()
        compose.waitUntil(10_000) { exists("path-forced") }
        waitRun(30_000)
        log("RESULT ping forced-local path=${texts("path-label")} status=${compose.onNodeWithTag("run-status").text()} sent/received=${compose.onNodeWithTag("ping-sent-received").text()}")
        compose.onNodeWithTag("ping-result").performScrollTo()
        shot("ping-local")

        // Traceroute through the VPN.
        compose.onNodeWithTag("tool-trace").performScrollTo().performClick()
        compose.onNodeWithTag("trace-target").performTextInput("1.1.1.1")
        compose.onNodeWithTag("trace-hops").performTextReplacement("15")
        compose.onNodeWithTag("trace-run").performClick()
        waitRun(120_000)
        val hops = texts("trace-hop")
        log("RESULT trace path=${texts("path-label")} status=${compose.onNodeWithTag("run-status").text()} summary=${compose.onNodeWithTag("trace-summary").text()} hops=${hops.size} no-reply=${hops.count { it.contains(str(R.string.dx_trace_no_reply)) }}")
        compose.onNodeWithTag("trace-result").performScrollTo()
        shot("trace")

        // Logs and settings.
        compose.onNodeWithTag("tab-logs").performClick()
        waitTag("log-list")
        log("RESULT logs lines=${compose.onNodeWithTag("log-count").text()}")
        shot("logs")
        compose.onNodeWithTag("log-search").performTextInput("fabriclink:")
        compose.waitForIdle()
        log("RESULT logs search=${compose.onNodeWithTag("log-count").text()}")
        shot("logs-search")
        compose.onNodeWithTag("tab-settings").performClick()
        compose.onNodeWithTag("version").performScrollTo()
        log("RESULT settings version=${compose.onNodeWithTag("version").text()} language=${compose.onNodeWithTag("language").text()}")
        shot("settings")

        compose.onNodeWithTag("tab-connection").performClick()
        compose.onNodeWithTag("primary-action").performClick()
        compose.waitUntil(30_000) { app.repository.state.value.status.state in setOf(TunnelState.IDLE, TunnelState.FAILED) }
        log("RESULT done state=${app.repository.state.value.status.state.wire}")
    }
}
