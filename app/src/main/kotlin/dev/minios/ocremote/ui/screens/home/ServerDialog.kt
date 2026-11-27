package dev.minios.ocremote.ui.screens.home

import kotlinx.coroutines.launch

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.BuildConfig
import dev.minios.ocremote.R
import dev.minios.ocremote.distribution.DistributionPolicy
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.ui.components.AppPrimaryButton
import dev.minios.ocremote.ui.components.AppSecondaryButton
import dev.minios.ocremote.ui.components.AppSettingsDialog
import dev.minios.ocremote.ui.components.hardwareSubmit
import dev.minios.ocremote.ui.components.isAmoledTheme
import java.net.MalformedURLException
import java.net.URL

internal sealed interface ServerUrlValidation {
    data class Valid(val normalizedUrl: String) : ServerUrlValidation

    enum class Error(val messageRes: Int) : ServerUrlValidation {
        REQUIRED(R.string.server_url_required),
        INVALID(R.string.server_invalid_url),
        HTTPS_REQUIRED(R.string.server_url_https_required),
    }
}

/**
 * A missing scheme keeps the existing HTTP default; distribution policy still
 * decides whether that transport is allowed for the parsed host.
 */
internal fun validateServerUrl(input: String, play: Boolean = BuildConfig.IS_PLAY): ServerUrlValidation {
    val trimmed = input.trim()
    if (trimmed.isEmpty()) return ServerUrlValidation.Error.REQUIRED
    val withScheme = if ("://" in trimmed) trimmed else "http://$trimmed"
    val url = try {
        URL(withScheme)
    } catch (_: MalformedURLException) {
        return ServerUrlValidation.Error.INVALID
    }
    if (url.protocol !in setOf("http", "https") ||
        url.host.isNullOrBlank() || url.host.any(Char::isWhitespace) ||
        (url.port != -1 && url.port !in 1..65535)
    ) return ServerUrlValidation.Error.INVALID
    if (!DistributionPolicy.allowsTransport(withScheme, play)) {
        val uri = runCatching { url.toURI() }.getOrNull()
        if (url.protocol == "http" && !uri?.host.isNullOrBlank() && uri?.rawUserInfo == null) {
            return ServerUrlValidation.Error.HTTPS_REQUIRED
        }
        return ServerUrlValidation.Error.INVALID
    }
    val portSuffix = if (url.port != -1) ":${url.port}" else ""
    return ServerUrlValidation.Valid("${url.protocol}://${url.host}$portSuffix")
}

private fun deriveServerNameFromUrl(normalizedUrl: String): String {
    return try {
        val url = java.net.URL(normalizedUrl)
        val host = url.host
        val port = url.port
        if (port != -1) "$host:$port" else host
    } catch (_: Exception) {
        normalizedUrl
            .removePrefix("http://")
            .removePrefix("https://")
    }
}

