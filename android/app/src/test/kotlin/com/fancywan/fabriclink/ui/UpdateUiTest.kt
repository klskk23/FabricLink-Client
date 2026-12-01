package com.fancywan.fabriclink.ui

import android.app.Application
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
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
import com.fancywan.fabriclink.update.InstallPreparer
import com.fancywan.fabriclink.update.TestSigner
import com.fancywan.fabriclink.update.UpdateHttp
import com.fancywan.fabriclink.update.UpdateInfo
import com.fancywan.fabriclink.update.UpdateModel
import com.fancywan.fabriclink.update.UpdatePhase
import com.fancywan.fabriclink.update.UpdateState
import com.fancywan.fabriclink.update.Updater
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** Updates in Settings, its states over a fake model, and the real updater behind it. English unless noted. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, qualifiers = "w360dp-h740dp")
class UpdateUiTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val tmp = TemporaryFolder()

    private val ent = "Acme0001"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @After fun stop() = scope.cancel()

    private class FakeUpdates : UpdateModel {
        override val enabled = true
        override val currentVersion = "0.1.0"
        override val state = MutableStateFlow(UpdateState())
        var checks = 0
        var installs = 0
        override fun check() { checks++ }
        override fun install(prepare: InstallPreparer) { installs++ }
    }

    private val release = UpdateInfo("0.2.0", "FabricLink 0.2.0", null, "https://updates.example.com/FabricLink-0.2.0.apk", "sig")

    private fun show(updates: UpdateModel, tab: String = "settings") {
        val api = FakeApi().apply { profiles[ent] = Profiles(ent, listOf(apiNode("a", "Tokyo")), null) }
        val r = AppRepository(api, SettingsStore(File(tmp.root, "settings.json")), MemoryCredentials(), FakeTunnel(),
            "https://api.example.com", scope, Dispatchers.Unconfined)
        runBlocking {
            r.onboardEnterprise(ent)
            r.onboardCredentials("alice", "pw1")
        }
        compose.setContent { FabricLinkApp(r, VpnPreparer { true }, FakeDiagnostics(), LogBuffer(), updates, InstallPreparer { true }) }
        compose.onNodeWithTag("tab-$tab").performClick()
    }

    @Test fun checkShowsUpToDate() {
        val u = FakeUpdates()
        show(u)
        compose.onNodeWithText("Updates").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("update-current").assert(hasText("Current version")).assert(hasText("0.1.0"))
        compose.onNodeWithTag("update-latest").assertDoesNotExist()
        compose.onNodeWithTag("update-install").assertDoesNotExist()
        compose.onNodeWithTag("update-check").performScrollTo().assert(hasText("Check for updates")).performClick()
        assertEquals(1, u.checks)
        u.state.value = UpdateState(checking = true)
        compose.onNodeWithTag("update-check").assert(hasText("Checking…")).assertIsNotEnabled()
        u.state.value = UpdateState(upToDate = true)
        compose.onNodeWithTag("update-latest").assert(hasText("Latest version")).assert(hasText("0.1.0"))
        compose.onNodeWithText("Up to date").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("update-badge", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test fun availableUpdateDownloadsWithProgress() {
        val u = FakeUpdates()
        u.state.value = UpdateState(available = release)
        show(u, tab = "connection")
        compose.onNodeWithTag("update-badge", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("tab-settings").performClick()
        compose.onNodeWithTag("update-latest").performScrollTo().assert(hasText("0.2.0"))
        compose.onNodeWithTag("update-install").performScrollTo().assert(hasText("Download and install")).assertIsEnabled().performClick()
        assertEquals(1, u.installs)
        u.state.value = UpdateState(available = release, phase = UpdatePhase.DOWNLOADING)
        compose.onNodeWithText("Downloading…").assertExists()
        u.state.value = UpdateState(available = release, phase = UpdatePhase.DOWNLOADING, received = 1L shl 20, total = 4L shl 20)
        compose.onNodeWithTag("update-progress").assertExists()
        compose.onNodeWithText("1.00 MB / 4.00 MB (25%)").assertExists()
        compose.onNodeWithTag("update-install").assertIsNotEnabled()
        compose.onNodeWithTag("update-check").assertIsNotEnabled()
        u.state.value = UpdateState(available = release, phase = UpdatePhase.DOWNLOADING, received = 3L shl 20)
        compose.onNodeWithText("3.00 MB downloaded").assertExists()
        u.state.value = UpdateState(available = release, phase = UpdatePhase.VERIFYING)
        compose.onNodeWithText("Verifying…").assertExists()
        u.state.value = UpdateState(available = release, phase = UpdatePhase.INSTALLING)
        compose.onNodeWithText("Installing…").assertExists()
    }

    @Test fun errorsWithDetails() {
        val u = FakeUpdates()
        u.state.value = UpdateState(available = release, error = AppError("update_signature", "the update's signature is not valid"))
        show(u)
        compose.onNodeWithTag("update-status").performScrollTo()
        compose.onNodeWithText("The download failed verification", substring = true).assertExists()
        compose.onNodeWithText("Details").performClick()
        compose.onNodeWithTag("error-details").assert(hasText("the update's signature is not valid"))
        u.state.value = UpdateState(available = release, error = AppError("storage", "ENOSPC"))
        compose.onNodeWithText("Couldn’t save the update on this device", substring = true).assertExists()
        u.state.value = UpdateState(error = AppError("update_unavailable", "update manifest: HTTP 503"))
        compose.onNodeWithText("Couldn’t reach the update server", substring = true).assertExists()
        u.state.value = UpdateState(error = AppError("update_permission", "FabricLink may not install apps"))
        compose.onNodeWithText("FabricLink isn’t allowed to install apps.").assertExists()
    }

    @Test @Config(qualifiers = "+zh-rCN")
    fun chinese() {
        val u = FakeUpdates()
        u.state.value = UpdateState(available = release, phase = UpdatePhase.DOWNLOADING, received = 1L shl 20, total = 4L shl 20)
        show(u)
        compose.onNodeWithText("更新").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("update-current").assert(hasText("当前版本"))
        compose.onNodeWithTag("update-latest").assert(hasText("最新版本"))
        compose.onNodeWithText("1.00 MB / 4.00 MB（25%）").assertExists()
        compose.onNodeWithTag("update-install").assert(hasText("下载并安装"))
        compose.onNodeWithTag("update-check").assert(hasText("检查更新"))
        u.state.value = UpdateState(upToDate = true)
        compose.onNodeWithText("已是最新版本").assertExists()
        u.state.value = UpdateState(available = release, error = AppError("update_signature", "x"))
        compose.onNodeWithText("下载的更新未通过校验", substring = true).assertExists()
        compose.onNodeWithText("详情").assertExists()
    }

    @Test fun realUpdaterFromCheckToInstaller() {
        val key = TestSigner()
        val apk = ByteArray(300_000) { it.toByte() }
        val handed = mutableListOf<ByteArray>()
        val http = object : UpdateHttp() {
            override fun fetchManifest(url: String) =
                """{"version":"0.2.0","platforms":{"android-arm64":{"url":"https://updates.example.com/a.apk","signature":"${key.sign(apk)}"}}}"""
            override fun download(url: String, dest: File, progress: (Long, Long?) -> Unit, cancelled: () -> Boolean) {
                dest.writeBytes(apk)
                progress(apk.size.toLong(), apk.size.toLong())
            }
        }
        val u = Updater("https://updates.example.com/latest.json", key.publicKey, "0.1.0", "android-arm64",
            File(tmp.root, "updates"), File(tmp.root, "update.json"), { handed += it.readBytes() }, scope, Dispatchers.Unconfined, http)
        show(u)
        compose.onNodeWithTag("update-check").performScrollTo().performClick()
        compose.waitUntil(5000) { u.state.value.available != null }
        compose.onNodeWithTag("update-latest").performScrollTo().assert(hasText("0.2.0"))
        compose.onNodeWithTag("update-install").performScrollTo().performClick()
        compose.waitUntil(5000) { handed.isNotEmpty() }
        assertArrayEquals(apk, handed.single())
        compose.onNodeWithText("Installing…").assertExists()
    }
}
