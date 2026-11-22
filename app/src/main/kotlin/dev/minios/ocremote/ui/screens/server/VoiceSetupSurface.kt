package dev.minios.ocremote.ui.screens.server

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.*
import dev.minios.ocremote.R
import dev.minios.ocremote.data.voice.VoiceOptions

@Composable
internal fun VoiceSetupSurface(
    state: VoiceUiState, setup: VoiceSetupState, phone: VoicePhoneAccessState,
    onClose: () -> Unit, onModel: (String) -> Unit,
    onRefresh: () -> Unit, onKey: (CharArray) -> Unit,
    onDeleteKey: () -> Unit, onDone: () -> Unit,
    loadProxy: suspend () -> dev.minios.ocremote.data.voice.VoiceProxyConfiguration = { dev.minios.ocremote.data.voice.VoiceProxyConfiguration() },
    saveProxy: suspend (dev.minios.ocremote.data.voice.VoiceProxyConfiguration) -> Boolean = { false },
    showBackendAnswers: Boolean = false,
    onShowBackendAnswers: (Boolean) -> Unit = {},
    onVoice: (String) -> Unit = {},
    onStandbyEnabled: (Boolean) -> Unit = {},
    doneEnabled: Boolean = voiceCanFinishSetup(setup, state, phone),
    modifier: Modifier = Modifier,
) {
    val editable = setup.preferencesLoaded && !setup.targetLoading && state.phase == VoicePhase.IDLE
    Column(modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) { Icon(Lucide.ArrowLeft, stringResource(R.string.back)) }
            Text(stringResource(R.string.voice_setup_title), style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.weight(1f))
        }
        HorizontalDivider()
        Column(Modifier.weight(1f, fill = false).fillMaxWidth()
            .verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            if (setup.launch != null) Text(setup.sessionTitle?.ifBlank { null } ?: setup.launch.sessionId,
                style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            VoiceSettingSection(stringResource(R.string.voice_voice_section), Lucide.Mic) {
                VoiceKeySettings(phone, editable, stringResource(R.string.voice_delete_key_confirm), onKey, onDeleteKey)
                VoiceModelPicker(state, onModel, setup.preferredModel, enabled = editable)
                VoiceOutputSettings(setup.voiceOptions, editable, onVoice, onStandbyEnabled)
                if (state.phase == VoicePhase.LOADING) dev.minios.ocremote.ui.components.LoadingLine(Modifier.fillMaxWidth())
                VoiceSettingsAction(stringResource(R.string.voice_refresh), onRefresh, enabled = editable)
            }
            VoiceSettingSection(stringResource(R.string.voice_transcript_assistant), Lucide.Brain) {
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .toggleable(value = showBackendAnswers, role = Role.Switch, onValueChange = onShowBackendAnswers)
                    .padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(stringResource(R.string.settings_show_voice_backend_answers),
                            style = MaterialTheme.typography.bodyLarge)
                        Text(stringResource(R.string.settings_show_voice_backend_answers_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = showBackendAnswers, onCheckedChange = null)
                }
            }
            VoiceSettingSection(stringResource(R.string.voice_network_section), Lucide.Globe) {
                VoiceProxySettings(setup.proxy, editable && setup.proxyEditable, loadProxy, saveProxy)
                if (!setup.proxyEditable) Text(stringResource(R.string.voice_proxy_busy), style = MaterialTheme.typography.bodySmall)
            }
            if (setup.preferenceError) Text(stringResource(R.string.voice_preference_error), color = MaterialTheme.colorScheme.error)
            state.error?.let { Text(stringResource(voiceErrorString(it, true)), color = MaterialTheme.colorScheme.error) }
            setup.targetProblem?.let { Text(stringResource(codingErrorString(it)), color = MaterialTheme.colorScheme.error) }
        }
        HorizontalDivider()
        Button(onClick = onDone, enabled = doneEnabled,
            modifier = Modifier.padding(16.dp).fillMaxWidth().heightIn(min = 48.dp)) {
            Text(stringResource(R.string.voice_setup_done))
        }
    }
}

@Composable
private fun VoiceOutputSettings(
    options: VoiceOptions,
    editable: Boolean,
    onVoice: (String) -> Unit,
    onStandbyEnabled: (Boolean) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val choices = VoiceOptions.SUPPORTED_VOICES
    val selectedIndex = choices.indexOfFirst { it.id == options.voice }
    LaunchedEffect(editable, options.voice) { expanded = false }
    VoiceSettingField(stringResource(R.string.voice_output_voice_label), choices[selectedIndex].label,
        editable, { expanded = true }, Modifier.testTag("voiceOutputVoiceField"))
    Text(stringResource(R.string.voice_output_voice_hint), style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (expanded && editable) VoiceChoiceDialog(
        title = stringResource(R.string.voice_output_voice_title),
        onDismissRequest = { expanded = false },
        selectedIndex = selectedIndex,
    ) {
        items(choices, key = { it.id }) { voice ->
            VoiceChoiceRow(voice.label, selected = voice.id == options.voice, enabled = editable) {
                expanded = false
                onVoice(voice.id)
            }
        }
    }
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("voiceAutoStandbySwitch")
        .toggleable(value = options.standbyEnabled, enabled = editable, role = Role.Switch,
            onValueChange = onStandbyEnabled).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(R.string.voice_auto_standby_label), style = MaterialTheme.typography.bodyLarge)
            Text(stringResource(R.string.voice_auto_standby_description, options.standbyIdleTimeoutSeconds),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = options.standbyEnabled, onCheckedChange = null, enabled = editable)
    }
}
