package com.fancywan.fabriclink.ui

import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fancywan.fabriclink.R
import com.fancywan.fabriclink.api.AppError
import com.fancywan.fabriclink.state.AppModel
import com.fancywan.fabriclink.state.AppState
import com.fancywan.fabriclink.tunnel.TunnelState
import com.fancywan.fabriclink.tunnel.TunnelStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun ConnectionScreen(model: AppModel, vpn: VpnPreparer, modifier: Modifier = Modifier) {
    val state by model.state.collectAsState()
    val st = state.status
    Page(R.string.nav_connection, modifier) {
        StatusCard(model, vpn, state)
        if (st.state == TunnelState.CONNECTED || st.state == TunnelState.RECONNECTING) TrafficCard(model, st)
        NodeList(model, state)
    }
}

private fun TunnelState.active() = this == TunnelState.CONNECTED || this == TunnelState.RECONNECTING

/** Ticks every [periodMs] while composed. */
@Composable
private fun rememberNow(periodMs: Long): Long = produceState(System.currentTimeMillis(), periodMs) {
    while (true) {
        value = System.currentTimeMillis()
        delay(periodMs)
    }
}.value

@Composable
private fun StatusCard(model: AppModel, vpn: VpnPreparer, state: AppState) {
    val scope = rememberCoroutineScope()
    val st = state.status
    val selected = state.selected
    val connectable = selected != null && !selected.offline
    var pending by remember { mutableStateOf(false) }
    var actionError by remember { mutableStateOf<UiError?>(null) }
    var askPassword by remember { mutableStateOf(false) }
    // Another device of the account is on the node: (node id, device name).
    var conflict by remember { mutableStateOf<Pair<String?, String>?>(null) }

    // A new state replaces the error of the last action.
    LaunchedEffect(st.state) {
        actionError = null
        if (st.state != TunnelState.FAILED) askPassword = false
    }

    fun act(action: suspend () -> Unit) = scope.launch {
        pending = true
        actionError = null
        try {
            action()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            actionError = e.ui()
        } finally {
            pending = false
        }
    }

    suspend fun connectNow(id: String?, force: Boolean = false) {
        if (!vpn.prepare()) throw AppError("vpn_permission", "the VPN permission was not granted")
        try {
            model.connect(id, force)
        } catch (e: AppError) {
            if (e.code != "in_use_elsewhere") throw e
            conflict = id to e.detail.orEmpty()
        }
    }

    conflict?.let { (id, device) ->
        AlertDialog(
            onDismissRequest = { conflict = null },
            modifier = Modifier.testTag("conflict-dialog"),
            title = { Text(stringResource(R.string.conflict_title, device.ifEmpty { stringResource(R.string.conflict_other_device) })) },
            confirmButton = {
                TextButton(onClick = {
                    conflict = null
                    act { connectNow(id, force = true) }
                }, modifier = Modifier.testTag("connect-anyway")) { Text(stringResource(R.string.conflict_connect_anyway)) }
            },
            dismissButton = { TextButton(onClick = { conflict = null }) { Text(stringResource(R.string.common_cancel)) } },
        )
    }

    val extra = LocalExtraColors.current
    val colors = MaterialTheme.colorScheme
    val failure = if (st.state == TunnelState.FAILED) st.error else null
    val needsPassword = failure?.code == "auth_failed" || actionError?.code == "no_credentials" || actionError?.code == "auth_failed"
    val busyState = st.state == TunnelState.CONNECTING || st.state == TunnelState.RECONNECTING || st.state == TunnelState.DISCONNECTING

    val (title, tone) = when (st.state) {
        TunnelState.IDLE -> R.string.status_idle to (colors.surfaceContainerHighest to colors.onSurfaceVariant)
        TunnelState.CONNECTING -> R.string.status_connecting to (extra.warningContainer to extra.onWarningContainer)
        TunnelState.CONNECTED -> R.string.status_connected to (extra.successContainer to extra.onSuccessContainer)
        TunnelState.RECONNECTING -> R.string.status_reconnecting to (extra.warningContainer to extra.onWarningContainer)
        TunnelState.DISCONNECTING -> R.string.status_disconnecting to (extra.warningContainer to extra.onWarningContainer)
        TunnelState.FAILED -> R.string.status_failed to (colors.errorContainer to colors.onErrorContainer)
    }
    val icon: ImageVector = when (st.state) {
        TunnelState.CONNECTED -> FabricIcons.Shield
        TunnelState.FAILED -> Icons.Filled.Warning
        else -> FabricIcons.ShieldOff
    }
    val subtitle = when {
        st.state == TunnelState.IDLE -> selected?.name ?: stringResource(R.string.home_none_selected)
        else -> st.node?.name ?: selected?.name ?: ""
    }

    SectionCard(Modifier.testTag("status-card")) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Surface(shape = RoundedCornerShape(16.dp), color = tone.first, contentColor = tone.second, modifier = Modifier.size(52.dp)) {
                Box(contentAlignment = Alignment.Center) {
                    if (busyState) CircularProgressIndicator(Modifier.size(26.dp), color = tone.second, strokeWidth = 3.dp)
                    else Icon(icon, contentDescription = null, modifier = Modifier.size(28.dp))
                }
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }) {
                Text(
                    stringResource(title),
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("status-title"),
                )
                if (subtitle.isNotEmpty()) {
                    Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (st.state == TunnelState.RECONNECTING) {
                    val parts = listOfNotNull(
                        st.attempt.takeIf { it > 0 }?.let { stringResource(R.string.status_attempt, it) },
                        st.error?.let { describeError(it.ui()) },
                    )
                    if (parts.isNotEmpty()) {
                        Text(parts.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    }
                }
            }
        }

        if (failure != null) ErrorText(failure.ui(), Modifier.testTag("failure"))

        PrimaryButton(st.state, pending, connectable, onConnect = { act { connectNow(null) } }, onDisconnect = { act { model.disconnect() } })

        if (st.state.active()) {
            val now = rememberNow(1000)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Detail(stringResource(R.string.home_duration), st.connectedAt?.let { formatDuration((now - it) / 1000) } ?: "–", Modifier.weight(1f))
                Detail(stringResource(R.string.home_tunnel_ip), st.tunnelIp ?: "–", Modifier.weight(1f).testTag("tunnel-ip"))
            }
        }

        ErrorText(actionError, Modifier.testTag("action-error"))

        val canSwitch = st.state.active() && connectable && selected != null && st.node != null && selected.id != st.node.id
        if (canSwitch || (needsPassword && !askPassword)) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (canSwitch && selected != null) {
                    OutlinedButton(onClick = { act { connectNow(selected.id) } }, enabled = !pending) {
                        Text(stringResource(R.string.home_switch_to, selected.name))
                    }
                }
                if (needsPassword && !askPassword) {
                    FilledTonalButton(onClick = { askPassword = true }, modifier = Modifier.testTag("reenter-password")) {
                        Text(stringResource(R.string.home_reenter_password))
                    }
                }
            }
        }
        if (needsPassword && askPassword) {
            PasswordRetry(
                username = state.username.orEmpty(),
                onCancel = { askPassword = false },
                onRetry = { password ->
                    model.updatePassword(password)
                    askPassword = false
                    val last = st.node?.id?.takeIf { id -> state.nodes.any { it.id == id && !it.offline } }
                    act { connectNow(last) }
                },
            )
        }
    }
}

