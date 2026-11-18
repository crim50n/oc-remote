package dev.minios.ocremote.ui.screens.sessions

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
import dev.minios.ocremote.data.api.WorkspaceInfo
import dev.minios.ocremote.ui.components.AppDialog
import dev.minios.ocremote.ui.components.AppDialogActions
import dev.minios.ocremote.ui.components.AppDropdownMenu
import dev.minios.ocremote.ui.components.AppDropdownMenuItem

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LegacyWorkspaceDialog(state: LegacyWorkspaceUiState, connected: Boolean, manager: LegacyWorkspaceManager,
    onNewSession: (WorkspaceInfo) -> Unit,
) {
    var projectPicker by remember { mutableStateOf(false) }
    var type by remember(state.createId) { mutableStateOf(state.adapters.firstOrNull()?.type.orEmpty()) }
    var branch by remember(state.createId) { mutableStateOf("") }
    var extra by remember(state.createId) { mutableStateOf("") }
    var removing by remember { mutableStateOf<WorkspaceInfo?>(null) }
    var destination by remember { mutableStateOf<WorkspaceInfo?>(null) }
    var warping by remember { mutableStateOf(false) }
    var copyChanges by remember { mutableStateOf(false) }
    val enabled = connected && !state.loading && !state.working && state.availability?.allowsActions != false
    AppDialog(onDismissRequest = manager::close) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.legacy_workspaces_title), style = MaterialTheme.typography.titleLarge)
            Text(stringResource(R.string.legacy_workspaces_description), style = MaterialTheme.typography.bodySmall)
            if (!connected) Text(stringResource(R.string.chat_server_disconnected), color = MaterialTheme.colorScheme.error)
            if (state.loading || state.working) dev.minios.ocremote.ui.components.LoadingLine(Modifier.fillMaxWidth())
            if (state.error) {
                if (state.availability?.allowsActions == false) dev.minios.ocremote.ui.components.ApiFeatureMessage(state.availability)
                else Text(stringResource(R.string.legacy_workspaces_error), color = MaterialTheme.colorScheme.error)
            }
            when {
                removing != null -> {
                    Text(stringResource(R.string.legacy_workspaces_remove_confirm, removing!!.name ?: removing!!.id))
                    AppDialogActions(stringResource(R.string.cancel), stringResource(R.string.delete), onDismiss = { removing = null },
                        onConfirm = { removing?.let(manager::remove); removing = null }, confirmEnabled = enabled, destructiveConfirm = true)
                }
                warping -> {
                    Text(stringResource(R.string.legacy_workspaces_warp_confirm, destination?.name ?: stringResource(R.string.legacy_workspaces_local)))
                    Row {
                        Checkbox(copyChanges, { copyChanges = it }, enabled = enabled)
                        Text(stringResource(R.string.legacy_workspaces_copy_changes), style = MaterialTheme.typography.bodySmall)
                    }
                    AppDialogActions(stringResource(R.string.cancel), stringResource(R.string.legacy_workspaces_apply), onDismiss = { warping = false },
                        onConfirm = { manager.warp(destination, copyChanges); warping = false }, confirmEnabled = enabled)
                }
                state.creating -> {
                    FlowRow { state.adapters.forEach { adapter -> FilterChip(type == adapter.type, onClick = { type = adapter.type }, label = { Text(adapter.name) }, enabled = enabled) } }
                    state.adapters.firstOrNull { it.type == type }?.let { Text(it.description, style = MaterialTheme.typography.bodySmall) }
                    OutlinedTextField(branch, { branch = it }, Modifier.fillMaxWidth(), enabled = enabled, label = { Text(stringResource(R.string.worktree_branch)) })
                    OutlinedTextField(extra, { extra = it }, Modifier.fillMaxWidth(), enabled = enabled, label = { Text(stringResource(R.string.legacy_workspaces_options)) }, minLines = 2, maxLines = 8)
                    if (state.entries.any { it.id == state.createId }) Text(stringResource(R.string.legacy_workspaces_existing_attempt))
                    AppDialogActions(stringResource(R.string.cancel), stringResource(R.string.legacy_workspaces_create), onDismiss = manager::cancelCreate,
                        onConfirm = { manager.create(type, branch, extra) }, confirmEnabled = enabled && type.isNotBlank() && state.entries.none { it.id == state.createId })
                }
                else -> {
                    Box {
                        TextButton(onClick = { projectPicker = true }, enabled = enabled && state.session == null) { Text(state.project?.displayName ?: stringResource(R.string.worktree_choose_project)) }
                        AppDropdownMenu(projectPicker, { projectPicker = false }) { state.projects.forEach { project ->
                            AppDropdownMenuItem(text = { Text(project.displayName) }, onClick = { projectPicker = false; manager.selectProject(project) })
                        } }
                    }
                    OutlinedTextField(state.sourceWorkspace, manager::setSourceWorkspace, Modifier.fillMaxWidth(), enabled = enabled,
                        label = { Text(stringResource(R.string.legacy_workspaces_source)) }, singleLine = true)
                    if (state.entries.isEmpty() && !state.loading && !state.error) Text(stringResource(R.string.legacy_workspaces_empty))
                    if (state.session?.workspaceId != null) TextButton(onClick = { destination = null; copyChanges = false; warping = true }, enabled = enabled) { Text(stringResource(R.string.legacy_workspaces_local)) }
                    state.entries.forEach { workspace ->
                        HorizontalDivider()
                        Text(workspace.name ?: workspace.id, style = MaterialTheme.typography.titleSmall)
                        SelectionContainer { Text(workspace.id, style = MaterialTheme.typography.labelSmall) }
                        Text(workspace.type, style = MaterialTheme.typography.labelSmall)
                        state.statuses[workspace.id]?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        workspace.directory?.let { SelectionContainer { Text(it, style = MaterialTheme.typography.bodySmall) } }
                        workspace.branch?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        FlowRow {
                            if (state.session != null) TextButton(onClick = { destination = workspace; copyChanges = false; warping = true }, enabled = enabled && state.session.workspaceId != workspace.id) { Text(stringResource(R.string.legacy_workspaces_apply)) }
                            else TextButton(onClick = { onNewSession(workspace) }, enabled = enabled) { Text(stringResource(R.string.sessions_new)) }
                            TextButton(onClick = { removing = workspace }, enabled = enabled && state.session?.workspaceId != workspace.id) { Text(stringResource(R.string.delete)) }
                        }
                    }
                    TextButton(onClick = manager::beginCreate, enabled = enabled && state.adapters.isNotEmpty()) { Text(stringResource(R.string.legacy_workspaces_create)) }
                    TextButton(onClick = { manager.refresh(discover = true) }, enabled = enabled) { Text(stringResource(R.string.legacy_workspaces_sync)) }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = { manager.refresh() }, enabled = connected && !state.working && !state.loading) { Text(stringResource(R.string.usage_refresh)) }
                TextButton(onClick = manager::close) { Text(stringResource(R.string.close)) }
            }
        }
    }
}