@Composable
fun ServerDialog(
    server: ServerConfig?,
    onDismiss: () -> Unit,
    onSave: (name: String, url: String, username: String, password: String, autoConnect: Boolean) -> Unit,
    onPair: suspend (String, String) -> dev.minios.ocremote.data.api.PairingCredentials,
    saving: Boolean = false,
    saveFailed: Boolean = false,
) {
    var name by remember { mutableStateOf(TextFieldValue(server?.name ?: "")) }
    var url by remember { mutableStateOf(TextFieldValue(server?.url.orEmpty())) }
    var username by remember { mutableStateOf(TextFieldValue(server?.username ?: "opencode")) }
    var password by remember { mutableStateOf(TextFieldValue(server?.password ?: "")) }
    var autoConnect by remember { mutableStateOf(server?.autoConnect ?: false) }

    var urlError by remember { mutableStateOf<ServerUrlValidation.Error?>(null) }
    var pairingInput by remember { mutableStateOf(TextFieldValue("")) }
    var pairingBusy by remember { mutableStateOf(false) }
    var pairingError by remember { mutableStateOf<dev.minios.ocremote.data.api.PairingFailure?>(null) }
    var paired by remember { mutableStateOf(false) }
    val pairingScope = rememberCoroutineScope()

    val canSave = !pairingBusy && !saving
    val submitServer: () -> Unit = submit@{
        // The owner synchronously reserves the attempt and reports its asynchronous outcome.
        if (pairingBusy || saving) return@submit
        when (val result = validateServerUrl(url.text)) {
            is ServerUrlValidation.Error -> urlError = result
            is ServerUrlValidation.Valid -> {
                urlError = null
                val finalName = name.text.trim().ifBlank { deriveServerNameFromUrl(result.normalizedUrl) }
                onSave(finalName, result.normalizedUrl, username.text.ifBlank { "opencode" }, password.text, autoConnect)
            }
        }
    }
    val canPair = !pairingBusy && !saving && !paired && pairingInput.text.isNotBlank()
    val redeemPairing: () -> Unit = redeem@{
        if (pairingBusy || saving || paired || pairingInput.text.isBlank()) return@redeem
        pairingBusy = true
        pairingError = null
        val input = pairingInput.text
        val serverUrl = url.text
        pairingScope.launch {
            try {
                val result = onPair(input, serverUrl)
                url = TextFieldValue(result.url)
                username = TextFieldValue("opencode")
                password = TextFieldValue(result.password)
                pairingInput = TextFieldValue("")
                paired = true
                urlError = null
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: dev.minios.ocremote.data.api.PairingException) { pairingError = e.reason }
            finally { pairingBusy = false }
        }
    }

    val isAmoled = isAmoledTheme()
    val switchColors = if (isAmoled) {
        SwitchDefaults.colors(
            checkedThumbColor = MaterialTheme.colorScheme.primary,
            checkedTrackColor = Color.Black,
            checkedBorderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.8f),
            uncheckedThumbColor = MaterialTheme.colorScheme.outline,
            uncheckedTrackColor = Color.Black,
            uncheckedBorderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.8f)
        )
    } else {
        SwitchDefaults.colors()
    }

    AppSettingsDialog(
        title = stringResource(if (server != null) R.string.home_edit else R.string.server_add),
        onDismissRequest = onDismiss,
        actions = {
            AppSecondaryButton(onClick = onDismiss) { Text(stringResource(R.string.server_cancel)) }
            AppPrimaryButton(onClick = submitServer, enabled = canSave) {
                Text(stringResource(R.string.server_save))
            }
        },
    ) {
        if (saving) {
            dev.minios.ocremote.ui.components.LoadingLine(Modifier.fillMaxWidth())
            Text(stringResource(R.string.transfer_saving), style = MaterialTheme.typography.bodySmall)
        }
        if (saveFailed) Text(stringResource(R.string.error_unknown), color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall)

        if (server == null) {
            OutlinedTextField(pairingInput, { pairingInput = it; pairingError = null },
                Modifier.fillMaxWidth().hardwareSubmit(singleLine = true, enabled = canPair,
                    isComposing = pairingInput.composition != null, onSubmit = redeemPairing),
                enabled = !pairingBusy && !saving && !paired,
                label = { Text(stringResource(R.string.server_pairing_input)) }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
            AppSecondaryButton(onClick = redeemPairing, enabled = canPair) {
                Text(stringResource(R.string.server_pairing_redeem))
            }
            if (pairingBusy) dev.minios.ocremote.ui.components.ConnectionIndicator(Modifier.size(20.dp))
            if (paired) Text(stringResource(R.string.server_pairing_ready), style = MaterialTheme.typography.bodySmall)
            pairingError?.let { failure ->
                Text(stringResource(when (failure) {
                    dev.minios.ocremote.data.api.PairingFailure.INVALID_INPUT -> R.string.server_pairing_invalid
                    dev.minios.ocremote.data.api.PairingFailure.EXPIRED -> R.string.server_pairing_expired
                    dev.minios.ocremote.data.api.PairingFailure.UNAVAILABLE -> R.string.server_pairing_unavailable
                    dev.minios.ocremote.data.api.PairingFailure.NETWORK -> R.string.server_pairing_network
                }), color = MaterialTheme.colorScheme.error)
            }
        }

        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            label = { Text(stringResource(R.string.server_name)) },
            placeholder = { Text(stringResource(R.string.server_name_hint)) },
            enabled = canSave,
            singleLine = true,
            modifier = Modifier.fillMaxWidth().hardwareSubmit(singleLine = true, enabled = canSave,
                isComposing = name.composition != null, onSubmit = submitServer),
        )

        OutlinedTextField(
            value = url,
            onValueChange = {
                url = it
                urlError = null
            },
            label = { Text(stringResource(R.string.server_url)) },
            isError = urlError != null,
            enabled = canSave,
            supportingText = {
                val error = urlError
                val example = if (BuildConfig.IS_PLAY) "https://my-server.example" else "http://192.168.0.10:4096"
                Text(if (error != null) stringResource(error.messageRes) else stringResource(R.string.server_url_example, example))
            },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            singleLine = true,
            modifier = Modifier.fillMaxWidth().hardwareSubmit(singleLine = true, enabled = canSave,
                isComposing = url.composition != null, onSubmit = submitServer),
        )

        OutlinedTextField(
            value = username,
            onValueChange = { username = it },
            label = { Text(stringResource(R.string.server_username)) },
            placeholder = { Text(stringResource(R.string.server_username_hint)) },
            enabled = canSave,
            singleLine = true,
            modifier = Modifier.fillMaxWidth().hardwareSubmit(singleLine = true, enabled = canSave,
                isComposing = username.composition != null, onSubmit = submitServer),
        )

        OutlinedTextField(
            value = password,
            onValueChange = { password = it },
            label = { Text(stringResource(R.string.server_password)) },
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            enabled = canSave,
            singleLine = true,
            modifier = Modifier.fillMaxWidth().hardwareSubmit(singleLine = true, enabled = canSave,
                isComposing = password.composition != null, onSubmit = submitServer),
        )

        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.24f),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.server_auto_connect),
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Text(
                        text = stringResource(R.string.server_auto_connect_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Switch(
                    checked = autoConnect,
                    onCheckedChange = { autoConnect = it },
                    enabled = canSave,
                    colors = switchColors,
                )
            }
        }
    }
}
