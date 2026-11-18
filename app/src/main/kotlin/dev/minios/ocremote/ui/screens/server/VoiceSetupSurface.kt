package dev.minios.ocremote.ui.screens.server

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.*
import dev.minios.ocremote.R
import dev.minios.ocremote.data.voice.VoiceCredentialSource
import dev.minios.ocremote.data.voice.VoiceEngine
import dev.minios.ocremote.ui.components.readableContentWidth

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun VoiceSetupSurface(
    state: VoiceUiState, setup: VoiceSetupState, phone: VoicePhoneAccessState, connected: Boolean,
    onClose: () -> Unit, onSource: (VoiceCredentialSource) -> Unit, onModel: (String) -> Unit,
    onRefresh: () -> Unit, onKey: (CharArray, Boolean) -> Unit,
    onDeleteKey: () -> Unit, onDone: () -> Unit,
    reasoningPhone: VoicePhoneAccessState = VoicePhoneAccessState(),
    onReasoning: (dev.minios.ocremote.data.voice.VoiceReasoningSelection) -> Unit = {},
    onReasoningKey: (CharArray, Boolean) -> Unit = { input, _ -> input.fill('\u0000') },
    onDeleteReasoningKey: () -> Unit = {},
    onRefreshReasoning: () -> Unit = {},
    onSubscriptionSignIn: (String?) -> Unit = {},
    onSubscriptionCancel: () -> Unit = {},
    onSubscriptionSignOut: (String) -> Unit = {},
    onSubscriptionWelcome: (String) -> Unit = {},
    loadProxy: suspend () -> dev.minios.ocremote.data.voice.VoiceProxyConfiguration = { dev.minios.ocremote.data.voice.VoiceProxyConfiguration() },
    saveProxy: suspend (dev.minios.ocremote.data.voice.VoiceProxyConfiguration) -> Boolean = { false },
) {
    val phoneMode = state.credentialSource == VoiceCredentialSource.PHONE_OPENAI_KEY
    val editable = setup.preferencesLoaded && !setup.targetLoading && state.phase == VoicePhase.IDLE && !setup.subscription.busy
    Scaffold(modifier = Modifier.imePadding(), topBar = {
        TopAppBar(title = { Text(stringResource(R.string.voice_setup_title)) }, navigationIcon = {
            IconButton(onClick = onClose) { Icon(Lucide.ArrowLeft, stringResource(R.string.back)) }
        })
    }, bottomBar = {
        Surface(tonalElevation = 2.dp) {
            Button(onClick = onDone, enabled = !setup.subscription.busy && voiceCanFinishSetup(setup, state, phone, reasoningPhone),
                modifier = Modifier.readableContentWidth().navigationBarsPadding().padding(16.dp).fillMaxWidth().heightIn(min = 48.dp)) {
                Text(stringResource(R.string.voice_setup_done))
            }
        }
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).readableContentWidth()
            .verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            if (setup.launch != null) Text(setup.sessionTitle?.ifBlank { null } ?: setup.launch.sessionId,
                style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(stringResource(R.string.voice_data_flow_hint), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (setup.launch == null) Text(stringResource(R.string.voice_session_setup_hint),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            VoiceSettingSection(stringResource(R.string.voice_voice_section), Lucide.Mic) {
                VoiceSourceChoice(stringResource(R.string.voice_access), state.credentialSource,
                    VoiceCredentialSource.entries.map { it to stringResource(if (it == VoiceCredentialSource.PHONE_OPENAI_KEY)
                        R.string.voice_source_phone else R.string.voice_source_server) }, editable, onSource)
                if (!phoneMode) {
                    if (setup.launch != null) Text(setup.mediaServerName ?: stringResource(R.string.voice_target_unavailable),
                        style = MaterialTheme.typography.bodySmall)
                    if (setup.launch != null && !connected)
                        Text(stringResource(R.string.voice_server_offline), color = MaterialTheme.colorScheme.error)
                } else key(state.credentialSource) {
                    VoiceKeySettings(phone, editable, stringResource(R.string.voice_delete_key_confirm), onKey, onDeleteKey)
                }
                if (phoneMode || setup.launch != null) {
                    VoiceModelPicker(state, onModel, setup.preferredModel, enabled = editable)
                    if (state.phase == VoicePhase.LOADING) dev.minios.ocremote.ui.components.LoadingLine(Modifier.fillMaxWidth())
                    // A phone-owned route does not require the unrelated OpenCode connection.
                    VoiceSettingsAction(stringResource(R.string.voice_refresh), onRefresh,
                        enabled = (phoneMode || connected) && editable)
                }
                if (phoneMode) Text(stringResource(R.string.voice_phone_catalog_hint), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (VoiceEngine.of(state.selected.orEmpty()) == VoiceEngine.LIVE || setup.launch == null) {
                VoiceSettingSection(stringResource(R.string.voice_reasoning_title), Lucide.Brain) {
                    VoiceReasoningSetup(setup.reasoning, reasoningPhone, setup.reasoningModels, editable,
                        onReasoning, onReasoningKey, onDeleteReasoningKey, onRefreshReasoning,
                        subscription = setup.subscription, onSignIn = onSubscriptionSignIn,
                        onCancelSignIn = onSubscriptionCancel, onSignOut = onSubscriptionSignOut,
                        onWelcomeDismissed = onSubscriptionWelcome, hasSession = setup.launch != null, showSessionHint = false)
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
