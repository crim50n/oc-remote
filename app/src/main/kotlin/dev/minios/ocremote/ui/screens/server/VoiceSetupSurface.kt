package dev.minios.ocremote.ui.screens.server

import androidx.compose.foundation.layout.*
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
import dev.minios.ocremote.ui.components.AppPrimaryButton
import dev.minios.ocremote.ui.components.AppSwitch
import dev.minios.ocremote.ui.components.LocalSettingsDesktopLayout
import dev.minios.ocremote.ui.components.SettingsModalClose
import dev.minios.ocremote.ui.components.backIcon

/** Connects the same form to the selected owner on the settings page and in the call host. */
@Composable
internal fun VoiceSetupForm(
    owner: VoiceSessionOwner,
    state: VoiceUiState,
    setup: VoiceSetupState,
    showBackendAnswers: Boolean,
    onShowBackendAnswers: (Boolean) -> Unit,
    onClose: () -> Unit,
    onDone: (() -> Unit)?,
    modifier: Modifier = Modifier,
    showHeader: Boolean = true,
    fillHeight: Boolean = false,
    lockConfiguration: Boolean = false,
    doneEnabled: ((VoicePhoneAccessState) -> Boolean)? = null,
) {
    val phone by owner.phoneState.collectAsState()
    VoiceSetupSurface(
        state, setup, phone,
        onClose = onClose,
        onModel = owner::selectModel,
        onRefresh = owner.controller::refresh,
        onKey = owner::useKey,
        onDeleteKey = owner::deleteKey,
        onDone = onDone,
        loadProxy = owner::loadProxy,
        saveProxy = owner::saveProxy,
        showBackendAnswers = showBackendAnswers,
        onShowBackendAnswers = onShowBackendAnswers,
        onVoice = owner::selectVoice,
        onStandbyEnabled = owner::standbyEnabled,
        onResponsesEnabled = owner::responsesEnabled,
        doneEnabled = doneEnabled?.invoke(phone) ?: voiceCanFinishSetup(setup, state, phone),
        modifier = modifier,
        showHeader = showHeader,
        fillHeight = fillHeight,
        lockConfiguration = lockConfiguration,
    )
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun VoiceSetupSurface(
    state: VoiceUiState, setup: VoiceSetupState, phone: VoicePhoneAccessState,
    onClose: () -> Unit, onModel: (String) -> Unit,
    onRefresh: () -> Unit, onKey: (CharArray) -> Unit,
    onDeleteKey: () -> Unit, onDone: (() -> Unit)?,
    loadProxy: suspend () -> dev.minios.ocremote.data.voice.VoiceProxyConfiguration = { dev.minios.ocremote.data.voice.VoiceProxyConfiguration() },
    saveProxy: suspend (dev.minios.ocremote.data.voice.VoiceProxyConfiguration) -> Boolean = { false },
    showBackendAnswers: Boolean = false,
    onShowBackendAnswers: (Boolean) -> Unit = {},
    onVoice: (String) -> Unit = {},
    onStandbyEnabled: (Boolean) -> Unit = {},
    doneEnabled: Boolean = voiceCanFinishSetup(setup, state, phone),
    modifier: Modifier = Modifier,
    showHeader: Boolean = true,
    fillHeight: Boolean = false,
    lockConfiguration: Boolean = false,
    onResponsesEnabled: (Boolean) -> Unit = {},
) {
    val desktop = LocalSettingsDesktopLayout.current
    val editable = !lockConfiguration && setup.preferencesLoaded && !setup.targetLoading && state.phase == VoicePhase.IDLE
    val done: @Composable (Modifier) -> Unit = { actionModifier ->
        if (onDone != null) AppPrimaryButton(onClick = onDone, enabled = doneEnabled,
            modifier = actionModifier.heightIn(min = 48.dp).testTag("voiceSetupDone")) {
            Text(stringResource(R.string.voice_setup_done))
        }
    }
    Column(modifier.fillMaxWidth()) {
        // Only the standalone setup card owns this close action; the page owns its normal Back.
        if (showHeader) {
            Row(Modifier.fillMaxWidth().padding(start = if (desktop) 4.dp else 16.dp, end = 16.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                if (desktop) IconButton(onClick = onClose) { Icon(backIcon(), stringResource(R.string.back)) }
                Text(stringResource(R.string.voice_setup_title), style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.weight(1f))
            }
            HorizontalDivider()
        }
        Column(Modifier.weight(1f, fill = fillHeight).fillMaxWidth()
            .verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            if (setup.launch != null) Text(setup.sessionTitle?.ifBlank { null } ?: setup.launch.sessionId,
                style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            VoiceSettingSection(stringResource(R.string.voice_voice_section), Lucide.Mic) {
                VoiceKeySettings(phone, editable, stringResource(R.string.voice_delete_key_confirm), onKey, onDeleteKey)
                VoiceModelPicker(state, onModel, setup.preferredModel, enabled = editable)
                VoiceOutputSettings(setup.voiceOptions, editable, onVoice, onStandbyEnabled)
                if (state.phase == VoicePhase.LOADING) dev.minios.ocremote.ui.components.LoadingLine(Modifier.fillMaxWidth())
                if (desktop && onDone != null) VoiceSettingsAction(stringResource(R.string.voice_refresh), onRefresh, enabled = editable,
                    modifier = Modifier.testTag("voiceSetupRefresh"))
            }
            VoiceSettingSection(stringResource(R.string.voice_transcript_assistant), Lucide.Brain) {
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("voiceResponsesSwitch")
                    .toggleable(value = setup.voiceOptions.responsesEnabled, enabled = editable,
                        role = Role.Switch, onValueChange = onResponsesEnabled)
                    .padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(stringResource(R.string.voice_responses_label), style = MaterialTheme.typography.bodyLarge)
                        Text(stringResource(R.string.voice_responses_description),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    AppSwitch(checked = setup.voiceOptions.responsesEnabled, onCheckedChange = null, enabled = editable)
                }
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
                    AppSwitch(checked = showBackendAnswers, onCheckedChange = null)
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
        if (onDone == null) return@Column
        HorizontalDivider()
        if (desktop) done(Modifier.padding(16.dp).fillMaxWidth())
        else {
            FlowRow(
                Modifier.fillMaxWidth().padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                IconButton(onClick = onRefresh, enabled = editable, modifier = Modifier.testTag("voiceSetupRefresh")) {
                    Icon(Lucide.RefreshCw, stringResource(R.string.voice_refresh))
                }
                done(Modifier)
                if (showHeader) SettingsModalClose(onClose)
            }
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
    if (expanded && editable) VoicePreviewPicker(
        selected = options.voice,
        voices = choices,
        onDismiss = { expanded = false },
        onSelect = { voice ->
            expanded = false
            onVoice(voice)
        },
    )
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("voiceAutoStandbySwitch")
        .toggleable(value = options.standbyEnabled, enabled = editable, role = Role.Switch,
            onValueChange = onStandbyEnabled).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(R.string.voice_auto_standby_label), style = MaterialTheme.typography.bodyLarge)
            Text(stringResource(R.string.voice_auto_standby_description, options.standbyIdleTimeoutSeconds),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        AppSwitch(checked = options.standbyEnabled, onCheckedChange = null, enabled = editable)
    }
}
