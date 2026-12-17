package dev.minios.ocremote.ui.screens.server

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.composables.icons.lucide.Globe
import com.composables.icons.lucide.KeyRound
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Terminal
import dev.minios.ocremote.R
import dev.minios.ocremote.data.api.evaluateNativeForm
import dev.minios.ocremote.data.api.formBool
import dev.minios.ocremote.data.api.formText
import dev.minios.ocremote.data.api.nativeFormDefaults
import dev.minios.ocremote.data.api.nativeFormFields
import dev.minios.ocremote.data.api.supportsNativeForm
import dev.minios.ocremote.ui.components.ApiFeatureMessage
import dev.minios.ocremote.ui.components.AppPrimaryButton
import dev.minios.ocremote.ui.components.AppSecondaryButton
import dev.minios.ocremote.ui.components.AppSettingsDialog
import dev.minios.ocremote.ui.components.HardwareSubmitTextField
import dev.minios.ocremote.ui.components.LoadingLine
import dev.minios.ocremote.ui.components.forwardChevronIcon
import dev.minios.ocremote.ui.screens.chat.NativeFormField
import kotlinx.serialization.json.buildJsonObject

@Composable
internal fun McpOAuthDialog(state: McpOAuthUiState, controller: McpOAuthController, connected: Boolean) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(controller, lifecycle, connected) {
        fun update() = controller.setActive(connected && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
        val observer = LifecycleEventObserver { _, _ -> update() }
        lifecycle.addObserver(observer)
        update()
        onDispose {
            lifecycle.removeObserver(observer)
            controller.setActive(false)
        }
    }

    val challenge = state.challenge
    val selected = state.selected
    val enteringKey = challenge == null && selected?.type == "key"
    val command = selected?.takeIf { challenge == null && it.type == "command" }?.command.orEmpty()
    val redirect = challenge?.mode == "auto" && challenge.paste && !state.awaitingStatus
    val manual = challenge != null && challenge.mode !in setOf("auto", "command", "complete") &&
        state.status == "pending" && !state.awaitingStatus
    val form = remember(selected, challenge) {
        selected?.form?.takeIf { it.isNotEmpty() && challenge == null }?.let { fields ->
            buildJsonObject { put("fields", fields) }
        }
    }
    val supported = remember(form) { form == null || supportsNativeForm(form) }
    val fields = remember(form) { if (form != null && supported) nativeFormFields(form) else emptyList() }
    // Do not save credentials in a Bundle or reuse answers when switching methods.
    var code by remember(challenge, manual) { mutableStateOf("") }
    var secret by remember(selected, enteringKey) { mutableStateOf("") }
    val answers = remember(selected, form) {
        mutableStateListOf<List<String>>().apply {
            if (form != null && supported) addAll(nativeFormDefaults(form))
        }
    }
    val evaluation = if (form != null && supported) evaluateNativeForm(form, answers.toList()) else null
    val editing = enteringKey || form != null || command.isNotEmpty()
    val enabled = connected && !state.busy
    val canSubmit = enabled && supported && when {
        manual || redirect -> code.isNotBlank()
        editing -> (!enteringKey || secret.isNotBlank()) && evaluation?.invalid.isNullOrEmpty()
        else -> false
    }
    val submit = {
        if (canSubmit) {
            if (manual || redirect) controller.complete(code.trim())
            else controller.begin(evaluation?.answer, key = secret.trim().takeIf { enteringKey })
        }
    }
    val back = editing && state.methods.size > 1
    val title = when {
        state.target == IntegrationAuthTarget.MCP -> state.name
        enteringKey -> stringResource(R.string.server_settings_api_key_title, state.name)
        else -> stringResource(R.string.server_settings_connect_provider, state.name)
    }
    key(state.integrationId, selected, challenge) {
        AppSettingsDialog(
            title = title,
            onDismissRequest = controller::close,
            modalClose = if (challenge == null || state.status == "complete") controller::close else null,
            actions = {
                if (back) {
                    AppSecondaryButton(onClick = controller::cancelMethod, enabled = !state.busy) {
                        Text(stringResource(R.string.back))
                    }
                } else if (challenge != null && state.status == "pending") {
                    AppSecondaryButton(onClick = controller::close) { Text(stringResource(R.string.cancel)) }
                }
                if ((manual || editing || redirect && code.isNotBlank()) && supported) {
                    AppPrimaryButton(onClick = submit, enabled = canSubmit) {
                        Text(stringResource(when {
                            manual || redirect -> R.string.server_settings_oauth_complete
                            command.isNotEmpty() -> R.string.provider_auth_run
                            else -> R.string.connect
                        }))
                    }
                } else if (state.error && challenge != null && state.status == "pending") {
                    AppPrimaryButton(onClick = controller::retryStatus, enabled = enabled) {
                        Text(stringResource(R.string.retry))
                    }
                }
            },
        ) {
            if (state.busy) LoadingLine(Modifier.fillMaxWidth())
            if (!connected) Text(stringResource(R.string.chat_server_disconnected))
            if (state.error) AuthError(state, enteringKey, manual || redirect && code.isNotBlank())
            state.message?.takeIf { it.isNotBlank() && it != challenge?.instructions }?.let { message ->
                SelectionContainer { Text(message, style = MaterialTheme.typography.bodyMedium) }
            }
            when {
                state.status == "complete" -> Text(stringResource(R.string.mcp_oauth_complete))
                challenge != null -> {
                    if (challenge.mode != "command" && !state.awaitingStatus) {
                        if (challenge.notice.isNotBlank()) Text(challenge.notice, style = MaterialTheme.typography.bodyMedium)
                        ProviderBrowserStep(challenge.instructions, challenge.url, manual, secondary = manual || redirect)
                    }
                    if (manual || redirect) {
                        if (redirect) Text(stringResource(R.string.provider_auth_redirect_hint), style = MaterialTheme.typography.bodySmall)
                        HardwareSubmitTextField(
                            code, { code = it }, Modifier.fillMaxWidth(),
                            submitEnabled = canSubmit, onSubmit = submit,
                            label = { Text(stringResource(if (redirect) R.string.provider_auth_redirect else R.string.mcp_oauth_code)) },
                            keyboardOptions = KeyboardOptions(
                                keyboardType = if (redirect) KeyboardType.Uri else KeyboardType.Ascii, autoCorrectEnabled = false,
                            ),
                            enabled = enabled,
                        )
                    }
                    if (!manual && !state.error && connected && !state.busy) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                            Text(
                                stringResource(if (challenge.mode == "command") R.string.provider_auth_command_wait else R.string.mcp_oauth_pending),
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                !supported -> Text(stringResource(R.string.question_unsupported_form))
                editing -> {
                    if (command.isNotEmpty()) SelectionContainer {
                        Text(command.joinToString(" ") { arg ->
                            if (arg.matches(Regex("[a-zA-Z0-9_./:=+-]+"))) arg else "'${arg.replace("'", "'\\''")}'"
                        }, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
                    }
                    if (enteringKey) HardwareSubmitTextField(
                        secret, { secret = it }, Modifier.fillMaxWidth(),
                        submitEnabled = canSubmit && fields.isEmpty(), onSubmit = submit,
                        placeholder = { Text(stringResource(R.string.server_settings_api_key_placeholder)) },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        enabled = enabled,
                    )
                    fields.forEachIndexed { index, field ->
                        val name = field.formText("key") ?: return@forEachIndexed
                        if (evaluation != null && name in evaluation.active && !field.formBool("hidden")) key(name) {
                            NativeFormField(
                                field, answers[index], enabled, name in evaluation.invalid && answers[index].isNotEmpty(),
                                onAnswer = { answers[index] = it },
                                submit = submit.takeIf {
                                    fields.size == 1 && field.formText("type") == "string" && field["options"] == null
                                },
                                externalLink = { ProviderBrowserLink(it) },
                                choice = { label, checked, description, multiple, toggle ->
                                    if (multiple) ServerSettingRow(
                                        title = label, subtitle = description, enabled = enabled,
                                        modifier = Modifier.toggleable(checked, enabled, Role.Checkbox) { toggle() },
                                        trailing = { Checkbox(checked, onCheckedChange = null, enabled = enabled) },
                                    ) else ServerSettingChoice(label, checked, enabled, description, toggle)
                                },
                            )
                        }
                    }
                }
                state.methods.isNotEmpty() -> ServerSettingCard(inDialog = true) {
                    state.methods.forEachIndexed { index, method ->
                        if (index > 0) ServerSettingDivider()
                        val label = when {
                            method.type == "key" && method.label.equals("key", ignoreCase = true) ->
                                stringResource(R.string.integration_api_key)
                            else -> method.label
                        }
                        AuthMethodRow(label, method.type, enabled) { controller.select(method) }
                    }
                }
                !state.busy -> {
                    if (!state.error) Text(stringResource(
                        if (state.target == IntegrationAuthTarget.MCP) R.string.mcp_auth_web_required
                        else R.string.integration_methods_unavailable,
                    ))
                    TextButton(onClick = controller::retryMethods, enabled = connected) { Text(stringResource(R.string.retry)) }
                }
            }
        }
    }
}

@Composable
private fun AuthError(state: McpOAuthUiState, enteringKey: Boolean, manual: Boolean) {
    if (state.availability?.allowsActions == false && state.status !in setOf("failed", "expired")) {
        ApiFeatureMessage(state.availability)
        return
    }
    val message = when {
        state.status in setOf("failed", "expired") -> R.string.provider_auth_retry
        enteringKey -> R.string.provider_auth_key_error
        state.challenge != null && !manual -> R.string.provider_auth_status_error
        else -> R.string.mcp_oauth_error
    }
    Text(stringResource(message), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
}

@Composable
internal fun AuthMethodRow(label: String, type: String, enabled: Boolean, onClick: () -> Unit) {
    ServerSettingRow(
        title = label,
        enabled = enabled,
        modifier = Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        icon = when (type) {
            "key", "api" -> Lucide.KeyRound
            "command" -> Lucide.Terminal
            else -> Lucide.Globe
        },
        trailing = {
            if (enabled) Icon(forwardChevronIcon(), null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        },
    )
}
