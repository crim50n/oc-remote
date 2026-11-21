package dev.minios.ocremote.ui.screens.server

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.*
import dev.minios.ocremote.R
import dev.minios.ocremote.data.voice.VoiceCredentialSource
import dev.minios.ocremote.data.voice.VoiceEngine
import dev.minios.ocremote.data.voice.VoiceAssistantScope
import dev.minios.ocremote.ui.components.readableContentWidth

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun VoiceSetupSurface(
    state: VoiceUiState, setup: VoiceSetupState, phone: VoicePhoneAccessState, connected: Boolean,
    onClose: () -> Unit, onSource: (VoiceCredentialSource) -> Unit, onModel: (String) -> Unit,
    onRefresh: () -> Unit, onKey: (CharArray) -> Unit,
    onDeleteKey: () -> Unit, onDone: () -> Unit,
    loadProxy: suspend () -> dev.minios.ocremote.data.voice.VoiceProxyConfiguration = { dev.minios.ocremote.data.voice.VoiceProxyConfiguration() },
    saveProxy: suspend (dev.minios.ocremote.data.voice.VoiceProxyConfiguration) -> Boolean = { false },
    onScope: (VoiceAssistantScope) -> Unit = {},
    onScopeServer: (String) -> Unit = {},
    showBackendAnswers: Boolean = false,
    onShowBackendAnswers: (Boolean) -> Unit = {},
) {
    val phoneMode = state.credentialSource == VoiceCredentialSource.PHONE_OPENAI_KEY
    val editable = setup.preferencesLoaded && !setup.targetLoading && state.phase == VoicePhase.IDLE
    Scaffold(modifier = Modifier.imePadding(), topBar = {
        TopAppBar(title = { Text(stringResource(R.string.voice_setup_title)) }, navigationIcon = {
            IconButton(onClick = onClose) { Icon(Lucide.ArrowLeft, stringResource(R.string.back)) }
        })
    }, bottomBar = {
        Surface(tonalElevation = 2.dp) {
            Button(onClick = onDone, enabled = voiceCanFinishSetup(setup, state, phone),
                modifier = Modifier.readableContentWidth().navigationBarsPadding().padding(16.dp).fillMaxWidth().heightIn(min = 48.dp)) {
                Text(stringResource(R.string.voice_setup_done))
            }
        }
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).readableContentWidth()
            .verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            if (setup.launch != null) Text(setup.sessionTitle?.ifBlank { null } ?: setup.launch.sessionId,
                style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            VoiceSettingSection(stringResource(R.string.voice_scope_label), Lucide.Globe) {
                VoiceSourceChoice(stringResource(R.string.voice_scope_label), setup.scope,
                    VoiceAssistantScope.entries.filter { it != VoiceAssistantScope.SESSION || setup.launch != null }
                        .map { scope -> scope to stringResource(when (scope) {
                            VoiceAssistantScope.APPLICATION -> R.string.voice_scope_application
                            VoiceAssistantScope.SERVER -> R.string.voice_scope_server
                            VoiceAssistantScope.SESSION -> R.string.voice_scope_session
                        }) }, editable, onScope)
                Text(stringResource(when (setup.scope) {
                    VoiceAssistantScope.APPLICATION -> R.string.voice_scope_application_hint
                    VoiceAssistantScope.SERVER -> R.string.voice_scope_server_hint
                    VoiceAssistantScope.SESSION -> R.string.voice_scope_session_hint
                }), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (setup.scope != VoiceAssistantScope.SESSION &&
                    (setup.scope == VoiceAssistantScope.SERVER || !phoneMode)) {
                    VoiceSourceChoice(stringResource(R.string.voice_scope_server_label), setup.scopeServerId.orEmpty(),
                        setup.availableServers.map { it.id to it.name }, editable, onScopeServer,
                        placeholder = stringResource(R.string.voice_scope_server_select))
                }
                if (setup.scope != VoiceAssistantScope.SESSION &&
                    VoiceEngine.of(state.selected.orEmpty()) != VoiceEngine.LIVE) {
                    Text(stringResource(R.string.voice_scope_live_required), style = MaterialTheme.typography.bodySmall)
                }
            }
            VoiceSettingSection(stringResource(R.string.voice_voice_section), Lucide.Mic) {
                VoiceSourceChoice(stringResource(R.string.voice_access), state.credentialSource,
                    VoiceCredentialSource.entries.map { it to stringResource(if (it == VoiceCredentialSource.PHONE_OPENAI_KEY)
                        R.string.voice_source_phone else R.string.voice_source_server) }, editable, onSource)
                if (!phoneMode) {
                    if (setup.scopeServerId != null) Text(setup.mediaServerName ?: stringResource(R.string.voice_target_unavailable),
                        style = MaterialTheme.typography.bodySmall)
                    if (setup.scopeServerId != null && !connected)
                        Text(stringResource(R.string.voice_server_offline), color = MaterialTheme.colorScheme.error)
                } else key(state.credentialSource) {
                    VoiceKeySettings(phone, editable, stringResource(R.string.voice_delete_key_confirm), onKey, onDeleteKey)
                }
                if (phoneMode || setup.scopeServerId != null) {
                    VoiceModelPicker(state, onModel, setup.preferredModel, enabled = editable)
                    if (state.phase == VoicePhase.LOADING) dev.minios.ocremote.ui.components.LoadingLine(Modifier.fillMaxWidth())
                    // A phone-owned route does not require the unrelated OpenCode connection.
                    VoiceSettingsAction(stringResource(R.string.voice_refresh), onRefresh,
                        enabled = (phoneMode || connected) && editable)
                }
                if (phoneMode) Text(stringResource(R.string.voice_phone_catalog_hint), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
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
            state.error?.let { Text(stringResource(voiceErrorString(it, phoneMode)), color = MaterialTheme.colorScheme.error) }
            setup.targetProblem?.let { Text(stringResource(codingErrorString(it)), color = MaterialTheme.colorScheme.error) }
        }
    }
}