@Composable
private fun PrimaryButton(state: TunnelState, pending: Boolean, connectable: Boolean, onConnect: () -> Unit, onDisconnect: () -> Unit) {
    val m = Modifier.fillMaxWidth().testTag("primary-action")
    when (state) {
        TunnelState.IDLE -> Button(onConnect, m, enabled = connectable && !pending) { Text(stringResource(R.string.home_connect)) }
        TunnelState.FAILED -> Button(onConnect, m, enabled = connectable && !pending) { Text(stringResource(R.string.home_retry)) }
        TunnelState.CONNECTING -> OutlinedButton(onDisconnect, m, enabled = !pending) { Text(stringResource(R.string.home_cancel)) }
        TunnelState.CONNECTED, TunnelState.RECONNECTING ->
            FilledTonalButton(onDisconnect, m, enabled = !pending) { Text(stringResource(R.string.home_disconnect)) }
        TunnelState.DISCONNECTING -> FilledTonalButton({}, m, enabled = false) { Text(stringResource(R.string.home_disconnect)) }
    }
}

@Composable
private fun Detail(label: String, value: String, modifier: Modifier = Modifier) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(12.dp), modifier = modifier) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, style = MaterialTheme.typography.bodyLarge, fontFamily = FontFamily.Monospace, maxLines = 1)
        }
    }
}

@Composable
private fun PasswordRetry(username: String, onRetry: suspend (String) -> Unit, onCancel: () -> Unit) {
    val scope = rememberCoroutineScope()
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<UiError?>(null) }
    fun submit() {
        if (busy || password.isEmpty()) return
        scope.launch {
            busy = true
            error = null
            try {
                onRetry(password)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.ui()
            } finally {
                busy = false
            }
        }
    }
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(12.dp)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            PasswordField(
                value = password,
                onValueChange = { password = it },
                label = stringResource(R.string.home_password_prompt, username),
                enabled = !busy,
                isError = error != null,
                onDone = { submit() },
                modifier = Modifier.fillMaxWidth().testTag("retry-password"),
            )
            ErrorText(error)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onCancel, enabled = !busy) { Text(stringResource(R.string.common_cancel)) }
                BusyButton(
                    label = stringResource(if (busy) R.string.home_saving else R.string.home_save_retry),
                    busy = busy,
                    enabled = password.isNotEmpty(),
                    onClick = { submit() },
                )
            }
        }
    }
}

