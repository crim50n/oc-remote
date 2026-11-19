package dev.minios.ocremote.ui.screens.server

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.R
import dev.minios.ocremote.data.voice.VoiceApprovalRequest

/** Always visible and user-operated: no automatic acceptance from a model response. */
@Composable
internal fun VoiceApprovalDialog(request: VoiceApprovalRequest, onDecision: (Boolean) -> Unit) {
    AlertDialog(
        modifier = Modifier.testTag("voiceUserApprovalDialog"),
        onDismissRequest = { onDecision(false) },
        title = { Text(stringResource(R.string.permission_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(request.operation, fontWeight = FontWeight.Bold)
                Text(request.details)
                Text("Server: " + request.serverId.take(80))
                Text("Session: " + request.sessionId.take(80))
                Text("Request: " + request.requestId.take(80))
                if (request.operation == "always") {
                    Text(stringResource(R.string.permission_always_confirm_message))
                }
            }
        },
        confirmButton = {
            TextButton(
                modifier = Modifier.testTag("voiceApprovalConfirm"),
                onClick = { onDecision(true) },
            ) { Text(stringResource(R.string.question_submit)) }
        },
        dismissButton = {
            TextButton(
                modifier = Modifier.testTag("voiceApprovalCancel"),
                onClick = { onDecision(false) },
            ) { Text(stringResource(R.string.cancel)) }
        },
    )
}
