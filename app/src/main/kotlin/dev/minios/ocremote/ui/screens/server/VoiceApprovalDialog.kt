package dev.minios.ocremote.ui.screens.server

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.R
import dev.minios.ocremote.data.voice.VoiceApprovalRequest
import dev.minios.ocremote.ui.components.AppPrimaryButton
import dev.minios.ocremote.ui.components.AppSecondaryButton
import dev.minios.ocremote.ui.components.AppSettingsDialog

/** Always visible and user-operated: no automatic acceptance from a model response. */
@Composable
internal fun VoiceApprovalDialog(request: VoiceApprovalRequest, onDecision: (Boolean) -> Unit) {
    val interrupt = request.operation == "interrupt_session"
    val always = request.operation == "always"
    AppSettingsDialog(
        title = stringResource(when (request.operation) {
            "interrupt_session" -> R.string.chat_abort
            "send_call_log" -> R.string.diagnostics_share
            "always" -> R.string.permission_always_confirm_title
            else -> R.string.permission_title
        }),
        modifier = Modifier.testTag("voiceUserApprovalDialog"),
        onDismissRequest = { onDecision(false) },
        bodySpacing = 8.dp,
        actions = {
            AppSecondaryButton(
                modifier = Modifier.testTag("voiceApprovalCancel"),
                onClick = { onDecision(false) },
            ) { Text(stringResource(R.string.cancel)) }
            AppPrimaryButton(
                modifier = Modifier.testTag("voiceApprovalConfirm"),
                onClick = { onDecision(true) },
                destructive = interrupt || always,
            ) {
                Text(stringResource(when (request.operation) {
                    "interrupt_session" -> R.string.chat_abort
                    "send_call_log" -> R.string.diagnostics_share
                    "always" -> R.string.permission_allow_always
                    "once" -> R.string.permission_allow_once
                    "reject" -> R.string.permission_deny
                    else -> R.string.question_submit
                }))
            }
        },
    ) {
        if (!interrupt) Text(request.operation, fontWeight = FontWeight.Bold)
        if (interrupt || always) {
            Text(
                stringResource(
                    if (interrupt) R.string.voice_interrupt_warning else R.string.permission_always_confirm_message,
                ),
                color = MaterialTheme.colorScheme.error,
            )
        }
        Text(stringResource(R.string.details_ux_server, request.serverId))
        Text(stringResource(R.string.side_question_session, request.sessionId))
        if (!interrupt) {
            Text(stringResource(R.string.voice_backend_answer_request, request.requestId))
            Text(request.details)
        }
    }
}
