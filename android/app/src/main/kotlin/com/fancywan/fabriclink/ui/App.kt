package com.fancywan.fabriclink.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.fancywan.fabriclink.BuildConfig
import com.fancywan.fabriclink.R
import com.fancywan.fabriclink.diag.Diagnostics
import com.fancywan.fabriclink.state.AppModel
import com.fancywan.fabriclink.tunnel.LogBuffer
import com.fancywan.fabriclink.update.InstallPreparer
import com.fancywan.fabriclink.update.NoUpdates
import com.fancywan.fabriclink.update.UpdateModel

/** The VPN consent (and, on first use, the notification permission); true when connecting may go ahead. */
fun interface VpnPreparer {
    suspend fun prepare(): Boolean
}

private enum class Tab(@StringRes val label: Int, val icon: () -> ImageVector) {
    Connection(R.string.nav_connection, { FabricIcons.Shield }),
    Diagnostics(R.string.nav_diagnostics, { Icons.Filled.Build }),
    Logs(R.string.nav_logs, { Icons.AutoMirrored.Filled.List }),
    Settings(R.string.nav_settings, { Icons.Filled.Settings }),
}

/** Onboarding until an account is saved, then the pages behind a bottom navigation. */
@Composable
fun FabricLinkApp(
    model: AppModel,
    vpn: VpnPreparer,
    diagnostics: Diagnostics,
    logs: LogBuffer,
    updates: UpdateModel = NoUpdates(BuildConfig.VERSION_NAME),
    installs: InstallPreparer = InstallPreparer { true },
) {
    val state by model.state.collectAsState()
    FabricTheme {
        Surface(color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxSize()) {
            if (!state.onboarded) OnboardingScreen(model) else MainScreen(model, vpn, diagnostics, logs, updates, installs)
        }
    }
}

@Composable
private fun MainScreen(
    model: AppModel,
    vpn: VpnPreparer,
    diagnostics: Diagnostics,
    logs: LogBuffer,
    updates: UpdateModel,
    installs: InstallPreparer,
) {
    val update by updates.state.collectAsState()
    var tab by rememberSaveable { mutableIntStateOf(0) }
    // Kept while the main screen is shown, so a running test survives switching pages.
    val scope = rememberCoroutineScope()
    val diag = remember(diagnostics) { DiagnosticsState(diagnostics, scope) }
    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        bottomBar = {
            NavigationBar {
                Tab.entries.forEachIndexed { i, t ->
                    NavigationBarItem(
                        selected = tab == i,
                        onClick = { tab = i },
                        icon = {
                            if (t == Tab.Settings && updates.enabled && update.available != null) {
                                BadgedBox(badge = { Badge(Modifier.testTag("update-badge")) }) { Icon(t.icon(), contentDescription = null) }
                            } else {
                                Icon(t.icon(), contentDescription = null)
                            }
                        },
                        label = { Text(stringResource(t.label)) },
                        modifier = Modifier.testTag("tab-${t.name.lowercase()}"),
                    )
                }
            }
        },
    ) { padding ->
        val m = Modifier.padding(padding)
        when (Tab.entries[tab]) {
            Tab.Connection -> ConnectionScreen(model, vpn, m)
            Tab.Diagnostics -> DiagnosticsScreen(diag, m)
            Tab.Logs -> LogsScreen(logs, m)
            Tab.Settings -> SettingsScreen(model, m, updates, installs)
        }
    }
}

/** A scrolling page under the brand header; [title] is what accessibility services read for the header. */
@Composable
fun Page(@StringRes title: Int, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        BrandHeader(title)
        content()
    }
}

/** The app icon and name at the top of a page, announced as the page's heading [title]. */
@Composable
fun BrandHeader(@StringRes title: Int, modifier: Modifier = Modifier) {
    val name = stringResource(title)
    Row(
        modifier.padding(vertical = 4.dp).testTag("page-header").clearAndSetSemantics { heading(); contentDescription = name },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        BrandTile(32.dp)
        Text(
            stringResource(R.string.app_name),
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

/** The app icon: the white glyph on the brand tile, as in branding/icon.svg (same colour in dark theme). */
@Composable
fun BrandTile(size: Dp, modifier: Modifier = Modifier) {
    Box(modifier.size(size).background(colorResource(R.color.brand), RoundedCornerShape(percent = 22)), contentAlignment = Alignment.Center) {
        Icon(painterResource(R.drawable.ic_glyph), contentDescription = null, tint = Color.White, modifier = Modifier.size(size * 200 / 240))
    }
}
