package com.fancywan.fabriclink.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.foundation.BorderStroke
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fancywan.fabriclink.BuildConfig
import com.fancywan.fabriclink.R
import com.fancywan.fabriclink.state.AppModel
import com.fancywan.fabriclink.tunnel.TunnelState
import com.fancywan.fabriclink.update.InstallPreparer
import com.fancywan.fabriclink.update.NoUpdates
import com.fancywan.fabriclink.update.UpdateModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Account, connection (always-on in the system VPN settings), language, version and updates. */
@Composable
fun SettingsScreen(
    model: AppModel,
    modifier: Modifier = Modifier,
    updates: UpdateModel = NoUpdates(BuildConfig.VERSION_NAME),
    installs: InstallPreparer = InstallPreparer { true },
) {
    val state by model.state.collectAsState()
    var switching by remember { mutableStateOf(false) }
    var signingOut by remember { mutableStateOf(false) }
    val live = state.nodes.count { !it.offline }
    val context = LocalContext.current

    Page(R.string.nav_settings, modifier) {
        Card(
            Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        ) {
            Column(Modifier.padding(16.dp)) {
                Text(stringResource(R.string.settings_account), style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.padding(4.dp))
                InfoRow(stringResource(R.string.settings_enterprise), "${state.enterprise.orEmpty()} · ${pluralStringResource(R.plurals.servers_count, live, live)}")
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                InfoRow(stringResource(R.string.settings_username), state.username.orEmpty())
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Spacer(Modifier.padding(4.dp))
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                    OutlinedButton(onClick = { switching = true }, modifier = Modifier.testTag("switch-account")) {
                        Text(stringResource(R.string.settings_switch_account))
                    }
                    OutlinedButton(
                        onClick = { signingOut = true },
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error),
                        modifier = Modifier.testTag("sign-out"),
                    ) {
                        Text(stringResource(R.string.settings_sign_out))
                    }
                }
            }
        }
        SettingsCard(R.string.settings_connection) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable(role = Role.Button) { openVpnSettings(context) }
                    .padding(vertical = 10.dp)
                    .testTag("always-on"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(R.string.settings_always_on), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        SettingsCard(R.string.settings_language) {
            Text(
                stringResource(R.string.settings_language_value),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(vertical = 6.dp).testTag("language"),
            )
        }
        SettingsCard(R.string.settings_about) {
            InfoRow(stringResource(R.string.settings_version), "FabricLink ${BuildConfig.VERSION_NAME}", Modifier.testTag("version"))
        }
        if (updates.enabled) SettingsCard(R.string.settings_updates) { UpdateSection(updates, installs) }
    }
    if (switching) SwitchAccountDialog(model, state.username.orEmpty(), onClose = { switching = false })
    if (signingOut) SignOutDialog(model, onClose = { signingOut = false })
}

@Composable
private fun SettingsCard(@StringRes title: Int, content: @Composable () -> Unit) {
    Card(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(Modifier.padding(16.dp)) {
            Text(stringResource(title), style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.padding(2.dp))
            content()
        }
    }
}

/** The system VPN settings, where always-on VPN is turned on (the general settings if there are none). */
private fun openVpnSettings(context: Context) {
    try {
        context.startActivity(Intent(android.provider.Settings.ACTION_VPN_SETTINGS))
    } catch (e: ActivityNotFoundException) {
        runCatching { context.startActivity(Intent(android.provider.Settings.ACTION_SETTINGS)) }
    }
}

@Composable
internal fun InfoRow(label: String, value: String, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().semantics(mergeDescendants = true) {}.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(16.dp))
        Spacer(Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Runs [action] with a busy flag and keeps its error. */
private class Action {
    var busy by mutableStateOf(false)
    var error by mutableStateOf<UiError?>(null)

    suspend fun run(action: suspend () -> Unit): Boolean {
        busy = true
        error = null
        return try {
            action()
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.ui()
            false
        } finally {
            busy = false
        }
    }
}

@Composable
private fun SwitchAccountDialog(model: AppModel, current: String, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    val action = remember { Action() }
    var username by remember { mutableStateOf(current) }
    var password by remember { mutableStateOf("") }
    val st = model.state.collectAsState().value.status.state
    val reconnect = st == TunnelState.CONNECTING || st == TunnelState.CONNECTED || st == TunnelState.RECONNECTING
    fun save() {
        if (action.busy || username.isBlank() || password.isEmpty()) return
        scope.launch { if (action.run { model.switchAccount(username.trim(), password) }) onClose() }
    }
    AlertDialog(
        onDismissRequest = { if (!action.busy) onClose() },
        title = { Text(stringResource(R.string.settings_switch_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = username,
                    onValueChange = { username = it },
                    label = { Text(stringResource(R.string.username)) },
                    singleLine = true,
                    enabled = !action.busy,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    modifier = Modifier.fillMaxWidth().testTag("switch-username"),
                )
                PasswordField(
                    value = password,
                    onValueChange = { password = it },
                    label = stringResource(R.string.password),
                    enabled = !action.busy,
                    onDone = { save() },
                    modifier = Modifier.fillMaxWidth().testTag("switch-password"),
                )
                ErrorText(action.error)
            }
        },
        confirmButton = {
            BusyButton(
                label = stringResource(
                    when {
                        action.busy -> R.string.settings_switching
                        reconnect -> R.string.settings_switch_save_reconnect
                        else -> R.string.settings_switch_save
                    },
                ),
                busy = action.busy,
                enabled = username.isNotBlank() && password.isNotEmpty(),
                onClick = { save() },
                modifier = Modifier.testTag("switch-confirm"),
            )
        },
        dismissButton = { TextButton(onClick = onClose, enabled = !action.busy) { Text(stringResource(R.string.common_cancel)) } },
    )
}

@Composable
private fun SignOutDialog(model: AppModel, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    val action = remember { Action() }
    AlertDialog(
        onDismissRequest = { if (!action.busy) onClose() },
        title = { Text(stringResource(R.string.settings_sign_out_title)) },
        text = action.error?.let { e -> { ErrorText(e) } },
        confirmButton = {
            TextButton(
                onClick = { scope.launch { if (action.run { model.logout() }) onClose() } },
                enabled = !action.busy,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                modifier = Modifier.testTag("sign-out-confirm"),
            ) {
                Text(stringResource(if (action.busy) R.string.settings_signing_out else R.string.settings_sign_out_confirm))
            }
        },
        dismissButton = { TextButton(onClick = onClose, enabled = !action.busy) { Text(stringResource(R.string.common_cancel)) } },
    )
}
