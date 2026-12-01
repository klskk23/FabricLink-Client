package com.fancywan.fabriclink.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.fancywan.fabriclink.R
import com.fancywan.fabriclink.api.AppError
import com.fancywan.fabriclink.tunnel.TunnelError

/** An error as the UI shows it: a code for the localised sentence and the technical [message] behind "Details". */
data class UiError(val code: String, val message: String, val retryAfterSeconds: Long? = null)

fun AppError.ui() = UiError(code, message, retryAfterSeconds)
fun TunnelError.ui() = UiError(code, message)
fun Throwable.ui(): UiError = when (this) {
    is AppError -> ui()
    else -> UiError("internal", toString())
}

/** A localised sentence for [e]. */
@Composable
fun describeError(e: UiError): String = when (e.code) {
    "source_blocked" -> e.retryAfterSeconds?.let {
        stringResource(R.string.err_source_blocked, maxOf(1L, (it + 59) / 60))
    } ?: stringResource(R.string.err_source_blocked_later)
    "profile_rejected" -> stringResource(R.string.err_profile_rejected, rejectedDirective(e.message))
    else -> errorString(e.code)?.let { stringResource(it) }
        ?: stringResource(R.string.err_unknown, e.message.ifEmpty { e.code })
}

private fun errorString(code: String): Int? = when (code) {
    "enterprise_not_found" -> R.string.err_enterprise_not_found
    "tls_untrusted" -> R.string.err_tls_untrusted
    "network_timeout" -> R.string.err_network_timeout
    "network_unreachable" -> R.string.err_network_unreachable
    "invalid_server" -> R.string.err_invalid_server
    "invalid_response" -> R.string.err_invalid_response
    "server_error" -> R.string.err_server_error
    "not_onboarded" -> R.string.err_not_onboarded
    "no_node" -> R.string.err_no_node
    "node_offline" -> R.string.err_node_offline
    "no_credentials" -> R.string.err_no_credentials
    "keychain" -> R.string.err_keychain
    "storage" -> R.string.err_storage
    "invalid_enterprise" -> R.string.err_invalid_enterprise
    "invalid_credentials" -> R.string.err_invalid_credentials
    "auth_failed" -> R.string.err_auth_failed
    "unsupported_auth" -> R.string.err_unsupported_auth
    "openvpn_options" -> R.string.err_openvpn_options
    "openvpn_error" -> R.string.err_openvpn_error
    "connection_lost" -> R.string.err_connection_lost
    "not_connected" -> R.string.err_not_connected
    "invalid_request" -> R.string.err_invalid_request
    "vpn_permission" -> R.string.err_vpn_permission
    "internal" -> R.string.err_internal
    else -> null
}

/** A localised error with a "Details" toggle that reveals the technical message. */
@Composable
fun ErrorText(error: UiError?, modifier: Modifier = Modifier, prefix: (@Composable (String) -> String)? = null) {
    if (error == null) return
    var open by rememberSaveable(error) { mutableStateOf(false) }
    val text = describeError(error).let { prefix?.invoke(it) ?: it }
    Column(modifier) {
        Text(text, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("error"))
        if (error.message.isNotBlank()) {
            TextButton(
                onClick = { open = !open },
                contentPadding = PaddingValues(horizontal = 0.dp, vertical = 0.dp),
                modifier = Modifier.heightIn(min = 32.dp),
            ) {
                Text(stringResource(if (open) R.string.hide_details else R.string.details), style = MaterialTheme.typography.labelMedium)
            }
            if (open) {
                Text(
                    error.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("error-details"),
                )
            }
        }
    }
}

@Composable
fun PasswordField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    isError: Boolean = false,
    imeAction: ImeAction = ImeAction.Done,
    onDone: () -> Unit = {},
) {
    var show by rememberSaveable { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        singleLine = true,
        enabled = enabled,
        isError = isError,
        visualTransformation = if (show) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = imeAction),
        keyboardActions = KeyboardActions(onDone = { onDone() }),
        trailingIcon = {
            IconButton(onClick = { show = !show }) {
                Icon(
                    if (show) FabricIcons.VisibilityOff else FabricIcons.Visibility,
                    contentDescription = stringResource(if (show) R.string.hide_password else R.string.show_password),
                )
            }
        },
        modifier = modifier,
    )
}

/** Icons not in material-icons-core (Material Symbols paths, Apache 2.0). */
object FabricIcons {
    private fun icon(name: String, path: String) = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
        .addPath(addPathNodes(path), fill = SolidColor(Color.Black))
        .build()

    val Visibility by lazy {
        icon(
            "Visibility",
            "M12,4.5C7,4.5 2.73,7.61 1,12c1.73,4.39 6,7.5 11,7.5s9.27,-3.11 11,-7.5c-1.73,-4.39 -6,-7.5 -11,-7.5zM12,17" +
                "c-2.76,0 -5,-2.24 -5,-5s2.24,-5 5,-5 5,2.24 5,5 -2.24,5 -5,5zM12,9c-1.66,0 -3,1.34 -3,3s1.34,3 3,3 3,-1.34 3,-3 -1.34,-3 -3,-3z",
        )
    }
    val VisibilityOff by lazy {
        icon(
            "VisibilityOff",
            "M12,7c2.76,0 5,2.24 5,5 0,0.65 -0.13,1.26 -0.36,1.83l2.92,2.92c1.51,-1.26 2.7,-2.89 3.43,-4.75 -1.73,-4.39 -6,-7.5 -11,-7.5" +
                " -1.4,0 -2.74,0.25 -3.98,0.7l2.16,2.16C10.74,7.13 11.35,7 12,7zM2,4.27l2.28,2.28 0.46,0.46C3.08,8.3 1.78,10.02 1,12" +
                "c1.73,4.39 6,7.5 11,7.5 1.55,0 3.03,-0.3 4.38,-0.84l0.42,0.42L19.73,22 21,20.73 3.27,3 2,4.27zM7.53,9.8l1.55,1.55" +
                "c-0.05,0.21 -0.08,0.43 -0.08,0.65 0,1.66 1.34,3 3,3 0.22,0 0.44,-0.03 0.65,-0.08l1.55,1.55c-0.67,0.33 -1.41,0.53 -2.2,0.53" +
                " -2.76,0 -5,-2.24 -5,-5 0,-0.79 0.2,-1.53 0.53,-2.2zM11.84,9.02l3.15,3.15 0.02,-0.16c0,-1.66 -1.34,-3 -3,-3l-0.17,0.01z",
        )
    }
    val Shield by lazy {
        icon("Shield", "M12,1L3,5v6c0,5.55 3.84,10.74 9,12 5.16,-1.26 9,-6.45 9,-12V5l-9,-4z")
    }
    val ShieldOff by lazy {
        icon(
            "ShieldOff",
            "M12,3.18l7,3.11v4.71c0,1.38 -0.27,2.72 -0.75,3.97l1.53,1.53C20.56,14.84 21,12.95 21,11V5l-9,-4 -5.4,2.4 1.52,1.52L12,3.18z" +
                "M2.81,2.81L1.39,4.22 3,5.83V11c0,5.55 3.84,10.74 9,12 2.2,-0.54 4.15,-1.83 5.68,-3.56l2.1,2.1 1.41,-1.41L2.81,2.81z" +
                "M12,20.92c-3.45,-1.07 -7,-4.84 -7,-9.92V7.83l11.27,11.27C15.03,19.9 13.57,20.55 12,20.92z",
        )
    }
}
