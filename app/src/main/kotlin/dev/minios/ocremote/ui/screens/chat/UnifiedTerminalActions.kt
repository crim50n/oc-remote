package dev.minios.ocremote.ui.screens.chat

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.clickable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import dev.minios.ocremote.R
import dev.minios.ocremote.ui.components.AppDialog
import dev.minios.ocremote.ui.components.AppDialogActions
import dev.minios.ocremote.ui.components.AppDropdownMenuItem
import dev.minios.ocremote.ui.screens.terminal.PersistentPanel
import dev.minios.ocremote.ui.screens.terminal.PersistentTerminalUiState

@Composable
internal fun NewTerminalDialog(sessionAvailable: Boolean, onChoose: (TerminalKind) -> Unit, onDismiss: () -> Unit) {
    AppDialog(onDismissRequest = onDismiss) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.chat_terminal_new_tab), style = MaterialTheme.typography.titleMedium)
            listOf(TerminalKind.SESSION, TerminalKind.WORKSPACE).forEach { kind ->
                val enabled = kind == TerminalKind.WORKSPACE || sessionAvailable
                Column(Modifier.fillMaxWidth().clickable(enabled = enabled, role = Role.Button) { onChoose(kind) }
                    .heightIn(min = 64.dp).padding(12.dp)) {
                    Text(stringResource(if (kind == TerminalKind.SESSION) R.string.terminal_scope_session else R.string.terminal_scope_workspace),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else 0.38f))
                    Text(stringResource(if (kind == TerminalKind.SESSION) R.string.terminal_new_session_hint else R.string.terminal_new_workspace_hint),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            TextButton(onClick = onDismiss, modifier = Modifier.align(androidx.compose.ui.Alignment.End)) {
                Text(stringResource(R.string.cancel))
            }
        }
    }
}

@Composable
internal fun terminalViewerStatus(state: PersistentTerminalUiState): String? {
    if (state.inputEnabled && !state.replayTruncated && !state.error && !state.loading && !state.connecting) return null
    val status = stringResource(when {
        state.connectionBusy -> if (state.reconnecting) R.string.chat_terminal_reconnecting else R.string.persistent_connecting
        state.error -> R.string.persistent_error
        state.inputEnabled -> R.string.persistent_controller
        state.attached -> R.string.persistent_observer
        else -> R.string.persistent_viewer_disconnected
    })
    return if (state.replayTruncated && !state.connecting && !state.error) {
        stringResource(R.string.terminal_replay_gap_status, status)
    } else status
}

/** Reserves space above the viewport; terminal output never sits under a recovery control. */
@Composable
internal fun TerminalConnectionStatus(status: String?, tab: TerminalTabUi?, connected: Boolean,
    onRecover: (String) -> Unit, onOpen: (() -> Unit)? = null,
) {
    if (status == null) return
    Row(Modifier.fillMaxWidth().testTag("terminalConnectionStatusRow").padding(horizontal = 12.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (tab?.connectionBusy == true) dev.minios.ocremote.ui.components.ConnectionIndicator(Modifier.size(12.dp), strokeWidth = 1.5.dp,
            color = Color.LightGray)
        Text(status, Modifier.weight(1f).testTag("terminalViewerStatus")
            .then(if (onOpen != null) Modifier.clickable(onClick = onOpen) else Modifier),
            color = Color.LightGray, style = MaterialTheme.typography.labelSmall, maxLines = 2)
        if (tab != null && tab.recoveryAction != TerminalRecoveryAction.None) {
            TextButton(onClick = { onRecover(tab.id) }, enabled = connected,
                modifier = Modifier.testTag("terminalRecovery")) {
                Text(stringResource(terminalRecoveryLabel(tab.recoveryAction)))
            }
        }
    }
}

@Composable
internal fun ColumnScope.UnifiedTerminalMenuItems(
    state: PersistentTerminalUiState,
    connected: Boolean,
    additionalFeatures: Boolean,
    controller: UnifiedTerminalController,
    dismiss: () -> Unit,
    onRename: () -> Unit,
) {
    val manager = controller.persistent
    val enabled = connected && !state.connectionBusy
    if (state.selected != null) AppDropdownMenuItem(text = { Text(stringResource(R.string.session_rename_button)) },
        enabled = enabled, onClick = { dismiss(); onRename() })
    if (state.selected?.status == "running") {
        if (state.controller) AppDropdownMenuItem(text = { Text(stringResource(R.string.persistent_detach)) },
            enabled = enabled, onClick = { dismiss(); manager.detach() })
        else {
            AppDropdownMenuItem(text = { Text(stringResource(R.string.persistent_control)) },
                enabled = enabled, onClick = { dismiss(); manager.attach() })
            AppDropdownMenuItem(text = { Text(stringResource(R.string.persistent_takeover)) },
                enabled = enabled, onClick = { dismiss(); manager.attach(true) })
        }
    }
    AppDropdownMenuItem(text = { Text(stringResource(R.string.persistent_history_snapshot)) },
        enabled = connected && !state.working, onClick = { dismiss(); controller.diagnostics(PersistentPanel.HISTORY) })
    if (additionalFeatures) AppDropdownMenuItem(text = { Text(stringResource(R.string.persistent_session_events)) },
        enabled = connected && !state.working, onClick = { dismiss(); controller.diagnostics(PersistentPanel.LOG) })
    AppDropdownMenuItem(text = { Text(stringResource(R.string.usage_refresh)) },
        enabled = enabled, onClick = { dismiss(); manager.refresh() })
    HorizontalDivider()
}

internal data class TerminalRenameRequest(val title: String, val rename: (String?, () -> Unit) -> Unit)

@Composable
internal fun TerminalRenameDialog(request: TerminalRenameRequest, state: PersistentTerminalUiState,
    connected: Boolean, onDismiss: () -> Unit,
) {
    var title by remember(request) { mutableStateOf(request.title) }
    val enabled = connected && !state.working && !state.loading
    AppDialog(onDismissRequest = { if (!state.working) onDismiss() }) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.session_rename_button), style = MaterialTheme.typography.titleMedium)
            OutlinedTextField(title, { title = it }, Modifier.fillMaxWidth(), enabled = enabled,
                label = { Text(stringResource(R.string.persistent_name)) }, singleLine = true)
            if (state.error) Text(stringResource(if (state.renameUnavailable) R.string.persistent_rename_unavailable else R.string.persistent_error),
                color = MaterialTheme.colorScheme.error)
            TextButton(onClick = { request.rename(null, onDismiss) }, enabled = enabled) { Text(stringResource(R.string.persistent_title_reset)) }
            AppDialogActions(stringResource(R.string.cancel), stringResource(R.string.server_save),
                onDismiss = onDismiss, onConfirm = { request.rename(title, onDismiss) }, confirmEnabled = enabled && title.isNotBlank())
        }
    }
}

@Composable
internal fun TerminalRemovalDialog(tab: TerminalTabUi, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AppDialog(onDismissRequest = onDismiss) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.persistent_remove_terminal), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.persistent_remove_confirm, tab.title))
            AppDialogActions(stringResource(R.string.cancel), stringResource(R.string.delete),
                onDismiss = onDismiss, onConfirm = onConfirm, destructiveConfirm = true)
        }
    }
}
