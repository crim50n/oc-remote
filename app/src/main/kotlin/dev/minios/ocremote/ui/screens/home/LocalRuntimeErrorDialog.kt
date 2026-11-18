package dev.minios.ocremote.ui.screens.home

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.LocalRuntimeIssue
import dev.minios.ocremote.domain.model.LocalRuntimeIssueReason
import dev.minios.ocremote.domain.model.LocalRuntimeIssueStage
import dev.minios.ocremote.ui.components.AppDialog

internal fun localRuntimeIssueLabel(issue: LocalRuntimeIssue): Int = when (issue.reason) {
    LocalRuntimeIssueReason.PERMISSION_DENIED -> R.string.local_runtime_probe_permission
    LocalRuntimeIssueReason.COMMAND_REFUSED -> R.string.local_issue_refused
    LocalRuntimeIssueReason.SERVICE_UNAVAILABLE -> R.string.local_issue_service_unavailable
    LocalRuntimeIssueReason.PROCESS_EXITED -> R.string.local_issue_process_exited
    LocalRuntimeIssueReason.VERSION_PROBE_FAILED, LocalRuntimeIssueReason.BINARY_MISSING -> R.string.local_issue_binary
    LocalRuntimeIssueReason.NO_ACKNOWLEDGEMENT -> R.string.local_issue_no_ack
    LocalRuntimeIssueReason.TIMEOUT -> R.string.local_runtime_start_timeout
    LocalRuntimeIssueReason.NOT_READY -> R.string.local_runtime_running_unreachable
    LocalRuntimeIssueReason.AUTHENTICATION -> R.string.local_runtime_auth_failed
    LocalRuntimeIssueReason.PORT_IN_USE -> R.string.local_runtime_port_in_use
    LocalRuntimeIssueReason.PROCESS_BUSY, LocalRuntimeIssueReason.PROCESS_UNAVAILABLE,
    LocalRuntimeIssueReason.AMBIGUOUS_PROCESS -> R.string.local_runtime_process_unavailable
    LocalRuntimeIssueReason.CONFIGURATION_CHANGED, LocalRuntimeIssueReason.CONTROLLER_CHANGED,
    LocalRuntimeIssueReason.VERSION_CHANGED, LocalRuntimeIssueReason.VERSION_MISMATCH -> R.string.local_runtime_maintenance_unavailable
    LocalRuntimeIssueReason.MALFORMED_CALLBACK, LocalRuntimeIssueReason.OUTPUT_TRUNCATED,
    LocalRuntimeIssueReason.INVALID_RECEIPT -> R.string.local_issue_invalid_result
    LocalRuntimeIssueReason.UNKNOWN -> R.string.local_issue_unknown
}

@Composable
internal fun LocalRuntimeErrorDialog(issue: LocalRuntimeIssue?, fallback: String?,
    onCheck: () -> Unit, onOpenTermux: () -> Unit, onDismiss: () -> Unit) {
    var details by remember(issue) { mutableStateOf(false) }
    AppDialog(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.local_runtime_error_title), style = MaterialTheme.typography.titleMedium)
            Text(issue?.let { stringResource(localRuntimeIssueLabel(it)) }
                ?: fallback ?: stringResource(R.string.local_issue_unknown), style = MaterialTheme.typography.bodyMedium)
            issue?.let {
                val stage = stringResource(when (it.stage) {
                    LocalRuntimeIssueStage.DISPATCH -> R.string.local_issue_stage_dispatch
                    LocalRuntimeIssueStage.CALLBACK -> R.string.local_issue_stage_callback
                    LocalRuntimeIssueStage.PROCESS_EXIT -> R.string.local_issue_stage_process
                    LocalRuntimeIssueStage.READINESS -> R.string.local_issue_stage_readiness
                })
                Text(stage, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                it.exitCode?.let { code -> Text(stringResource(R.string.local_issue_exit_code, code)) }
                it.httpStatus?.let { code -> Text(stringResource(R.string.local_issue_http_code, code)) }
                TextButton(onClick = { details = !details }) { Text(stringResource(R.string.local_runtime_diagnostics)) }
                if (details) SelectionContainer { Text(it.diagnostic(), style = MaterialTheme.typography.bodySmall) }
            }
            Text(stringResource(R.string.local_issue_next_step), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton(onClick = onCheck) { Text(stringResource(R.string.local_runtime_check)) }
            TextButton(onClick = onOpenTermux) { Text(stringResource(R.string.local_runtime_open_termux)) }
            TextButton(onClick = onDismiss, modifier = Modifier.align(androidx.compose.ui.Alignment.End)) {
                Text(stringResource(R.string.close))
            }
        }
    }
}
