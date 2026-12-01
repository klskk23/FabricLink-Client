package com.fancywan.fabriclink.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.fancywan.fabriclink.R
import com.fancywan.fabriclink.state.AppModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Two steps: the enterprise code, then the VPN username and password. */
@Composable
fun OnboardingScreen(model: AppModel) {
    val scope = rememberCoroutineScope()
    var step by rememberSaveable { mutableIntStateOf(1) }
    var code by rememberSaveable { mutableStateOf("") }
    var count by rememberSaveable { mutableIntStateOf(0) }
    var username by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<UiError?>(null) }

    fun act(action: suspend () -> Unit) = scope.launch {
        busy = true
        error = null
        try {
            action()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.ui()
        } finally {
            busy = false
        }
    }

    fun submitEnterprise() {
        if (busy || code.isBlank()) return
        act {
            count = model.onboardEnterprise(code.trim())
            code = code.trim()
            step = 2
        }
    }
    fun submitCredentials() {
        if (busy || username.isBlank() || password.isEmpty()) return
        act { model.onboardCredentials(username.trim(), password) }
    }

    Box(
        Modifier.fillMaxSize().safeDrawingPadding().imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.widthIn(max = 420.dp).fillMaxWidth(),
        ) {
            Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Column {
                    Text(stringResource(R.string.onboarding_welcome), style = MaterialTheme.typography.titleMedium)
                    Text(
                        stringResource(R.string.onboarding_step, step, 2),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (step == 1) {
                    Text(stringResource(R.string.onboarding_enterprise_title), style = MaterialTheme.typography.headlineSmall)
                    OutlinedTextField(
                        value = code,
                        onValueChange = { code = it },
                        label = { Text(stringResource(R.string.onboarding_enterprise)) },
                        singleLine = true,
                        enabled = !busy,
                        isError = error != null,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                        keyboardActions = KeyboardActions(onNext = { submitEnterprise() }),
                        modifier = Modifier.fillMaxWidth().testTag("enterprise"),
                    )
                    ErrorText(error)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        BusyButton(
                            label = stringResource(if (busy) R.string.onboarding_checking else R.string.onboarding_next),
                            busy = busy,
                            enabled = code.isNotBlank(),
                            onClick = { submitEnterprise() },
                        )
                    }
                } else {
                    Text(stringResource(R.string.onboarding_account_title), style = MaterialTheme.typography.headlineSmall)
                    AssistChip(
                        onClick = {},
                        label = { Text(pluralStringResource(R.plurals.onboarding_summary, count, code, count)) },
                        modifier = Modifier.testTag("enterprise-summary"),
                    )
                    OutlinedTextField(
                        value = username,
                        onValueChange = { username = it },
                        label = { Text(stringResource(R.string.username)) },
                        singleLine = true,
                        enabled = !busy,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                        modifier = Modifier.fillMaxWidth().testTag("username"),
                    )
                    PasswordField(
                        value = password,
                        onValueChange = { password = it },
                        label = stringResource(R.string.password),
                        enabled = !busy,
                        onDone = { submitCredentials() },
                        modifier = Modifier.fillMaxWidth().testTag("password"),
                    )
                    ErrorText(error)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        TextButton(
                            onClick = {
                                step = 1
                                error = null
                                password = ""
                            },
                            enabled = !busy,
                        ) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.size(8.dp))
                            Text(stringResource(R.string.common_back))
                        }
                        Spacer(Modifier.weight(1f))
                        BusyButton(
                            label = stringResource(if (busy) R.string.onboarding_saving else R.string.onboarding_finish),
                            busy = busy,
                            enabled = username.isNotBlank() && password.isNotEmpty(),
                            onClick = { submitCredentials() },
                        )
                    }
                }
            }
        }
    }
}

/** A filled button that shows a spinner while [busy]. */
@Composable
fun BusyButton(label: String, busy: Boolean, enabled: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Button(onClick = onClick, enabled = enabled && !busy, modifier = modifier) {
        if (busy) {
            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            Spacer(Modifier.size(8.dp))
        }
        Text(label)
    }
}