@Composable
private fun TrafficCard(model: AppModel, st: TunnelStatus) {
    val samples by model.samples.collectAsState()
    val extra = LocalExtraColors.current
    SectionCard(Modifier.testTag("traffic")) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            RateTile(stringResource(R.string.traffic_down), Icons.Filled.KeyboardArrowDown, extra.chartDown, st.rxRate, st.rxBytes, Modifier.weight(1f).testTag("rate-down"))
            RateTile(stringResource(R.string.traffic_up), Icons.Filled.KeyboardArrowUp, extra.chartUp, st.txRate, st.txBytes, Modifier.weight(1f).testTag("rate-up"))
        }
        RateChart(samples)
    }
}

@Composable
private fun RateTile(label: String, icon: ImageVector, color: Color, rate: Long, total: Long, modifier: Modifier) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(12.dp), modifier = modifier) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, contentDescription = null, tint = color, modifier = Modifier.size(22.dp))
            Spacer(Modifier.width(6.dp))
            Column {
                Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(formatRate(rate), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1)
                Text(
                    stringResource(R.string.traffic_total, formatBytes(total)),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun NodeList(model: AppModel, state: AppState) {
    val scope = rememberCoroutineScope()
    var selectError by remember { mutableStateOf<UiError?>(null) }
    val now = rememberNow(30_000)
    val live = state.nodes.count { !it.offline }
    val st = state.status
    val current = st.node?.id?.takeIf { st.state != TunnelState.IDLE && st.state != TunnelState.FAILED }

    val updated = when {
        state.refreshing -> stringResource(R.string.servers_refreshing)
        state.lastRefresh == null -> stringResource(R.string.servers_never)
        now - state.lastRefresh * 1000 < DateUtils.MINUTE_IN_MILLIS -> stringResource(R.string.servers_updated_now)
        else -> stringResource(
            R.string.servers_updated_at,
            DateUtils.getRelativeTimeSpanString(state.lastRefresh * 1000, now, DateUtils.MINUTE_IN_MILLIS).toString(),
        )
    }

    SectionCard(Modifier.testTag("nodes")) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.servers_title), style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.width(8.dp))
            Text(
                pluralStringResource(R.plurals.servers_count, live, live),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.weight(1f))
            Text(
                updated,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("refresh-time"),
            )
            IconButton(onClick = { scope.launch { runCatching { model.refresh() } } }, enabled = !state.refreshing) {
                if (state.refreshing) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                else Icon(Icons.Filled.Refresh, contentDescription = stringResource(R.string.servers_refresh))
            }
        }
        ErrorText(state.refreshError?.ui(), Modifier.testTag("refresh-error"), prefix = { stringResource(R.string.servers_refresh_failed, it) })
        ErrorText(selectError)
        if (state.nodes.isEmpty()) {
            Text(stringResource(R.string.servers_empty), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            Column(Modifier.selectableGroup()) {
                for (n in state.nodes) {
                    val checked = n.id == state.selectedNode
                    Surface(
                        color = if (checked) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .selectable(
                                    selected = checked,
                                    enabled = !n.offline,
                                    role = Role.RadioButton,
                                    onClick = {
                                        selectError = null
                                        scope.launch {
                                            try {
                                                model.selectNode(n.id)
                                            } catch (e: AppError) {
                                                selectError = e.ui()
                                            }
                                        }
                                    },
                                )
                                .padding(horizontal = 4.dp, vertical = 2.dp)
                                .testTag("node-${n.id}"),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = checked, onClick = null, enabled = !n.offline, modifier = Modifier.padding(12.dp))
                            Text(
                                n.name,
                                style = MaterialTheme.typography.bodyLarge,
                                textDecoration = if (n.offline) TextDecoration.LineThrough else null,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f).then(if (n.offline) Modifier.alpha(0.6f) else Modifier),
                            )
                            if (current == n.id) Badge(stringResource(R.string.servers_current), LocalExtraColors.current.successContainer, LocalExtraColors.current.onSuccessContainer)
                            if (n.offline) Badge(stringResource(R.string.servers_removed), MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.onErrorContainer)
                            Spacer(Modifier.width(8.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Badge(text: String, container: Color, content: Color) {
    Surface(color = container, contentColor = content, shape = RoundedCornerShape(8.dp), modifier = Modifier.padding(start = 6.dp)) {
        Text(text, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp))
    }
}
