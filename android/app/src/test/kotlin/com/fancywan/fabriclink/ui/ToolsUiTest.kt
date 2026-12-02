package com.fancywan.fabriclink.ui

import android.app.Application
import android.content.ClipboardManager
import android.provider.Settings
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import com.fancywan.fabriclink.BuildConfig
import com.fancywan.fabriclink.api.AppError
import com.fancywan.fabriclink.api.Profiles
import com.fancywan.fabriclink.diag.DiagPath
import com.fancywan.fabriclink.diag.DnsAnswer
import com.fancywan.fabriclink.diag.DnsResponse
import com.fancywan.fabriclink.diag.DnsResult
import com.fancywan.fabriclink.diag.DnsType
import com.fancywan.fabriclink.diag.PathKind
import com.fancywan.fabriclink.diag.PingReply
import com.fancywan.fabriclink.diag.ProbeStatus
import com.fancywan.fabriclink.diag.Resolver
import com.fancywan.fabriclink.diag.ResolverChoice
import com.fancywan.fabriclink.diag.Route
import com.fancywan.fabriclink.diag.RunEvent
import com.fancywan.fabriclink.diag.RunInfo
import com.fancywan.fabriclink.diag.TraceHop
import com.fancywan.fabriclink.diag.TraceProbe
import com.fancywan.fabriclink.state.AppRepository
import com.fancywan.fabriclink.state.FakeApi
import com.fancywan.fabriclink.state.FakeDiagnostics
import com.fancywan.fabriclink.state.FakeTunnel
import com.fancywan.fabriclink.state.MemoryCredentials
import com.fancywan.fabriclink.state.apiNode
import com.fancywan.fabriclink.store.SettingsStore
import com.fancywan.fabriclink.tunnel.LogBuffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/** The Diagnostics, Logs and Settings pages over fakes. English unless noted. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, qualifiers = "w360dp-h740dp")
class ToolsUiTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val tmp = TemporaryFolder()

    private val ent = "Acme0001"
    private val api = FakeApi().apply { profiles[ent] = Profiles(ent, listOf(apiNode("a", "Tokyo")), null) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val diag = FakeDiagnostics()
    private val logs = LogBuffer(2000, clock = { 0L })

    @After fun stop() = scope.cancel()

    private fun show(tab: String) {
        val r = AppRepository(api, SettingsStore(File(tmp.root, "settings.json")), MemoryCredentials(), FakeTunnel(),
            "https://api.example.com", scope, Dispatchers.Unconfined)
        runBlocking {
            r.onboardEnterprise(ent)
            r.onboardCredentials("alice", "pw1")
        }
        compose.setContent { FabricLinkApp(r, VpnPreparer { true }, diag, logs) }
        compose.onNodeWithTag("tab-$tab").performClick()
    }

    private fun clipboard(): String {
        val cm = ApplicationProvider.getApplicationContext<Application>().getSystemService(ClipboardManager::class.java)
        return cm.primaryClip!!.getItemAt(0).text.toString()
    }

    private fun choose(field: String, value: String) {
        compose.onNodeWithTag(field).performScrollTo().performClick()
        compose.onNodeWithTag("$field-$value").performClick()
    }

    private val tunnel = DiagPath(PathKind.TUNNEL, "tun0")
    private val localForced = DiagPath(PathKind.LOCAL, "wlan0", forced = true)

    private fun compareResponse() = DnsResponse(
        "example.com", "example.com.", DnsType.AAAA,
        listOf(
            DnsResult(Resolver.SYSTEM, "10.8.0.1", "NOERROR", listOf(DnsAnswer("example.com.", "AAAA", 300, "2001:db8::1")), 12.5, tunnel),
            DnsResult(Resolver.TUNNEL, "10.8.0.1", "NXDOMAIN", emptyList(), 3.25, localForced),
        ),
    )

    @Test fun dnsCompareShowsEachResolverWithItsPath() {
        diag.dns = { compareResponse() }
        show("diagnostics")
        compose.onNodeWithTag("dns-run").assertIsNotEnabled()
        compose.onNodeWithTag("dns-target").performTextInput("example.com")
        choose("dns-type", "aaaa")
        choose("dns-resolver", "compare")
        choose("dns-route", "local")
        compose.onNodeWithTag("dns-run").assertIsEnabled().performClick()
        compose.waitForIdle()
        assertEquals(ResolverChoice.COMPARE, diag.dnsRequests.single().resolver)
        assertEquals(DnsType.AAAA, diag.dnsRequests.single().type)
        assertEquals(Route.LOCAL, diag.dnsRequests.single().route)

        compose.onNodeWithTag("dns-result").performScrollTo()
        compose.onNodeWithText("example.com. (AAAA)").assertExists()
        compose.onNodeWithText("System DNS · 10.8.0.1").assertExists()
        compose.onNodeWithText("Through the VPN tunnel").assertExists()
        compose.onNodeWithText("Through the local network (wlan0)").assertExists()
        compose.onNodeWithText("forced").assertExists()
        compose.onNodeWithText("NXDOMAIN").assertExists()
        compose.onNodeWithText("AAAA  2001:db8::1").assertExists()
        compose.onNodeWithText("No records of this type.").assertExists()
        compose.onAllNodesWithTag("path-label").assertCountEquals(2)

        compose.onNodeWithTag("copy-result").performClick()
        compose.onNodeWithText("Result copied").assertExists()
        assertEquals(
            "example.com. (AAAA)\n\nSystem DNS 10.8.0.1 · Through the VPN tunnel · NOERROR · 12.5 ms\nexample.com.\t300\tAAAA\t2001:db8::1\n\n" +
                "Tunnel DNS 10.8.0.1 · Through the local network (wlan0) · NXDOMAIN · 3.25 ms\nNo records of this type.",
            clipboard(),
        )
    }

    @Test fun dnsErrorHasDetails() {
        diag.dns = { throw AppError("no_tunnel_dns", "the VPN is not connected") }
        show("diagnostics")
        compose.onNodeWithTag("dns-target").performTextInput("example.com")
        choose("dns-resolver", "custom")
        compose.onNodeWithTag("dns-run").assertIsNotEnabled()
        compose.onNodeWithTag("dns-server").performTextInput("192.0.2.53")
        compose.onNodeWithTag("dns-run").performClick()
        compose.onNodeWithText("No tunnel DNS: the VPN isn’t connected or the server didn’t push DNS.").assertExists()
        compose.onNodeWithText("Details").performScrollTo().performClick()
        compose.onNodeWithText("the VPN is not connected").assertExists()
        assertEquals("192.0.2.53", diag.dnsRequests.single().server)
    }

    @Test fun pingFollowsRepliesAndStops() {
        diag.ping = {
            flow {
                emit(RunEvent.Started(RunInfo("host.example", "192.0.2.5", localForced)))
                emit(RunEvent.Reply(PingReply(1, ProbeStatus.REPLY, 10.0, 57, "192.0.2.5")))
                emit(RunEvent.Reply(PingReply(2, ProbeStatus.TIMEOUT)))
                emit(RunEvent.Reply(PingReply(3, ProbeStatus.REPLY, 30.0, 57, "192.0.2.5")))
                awaitCancellation()
            }
        }
        show("diagnostics")
        compose.onNodeWithTag("tool-ping").performClick()
        compose.onNodeWithTag("ping-target").performTextInput("host.example")
        compose.onNodeWithTag("ping-continuous").performClick()
        compose.onNodeWithTag("ping-count").assertIsNotEnabled()
        compose.onNodeWithTag("ping-interval").performTextReplacement("100")
        compose.onNodeWithTag("ping-run").assertIsNotEnabled()
        compose.onNodeWithTag("ping-interval").performTextReplacement("500")
        compose.onNodeWithTag("ping-size").performTextReplacement("1400")
        choose("ping-route", "local")
        compose.onNodeWithTag("ping-run").assertIsEnabled().performClick()

        compose.onNodeWithTag("ping-result").performScrollTo()
        compose.onNodeWithText("host.example (192.0.2.5)").assertExists()
        compose.onNodeWithText("Through the local network (wlan0)").assertExists()
        compose.onNodeWithTag("run-status").assert(hasText("Running…"))
        compose.onNodeWithText("3 / 2").assertExists()
        compose.onNodeWithText("33.3%").assertExists()
        compose.onNodeWithText("10.0 ms / 20.0 ms / 30.0 ms").assertExists()
        compose.onAllNodesWithTag("ping-reply").assertCountEquals(3)
        compose.onAllNodesWithTag("ping-reply")[1].assert(hasText("Timeout"))
        val req = diag.pingRequests.single()
        assertTrue(req.continuous)
        assertEquals(500, req.intervalMs)
        assertEquals(1400, req.size)
        assertEquals(Route.LOCAL, req.route)

        compose.onNodeWithTag("ping-stop").performScrollTo().performClick()
        compose.onNodeWithTag("run-status").assert(hasText("Stopped"))
        compose.onNodeWithTag("ping-run").assertExists()
        compose.onNodeWithTag("copy-result").performClick()
        assertEquals(
            "ping host.example (192.0.2.5) · Through the local network (wlan0) · Stopped\n" +
                "1\tReply\t192.0.2.5\t10.0 ms\tttl=57\n2\tTimeout\n3\tReply\t192.0.2.5\t30.0 ms\tttl=57\n" +
                "Sent 3, received 2, loss 33.3%, min / avg / max 10.0 ms / 20.0 ms / 30.0 ms",
            clipboard(),
        )
    }

    @Test fun traceShowsHopsAndTheResult() {
        diag.trace = {
            flowOf(
                RunEvent.Started(RunInfo("192.0.2.5", "192.0.2.5", tunnel)),
                RunEvent.Hop(TraceHop(1, "10.8.0.1", null, List(3) { TraceProbe(ProbeStatus.TTL_EXCEEDED, 5.0, "10.8.0.1") }, false)),
                RunEvent.Hop(TraceHop(2, null, null, List(3) { TraceProbe(ProbeStatus.TIMEOUT) }, false)),
                RunEvent.Hop(TraceHop(3, null, null, List(3) { TraceProbe(ProbeStatus.TTL_EXCEEDED, 8.0) }, false)),
                RunEvent.Hop(TraceHop(4, "192.0.2.5", null, List(3) { TraceProbe(ProbeStatus.REPLY, 120.0, "192.0.2.5") }, true)),
            )
        }
        show("diagnostics")
        compose.onNodeWithTag("tool-trace").performClick()
        compose.onNodeWithTag("trace-target").performTextInput("192.0.2.5")
        compose.onNodeWithTag("trace-run").performClick()
        compose.onNodeWithTag("trace-result").performScrollTo()
        compose.onNodeWithTag("trace-summary").assert(hasText("4 hops, reached"))
        compose.onNodeWithTag("run-status").assert(hasText("Done"))
        compose.onNodeWithText("Through the VPN tunnel").assertExists()
        compose.onAllNodesWithTag("trace-hop").assertCountEquals(4)
        compose.onNodeWithText("No reply").assertExists()
        compose.onNodeWithText("Address unknown").assertExists()
        // Reverse lookups are off unless asked for.
        val req = diag.traceRequests.single()
        assertEquals(false, req.resolveNames)
        assertEquals(30, req.maxHops)
        compose.onNodeWithTag("copy-result").performClick()
        assertEquals(
            "traceroute 192.0.2.5 (192.0.2.5) · Through the VPN tunnel · Done\n" +
                "1\t10.8.0.1\t5.00 ms  5.00 ms  5.00 ms\n2\tNo reply\t*  *  *\n3\tAddress unknown\t8.00 ms  8.00 ms  8.00 ms\n" +
                "4\t192.0.2.5\t120 ms  120 ms  120 ms\n4 hops, reached",
            clipboard(),
        )
    }

    @Test fun runErrorsBeforeStartStayOnTheForm() {
        diag.trace = { flow { throw AppError("dns_not_found", "missing.example does not resolve") } }
        show("diagnostics")
        compose.onNodeWithTag("tool-trace").performClick()
        compose.onNodeWithTag("trace-resolve").performClick()
        compose.onNodeWithTag("trace-hops").performTextReplacement("65")
        compose.onNodeWithTag("trace-run").assertIsNotEnabled()
        compose.onNodeWithTag("trace-hops").performTextReplacement("64")
        compose.onNodeWithTag("trace-target").performTextInput("missing.example")
        compose.onNodeWithTag("trace-run").performClick()
        compose.onNodeWithText("The domain doesn’t exist.").assertExists()
        compose.onNodeWithTag("trace-result").assertDoesNotExist()
        assertEquals(true, diag.traceRequests.single().resolveNames)
        assertEquals(64, diag.traceRequests.single().maxHops)
    }

    @Test fun logsFollowSearchAndCopy() {
        repeat(300) { logs.add("line $it") }
        show("logs")
        compose.onNodeWithTag("page-header").assertIsDisplayed().assert(hasContentDescription("Connection log"))
        compose.onNodeWithText("line 299").assertIsDisplayed()
        compose.onNodeWithTag("log-count").assert(hasText("Showing 300 of 300 lines · Following latest"))
        compose.onNodeWithTag("log-jump").assertDoesNotExist()

        // Scrolled up: new lines do not move the view until "Jump to latest".
        compose.onNodeWithTag("log-list").performScrollToIndex(0)
        compose.onNodeWithText("line 0").assertIsDisplayed()
        compose.onNodeWithTag("log-count").assert(hasText("Showing 300 of 300 lines · Paused"))
        logs.add("fresh line")
        compose.onNodeWithTag("log-count").assert(hasText("Showing 301 of 301 lines · Paused"))
        compose.onNodeWithText("line 0").assertIsDisplayed()
        compose.onNodeWithTag("log-jump").performClick()
        compose.onNodeWithText("fresh line").assertIsDisplayed()
        compose.onNodeWithTag("log-count").assert(hasText("Showing 301 of 301 lines · Following latest"))
        compose.onNodeWithTag("log-jump").assertDoesNotExist()
        logs.add("newest line")
        compose.onNodeWithText("newest line").assertIsDisplayed()

        compose.onNodeWithTag("log-search").performTextInput("LINE 42")
        compose.onAllNodesWithTag("log-line").assertCountEquals(1)
        compose.onNodeWithTag("log-count").assert(hasText("Showing 1 of 302 lines · Following latest"))
        compose.onNodeWithTag("log-search").performTextReplacement("zzz")
        compose.onNodeWithText("No matching lines").assertIsDisplayed()

        compose.onNodeWithTag("log-copy").performClick()
        compose.onNodeWithText("Copied the whole log").assertIsDisplayed()
        val copied = clipboard().lines()
        assertEquals(302, copied.size)
        assertTrue(copied[0], Regex("""\d\d:\d\d:\d\d line 0""").matches(copied[0]))
        assertTrue(copied.last().endsWith(" newest line"))
    }

    @Test fun emptyLog() {
        show("logs")
        compose.onNodeWithText("No connection log yet").assertIsDisplayed()
        compose.onNodeWithTag("log-copy").assertIsNotEnabled()
        compose.onNodeWithTag("log-jump").assertDoesNotExist()
    }

    @Test fun settingsRows() {
        show("settings")
        compose.onNodeWithText("Account").assertExists()
        compose.onNodeWithTag("always-on").performScrollTo().assert(hasText("Always-on VPN")).performClick()
        val started = shadowOf(ApplicationProvider.getApplicationContext<Application>()).nextStartedActivity
        assertEquals(Settings.ACTION_VPN_SETTINGS, started.action)
        compose.onNodeWithTag("language").performScrollTo().assert(hasText("English"))
        compose.onNodeWithText("FabricLink ${BuildConfig.VERSION_NAME}").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Version").assertIsDisplayed()
        compose.onNodeWithText("Check for updates").assertDoesNotExist()
    }

    @Test @Config(qualifiers = "+zh-rCN")
    fun chinese() {
        diag.dns = { compareResponse() }
        show("diagnostics")
        compose.onNodeWithTag("tab-diagnostics").assert(hasText("诊断"))
        compose.onNodeWithText("DNS 查询").assertIsDisplayed()
        compose.onNodeWithText("路由追踪").assertIsDisplayed()
        compose.onNodeWithText("域名或 IP").assertExists()
        compose.onNodeWithText("系统路由").assertExists()
        compose.onNodeWithTag("dns-target").performTextInput("example.com")
        compose.onNodeWithTag("dns-run").assert(hasText("运行")).performClick()
        compose.onNodeWithTag("dns-result").performScrollTo()
        compose.onNodeWithText("example.com.（AAAA）").assertExists()
        compose.onNodeWithText("经 VPN 隧道").assertExists()
        compose.onNodeWithText("经本地网络（wlan0）").assertExists()
        compose.onNodeWithText("已强制").assertExists()
        compose.onNodeWithText("没有该类型的记录。").assertExists()
        compose.onNodeWithText("复制结果").assertExists()

        compose.onNodeWithTag("tool-ping").performScrollTo().performClick()
        compose.onNodeWithText("次数", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("持续").assertExists()
        compose.onNodeWithTag("tool-trace").performClick()
        compose.onNodeWithText("最大跳数", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("反查主机名").assertExists()

        compose.onNodeWithTag("tab-logs").performClick()
        compose.onNodeWithTag("page-header").assertIsDisplayed().assert(hasContentDescription("连接日志"))
        compose.onNodeWithText("暂无连接日志").assertIsDisplayed()
        compose.onNodeWithText("复制全部").assertIsDisplayed()
        compose.onNodeWithTag("log-count").assert(hasText("显示 0 / 0 行 · 跟随最新"))

        compose.onNodeWithTag("tab-settings").performClick()
        compose.onNodeWithTag("always-on").performScrollTo().assert(hasText("始终开启的 VPN"))
        compose.onNodeWithText("语言").assertExists()
        compose.onNodeWithTag("language").assert(hasText("简体中文"))
        compose.onNodeWithText("关于").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("版本").performScrollTo().assertIsDisplayed()
    }

    @Test fun runningPingSurvivesSwitchingPages() {
        diag.ping = {
            flow {
                emit(RunEvent.Started(RunInfo("192.0.2.5", "192.0.2.5", tunnel)))
                emit(RunEvent.Reply(PingReply(1, ProbeStatus.REPLY, 1.0, 64, "192.0.2.5")))
                awaitCancellation()
            }
        }
        show("diagnostics")
        compose.onNodeWithTag("tool-ping").performClick()
        compose.onNodeWithTag("ping-target").performTextInput("192.0.2.5")
        compose.onNodeWithTag("ping-run").performClick()
        compose.onNodeWithTag("tab-logs").performClick()
        compose.onNodeWithTag("ping-result").assertDoesNotExist()
        compose.onNodeWithTag("tab-diagnostics").performClick()
        compose.onNodeWithTag("ping-result").performScrollTo()
        compose.onNodeWithTag("run-status").assert(hasText("Running…"))
        compose.onNodeWithTag("ping-target").assert(hasText("192.0.2.5"))
        compose.onNodeWithText("1 / 1").assertExists()
    }
}
