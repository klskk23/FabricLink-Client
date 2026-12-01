package com.fancywan.fabriclink.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.fancywan.fabriclink.R
import com.fancywan.fabriclink.update.InstallPreparer
import com.fancywan.fabriclink.update.UpdateModel
import com.fancywan.fabriclink.update.UpdatePhase

/** Current and latest version, the check, the download with its progress, and errors. */
@Composable
internal fun UpdateSection(updates: UpdateModel, installs: InstallPreparer) {
    val s by updates.state.collectAsState()
    InfoRow(stringResource(R.string.update_current), updates.currentVersion, Modifier.testTag("update-current"))
    val latest = s.available?.version ?: if (s.upToDate) updates.currentVersion else null
    if (latest != null) {
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        InfoRow(stringResource(R.string.update_latest), latest, Modifier.testTag("update-latest"))
    }
    val error = s.error?.takeIf { s.phase == UpdatePhase.IDLE }
    val upToDate = s.phase == UpdatePhase.IDLE && error == null && s.available == null && s.upToDate && !s.checking
    if (s.phase != UpdatePhase.IDLE || error != null || upToDate) Column(
        Modifier.fillMaxWidth().padding(vertical = 4.dp).semantics { liveRegion = LiveRegionMode.Polite }.testTag("update-status"),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        val status = MaterialTheme.typography.bodyMedium
        when (s.phase) {
            UpdatePhase.DOWNLOADING -> {
                val total = s.total
                if (total != null && total > 0) {
                    val percent = (s.received * 100 / total).toInt().coerceIn(0, 100)
                    LinearProgressIndicator(progress = { percent / 100f }, modifier = Modifier.fillMaxWidth().testTag("update-progress"))
                    Text(stringResource(R.string.update_progress, formatBytes(s.received), formatBytes(total), percent), style = status)
                } else {
                    LinearProgressIndicator(Modifier.fillMaxWidth().testTag("update-progress"))
                    Text(
                        if (s.received > 0) stringResource(R.string.update_progress_unknown, formatBytes(s.received))
                        else stringResource(R.string.update_downloading),
                        style = status,
                    )
                }
            }
            UpdatePhase.VERIFYING -> Text(stringResource(R.string.update_verifying), style = status)
            UpdatePhase.INSTALLING -> Text(stringResource(R.string.update_installing), style = status)
            UpdatePhase.IDLE -> if (error != null) {
                // "storage" here means the download couldn't be saved, not the settings.
                ErrorText(error.ui().let { if (it.code == "storage") it.copy(code = "update_storage") else it })
            } else {
                Text(stringResource(R.string.update_up_to_date), style = status)
            }
        }
    }
    Spacer(Modifier.padding(2.dp))
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
        OutlinedButton(onClick = { updates.check() }, enabled = !s.busy, modifier = Modifier.testTag("update-check")) {
            Text(stringResource(if (s.checking) R.string.update_checking else R.string.update_check))
        }
        if (s.available != null) {
            BusyButton(
                label = stringResource(R.string.update_install),
                busy = s.phase != UpdatePhase.IDLE,
                enabled = !s.checking,
                onClick = { updates.install(installs) },
                modifier = Modifier.testTag("update-install"),
            )
        }
    }
}
