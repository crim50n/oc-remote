package dev.minios.ocremote.ui.screens.server

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.minios.ocremote.R
import dev.minios.ocremote.data.api.nativeFormExternalUrl
import dev.minios.ocremote.data.api.supportsNativeForm
import dev.minios.ocremote.data.api.v2FormAnswer
import dev.minios.ocremote.ui.components.AppPrimaryButton
import dev.minios.ocremote.ui.components.AppSecondaryButton
import dev.minios.ocremote.ui.components.AppSettingsDialog
import dev.minios.ocremote.ui.screens.chat.NativeFormCard
import dev.minios.ocremote.ui.screens.chat.TerminalKeyboardInput
import kotlinx.serialization.json.*

@Composable
internal fun McpOAuthDialog(state: McpOAuthUiState, controller: McpOAuthController, connected: Boolean) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val uri = LocalUriHandler.current
    val clipboard = LocalClipboardManager.current
    var linkError by remember(state.challenge) { mutableStateOf(false) }
    var code by remember(state.challenge) { mutableStateOf("") }
    var secret by remember(state.selected) { mutableStateOf("") }
    DisposableEffect(lifecycle, connected) {
        fun update() = controller.setActive(connected && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
        val observer = LifecycleEventObserver { _, _ -> update() }
        lifecycle.addObserver(observer); update()
        onDispose { lifecycle.removeObserver(observer); controller.setActive(false) }
    }
    LaunchedEffect(state.status) { if (state.status == "complete") { code = ""; secret = "" } }
    val challenge = state.challenge
    val selected = state.selected
    val enteringKey = challenge == null && selected?.let { it.type == "key" && it.form.isNullOrEmpty() } == true
    val submittingChallenge = challenge?.takeIf { state.status == "pending" && it.mode != "command" }
    val authActions: (@Composable () -> Unit)? = if (!enteringKey && submittingChallenge == null) null else {
        {
            if (enteringKey) {
                AppSecondaryButton(onClick = { controller.cancelMethod() }, enabled = !state.busy) { Text(stringResource(R.string.cancel)) }
                AppPrimaryButton(onClick = { controller.begin(null, key = secret) }, enabled = connected && !state.busy && secret.isNotBlank()) {
                    Text(stringResource(R.string.question_submit))
                }
            }
            if (submittingChallenge != null) {
                AppPrimaryButton(onClick = { controller.complete(code) },
                    enabled = connected && !state.busy && (code.isNotBlank() || submittingChallenge.mode == "auto")) {
                    Text(stringResource(R.string.question_submit))
                }
            }
        }
    }
    AppSettingsDialog(
        title = state.name,
        onDismissRequest = controller::close,
        actions = authActions,
        modalClose = controller::close,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (state.busy) dev.minios.ocremote.ui.components.LoadingLine(Modifier.fillMaxWidth())
            if (!connected) Text(stringResource(R.string.chat_server_disconnected))
            if (state.error) {
                if (state.availability?.allowsActions == false) dev.minios.ocremote.ui.components.ApiFeatureMessage(state.availability)
                else Text(stringResource(R.string.mcp_oauth_error), color = MaterialTheme.colorScheme.error)
            }
            state.message?.let { message -> androidx.compose.foundation.text.selection.SelectionContainer { Text(message) } }
            if (challenge != null) {
                if (challenge.instructions.isNotBlank()) Text(challenge.instructions)
                nativeFormExternalUrl(challenge.url)?.let { url ->
                    TextButton(onClick = { linkError = runCatching { uri.openUri(url) }.isFailure }) { Text(stringResource(R.string.form_open_external)) }
                    if (linkError) {
                        Text(stringResource(R.string.websearch_open_error), color = MaterialTheme.colorScheme.error)
                        TextButton(onClick = { clipboard.setText(AnnotatedString(url)) }) { Text(stringResource(R.string.chat_copy)) }
                    }
                }
                Text(stringResource(when (state.status) {
                    "complete" -> R.string.mcp_oauth_complete
                    "expired", "failed" -> R.string.mcp_oauth_failed
                    else -> R.string.mcp_oauth_pending
                }))
                if (state.status == "pending") {
                    if (challenge.mode !in setOf("auto", "command")) TerminalKeyboardInput {
                        dev.minios.ocremote.ui.components.HardwareSubmitTextField(code, { code = it }, Modifier.fillMaxWidth(),
                            submitEnabled = connected && !state.busy && code.isNotBlank(), onSubmit = { controller.complete(code) },
                            label = { Text(stringResource(R.string.mcp_oauth_code)) }, enabled = connected && !state.busy)
                    }
                }
            } else {
                if (selected?.type == "key") dev.minios.ocremote.ui.components.HardwareSubmitTextField(secret, { secret = it }, Modifier.fillMaxWidth(),
                    submitEnabled = connected && !state.busy && secret.isNotBlank() && selected.form.isNullOrEmpty(),
                    onSubmit = { controller.begin(null, key = secret) },
                    label = { Text(stringResource(R.string.integration_api_key)) },
                    visualTransformation = PasswordVisualTransformation(), enabled = connected && !state.busy)
                if (selected?.form?.isNotEmpty() == true) {
                    val form = buildJsonObject { put("id", selected.id); put("title", selected.label); put("fields", selected.form) }
                    if (supportsNativeForm(form)) TerminalKeyboardInput {
                        NativeFormCard(form, "", onSubmit = { answers, done ->
                            controller.begin(v2FormAnswer(form, answers, canonical = true), done, secret.takeIf { selected.type == "key" })
                        }, onReject = { done -> controller.cancelMethod(); done(true) }, singleCodeSubmit = true)
                    } else Text(stringResource(R.string.question_unsupported_form))
                } else if (!enteringKey) state.methods.forEach { method ->
                    TextButton(onClick = { controller.select(method) }, enabled = connected && !state.busy &&
                        method.type in setOf("key", "oauth", "external", "command")) { Text(method.label) }
                }
                if (!state.busy && state.methods.isEmpty()) Text(stringResource(
                    if (state.target == IntegrationAuthTarget.MCP) R.string.mcp_auth_web_required
                    else R.string.integration_methods_unavailable))
                if (state.error || state.methods.isEmpty()) TextButton(onClick = controller::retryMethods,
                    enabled = connected && !state.busy) { Text(stringResource(R.string.retry)) }
            }
        }
    }
}
