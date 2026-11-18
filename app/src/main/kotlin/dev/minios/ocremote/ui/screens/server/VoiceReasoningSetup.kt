package dev.minios.ocremote.ui.screens.server

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.R
import dev.minios.ocremote.data.voice.VoiceReasoningSelection
import dev.minios.ocremote.data.voice.VoiceReasoningSource
import dev.minios.ocremote.ui.screens.chat.ModelPickerDialog

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun VoiceReasoningSetup(
    selection: VoiceReasoningSelection,
    phone: VoicePhoneAccessState,
    models: VoiceReasoningModels,
    enabled: Boolean,
    choose: (VoiceReasoningSelection) -> Unit,
    onKey: (CharArray, Boolean) -> Unit,
    onDelete: () -> Unit,
    onRefresh: () -> Unit,
    subscription: dev.minios.ocremote.data.voice.PhoneSubscriptionState = dev.minios.ocremote.data.voice.PhoneSubscriptionState(),
    onSignIn: (String?) -> Unit = {},
    onCancelSignIn: () -> Unit = {},
    onSignOut: (String) -> Unit = {},
    onWelcomeDismissed: (String) -> Unit = {},
    hasSession: Boolean = true,
    showSessionHint: Boolean = true,
) {
    var picking by remember { mutableStateOf(false) }
    var editEndpoint by remember { mutableStateOf(false) }
    var endpointDraft by remember(selection.phoneEndpoint) { mutableStateOf(selection.phoneEndpoint) }
    var protocolDraft by remember(selection.phoneProtocol) { mutableStateOf(selection.phoneProtocol) }
    val phoneMode = selection.source == VoiceReasoningSource.PHONE_RESPONSES
    val customPhone = phoneMode && (selection.phoneEndpoint != "https://api.openai.com/v1" ||
        selection.phoneProtocol != dev.minios.ocremote.data.voice.VoiceTextProtocol.RESPONSES)
    val providers = if (phoneMode) phoneReasoningProviders else models.providers
    val providerId = if (phoneMode) "openai" else selection.serverProvider
    val modelId = if (phoneMode) selection.phoneModel else selection.serverModel
    val selected = reasoningModel(providers, providerId, modelId)
    LaunchedEffect(selection.source, selection.phoneEndpoint, selection.phoneProtocol, enabled, models.loading) {
        picking = false
        editEndpoint = false
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.voice_reasoning_hint), style = MaterialTheme.typography.bodySmall)
        VoiceSourceChoice(stringResource(R.string.voice_reasoning_source_label), selection.source,
            VoiceReasoningSource.entries.map { source -> source to stringResource(when (source) {
                VoiceReasoningSource.SESSION_MODEL -> R.string.voice_reasoning_session
                VoiceReasoningSource.SERVER_MODEL -> R.string.voice_reasoning_server
                VoiceReasoningSource.PHONE_RESPONSES -> R.string.voice_reasoning_phone
                VoiceReasoningSource.PHONE_SUBSCRIPTION -> R.string.voice_subscription_source
            }) }, enabled, { choose(selection.copy(source = it)) })
        if (selection.source == VoiceReasoningSource.PHONE_SUBSCRIPTION) {
            VoiceSubscriptionSetup(selection, subscription, enabled, choose, onSignIn, onCancelSignIn,
                onSignOut, onRefresh, onWelcomeDismissed)
            return@Column
        }
        if (phoneMode) {
            VoiceSettingField(stringResource(R.string.voice_reasoning_endpoint),
                selection.phoneEndpoint + " · " + if (selection.phoneProtocol == dev.minios.ocremote.data.voice.VoiceTextProtocol.RESPONSES)
                    "Responses" else "Chat Completions", enabled, {
                    endpointDraft = selection.phoneEndpoint; protocolDraft = selection.phoneProtocol; editEndpoint = true
                })
        }
        if (!phoneMode && !hasSession) {
            if (showSessionHint) Text(stringResource(R.string.voice_session_setup_hint), style = MaterialTheme.typography.bodySmall)
            return@Column
        }
        if (selection.source == VoiceReasoningSource.SESSION_MODEL) {
            models.sessionModel?.takeUnless { models.loading }?.let { model ->
                Text(model.modelName, style = MaterialTheme.typography.titleSmall)
                Text(listOfNotNull(model.providerName, model.variant).joinToString(" · "),
                    style = MaterialTheme.typography.bodyMedium)
                Text(stringResource(R.string.voice_reasoning_current), style = MaterialTheme.typography.bodySmall)
            }
            if (models.loaded && !models.loading && models.sessionModel == null)
                Text(stringResource(R.string.voice_reasoning_session_missing), color = MaterialTheme.colorScheme.error)
        } else if (customPhone) {
            OutlinedTextField(value = selection.phoneModel, onValueChange = {
                if (it.length <= 256 && it.none(Char::isISOControl)) choose(selection.copy(phoneModel = it))
            }, label = { Text(stringResource(R.string.voice_reasoning_model_id)) }, singleLine = true,
                enabled = enabled, modifier = Modifier.fillMaxWidth())
        } else {
            VoiceSettingField(stringResource(R.string.voice_text_model),
                selected?.modelName ?: stringResource(R.string.voice_reasoning_choose_model),
                enabled && (phoneMode || models.loaded && !models.loading), { picking = true })
            if (selected != null) {
                Text(selected.providerName, style = MaterialTheme.typography.bodyMedium)
            } else if (modelId.isNotBlank() && !models.loading) {
                Text("$providerId/$modelId", style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.voice_reasoning_model_unavailable), color = MaterialTheme.colorScheme.error)
            }
        }
        if (!phoneMode) {
            if (models.loading) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                dev.minios.ocremote.ui.components.LoadingIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Text(stringResource(R.string.voice_reasoning_loading))
            }
            if (models.failed) Text(stringResource(R.string.voice_reasoning_load_error), color = MaterialTheme.colorScheme.error)
            if (models.loaded && models.providers.isEmpty() && selection.source == VoiceReasoningSource.SERVER_MODEL)
                Text(stringResource(R.string.voice_reasoning_no_models), style = MaterialTheme.typography.bodySmall)
            VoiceSettingsAction(stringResource(R.string.voice_reasoning_refresh), onRefresh,
                enabled = enabled && !models.loading)
        } else {
            key(selection.phoneEndpoint, selection.phoneProtocol, selection.source) {
                VoiceKeySettings(phone, enabled, stringResource(R.string.voice_reasoning_delete_key), onKey, onDelete)
            }
        }
    }
    if (picking && enabled) ModelPickerDialog(providers, providerId, modelId,
        onSelect = { provider, model ->
            choose(if (phoneMode) selection.copy(phoneModel = model)
                else selection.copy(serverProvider = provider, serverModel = model))
            picking = false
        },
        onManageModels = {}, onDismiss = { picking = false }, showManageModels = false, showModelIds = true)
    if (editEndpoint) {
        val endpoint = runCatching { dev.minios.ocremote.data.voice.normalizedVoiceTextEndpoint(endpointDraft) }.getOrNull()
        VoiceSettingsFormDialog(
            title = stringResource(R.string.voice_reasoning_endpoint), onDismissRequest = { editEndpoint = false },
            confirmText = stringResource(R.string.server_save), confirmEnabled = enabled && endpoint != null,
            onConfirm = {
                val changed = endpoint != selection.phoneEndpoint || protocolDraft != selection.phoneProtocol
                choose(selection.copy(phoneEndpoint = requireNotNull(endpoint), phoneProtocol = protocolDraft,
                    phoneModel = if (changed) "" else selection.phoneModel))
                editEndpoint = false
            },
        ) {
            Text(stringResource(R.string.voice_reasoning_endpoint_hint), style = MaterialTheme.typography.bodyMedium)
            OutlinedTextField(endpointDraft, { if (it.length <= 2048) endpointDraft = it },
                modifier = Modifier.fillMaxWidth(), singleLine = true,
                label = { Text(stringResource(R.string.voice_reasoning_endpoint)) })
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                dev.minios.ocremote.data.voice.VoiceTextProtocol.entries.forEach { protocol ->
                    FilterChip(selected = protocolDraft == protocol, onClick = { protocolDraft = protocol },
                        label = { Text(if (protocol == dev.minios.ocremote.data.voice.VoiceTextProtocol.RESPONSES)
                            "Responses" else "Chat Completions") })
                }
            }
        }
    }
}
