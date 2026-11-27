package dev.minios.ocremote.ui.screens.server

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import dev.minios.ocremote.R
import com.composables.icons.lucide.*
import dev.minios.ocremote.data.voice.VoiceProxyConfiguration
import dev.minios.ocremote.data.voice.VoiceProxyStatus
import dev.minios.ocremote.ui.components.AppSwitch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun VoiceProxySettings(status: VoiceProxyStatus, enabled: Boolean,
    load: suspend () -> VoiceProxyConfiguration, save: suspend (VoiceProxyConfiguration) -> Boolean) {
    var editing by remember { mutableStateOf(false) }
    VoiceSettingField(stringResource(R.string.voice_proxy_title),
        if (status.failed) stringResource(R.string.voice_proxy_load_error)
        else if (status.enabled) status.endpoint else stringResource(R.string.voice_proxy_system),
        enabled, { editing = true })
    Text(stringResource(R.string.voice_proxy_scope), style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (editing && enabled) VoiceProxyDialog(load, save, { editing = false })
}

@Composable
private fun VoiceProxyDialog(load: suspend () -> VoiceProxyConfiguration,
    save: suspend (VoiceProxyConfiguration) -> Boolean, close: () -> Unit) {
    var enabled by remember { mutableStateOf(false) }
    var url by remember { mutableStateOf("") }
    var exclusions by remember { mutableStateOf(VoiceProxyConfiguration().noProxy) }
    var reveal by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(true) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) { url = ""; close() }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); url = "" }
    }
    LaunchedEffect(Unit) {
        try { val config = load(); enabled = config.enabled; url = config.url; exclusions = config.noProxy }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = true }
        finally { loading = false }
    }
    val urlValid = !enabled || runCatching { VoiceProxyConfiguration(true, url, "").validated() }.isSuccess
    val exclusionsValid = runCatching { VoiceProxyConfiguration(noProxy = exclusions).exclusions() }.isSuccess
    val valid = runCatching { VoiceProxyConfiguration(enabled, url, exclusions).validated() }.isSuccess
    VoiceSettingsFormDialog(
        title = stringResource(R.string.voice_proxy_title), onDismissRequest = { if (!saving) close() },
        confirmText = stringResource(R.string.server_save), confirmEnabled = !loading && !saving && valid,
        dismissEnabled = !saving,
        onConfirm = {
            val config = VoiceProxyConfiguration(enabled, url, exclusions)
            saving = true; error = false
            scope.launch {
                try { if (save(config)) close() else error = true }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { error = true }
                finally { saving = false }
            }
        },
    ) {
        val editable = !loading && !saving
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("voiceProxySwitch")
                .toggleable(value = enabled, enabled = editable, role = Role.Switch, onValueChange = { enabled = it }),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(R.string.voice_proxy_enable), Modifier.weight(1f))
            AppSwitch(checked = enabled, onCheckedChange = null, enabled = editable)
        }
        if (loading) dev.minios.ocremote.ui.components.LoadingLine(Modifier.fillMaxWidth())
        if (enabled) {
            OutlinedTextField(url, { if (it.length <= 2048) url = it }, label = { Text(stringResource(R.string.home_local_proxy_url_label)) },
                modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = !loading && !saving,
                isError = !urlValid && url.isNotBlank(),
                supportingText = if (!urlValid && url.isNotBlank()) ({
                    Text(stringResource(R.string.voice_proxy_url_invalid))
                }) else null,
                visualTransformation = if (reveal) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    IconButton(onClick = { reveal = !reveal }, enabled = !loading && !saving) {
                        Icon(if (reveal) Lucide.EyeOff else Lucide.Eye,
                            stringResource(if (reveal) R.string.home_local_proxy_hide_url else R.string.home_local_proxy_show_url))
                    }
                })
            OutlinedTextField(exclusions, { if (it.length <= 2048) exclusions = it },
                label = { Text(stringResource(R.string.home_local_proxy_no_proxy_label)) },
                modifier = Modifier.fillMaxWidth(), enabled = !loading && !saving, minLines = 2, maxLines = 4,
                isError = !exclusionsValid,
                supportingText = if (!exclusionsValid) ({
                    Text(stringResource(R.string.voice_proxy_exclusions_invalid))
                }) else null)
            Text(stringResource(R.string.voice_proxy_formats), style = MaterialTheme.typography.bodySmall)
        }
        Text(stringResource(R.string.voice_proxy_scope), style = MaterialTheme.typography.bodySmall)
        if (error) Text(stringResource(R.string.voice_proxy_save_error), color = MaterialTheme.colorScheme.error)
    }
}
