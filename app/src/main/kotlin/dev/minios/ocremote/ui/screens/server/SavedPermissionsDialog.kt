package dev.minios.ocremote.ui.screens.server

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.*
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.SavedPermission
import dev.minios.ocremote.ui.components.AppPrimaryButton
import dev.minios.ocremote.ui.components.AppSecondaryButton
import dev.minios.ocremote.ui.components.AppSettingsDialog
import dev.minios.ocremote.ui.components.HardwareSubmitTextField
import dev.minios.ocremote.ui.components.LoadingLine
import dev.minios.ocremote.ui.components.LocalSettingsDesktopLayout
import dev.minios.ocremote.ui.components.ServerConnectionBanner

@Composable
internal fun SavedPermissionsDialog(state: SavedPermissionsUiState, connected: Boolean, connecting: Boolean,
    onConnect: () -> Unit, onClose: () -> Unit, onProject: (String) -> Unit, onRefresh: () -> Unit,
    onEdit: (SavedPermission?) -> Unit, onSave: (String, String) -> Unit, onRemove: (SavedPermission) -> Unit,
    onAction: (String) -> Unit, onResource: (String) -> Unit,
) {
    val enabled = connected && !state.loading && !state.working
    val editing = state.editing
    val canSave = enabled && state.draftAction.isNotBlank() && state.draftResource.isNotBlank()
    val save = { if (canSave) onSave(state.draftAction, state.draftResource) }
    val cancelEdit = { if (!state.working) onEdit(null) }
    val closeManager = { if (!state.working) onClose() }
    val desktop = LocalSettingsDesktopLayout.current
    val refresh: @Composable () -> Unit = {
        TextButton(onClick = onRefresh, enabled = enabled) { Text(stringResource(R.string.usage_refresh)) }
    }
    val editorActions: @Composable () -> Unit = {
        AppSecondaryButton(onClick = cancelEdit, enabled = !state.working) {
            Text(stringResource(R.string.cancel))
        }
        AppPrimaryButton(onClick = save, enabled = canSave) {
            Text(stringResource(R.string.workspace_save_file))
        }
    }
    AppSettingsDialog(
        title = stringResource(R.string.saved_permissions_title),
        onDismissRequest = if (editing == null) closeManager else cancelEdit,
        horizontalContentPadding = 16.dp,
        actions = when {
            editing != null -> editorActions
            !desktop -> refresh
            else -> null
        },
        modalClose = if (editing == null) closeManager else null,
        modalCloseEnabled = !state.working,
    ) {
        if (!connected) ServerConnectionBanner(connecting, onConnect)
        if (state.loading || state.working) LoadingLine(Modifier.fillMaxWidth())
        if (state.error) Text(stringResource(if (state.conflict) R.string.saved_permissions_conflict else R.string.saved_permissions_error),
            color = MaterialTheme.colorScheme.error)
        if (editing != null) {
            ServerSettingNote(editing.projectId)
            HardwareSubmitTextField(state.draftAction, onAction, Modifier.fillMaxWidth(), enabled = enabled,
                submitEnabled = canSave, onSubmit = save,
                label = { Text(stringResource(R.string.saved_permissions_action)) })
            HardwareSubmitTextField(state.draftResource, onResource, Modifier.fillMaxWidth(), enabled = enabled,
                submitEnabled = canSave, onSubmit = save,
                label = { Text(stringResource(R.string.saved_permissions_resource)) })
        } else {
            OutlinedTextField(state.projectId, onProject, Modifier.fillMaxWidth(), enabled = connected && !state.working,
                singleLine = true, label = { Text(stringResource(R.string.saved_permissions_project)) })
            if (desktop) refresh()
            when {
                state.unsupported -> Text(stringResource(R.string.saved_permissions_unsupported))
                state.loaded && state.permissions.isEmpty() -> Text(stringResource(R.string.saved_permissions_empty))
            }
            state.permissions.forEach { permission ->
                ServerSettingCard(inDialog = true) {
                    Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(permission.action, style = MaterialTheme.typography.titleMedium)
                            Text(permission.resource, style = MaterialTheme.typography.bodyMedium)
                            ServerSettingNote(permission.projectId)
                        }
                        IconButton(onClick = { onEdit(permission) }, enabled = enabled) {
                            Icon(Lucide.Pencil, stringResource(R.string.saved_permissions_action))
                        }
                        IconButton(onClick = { onRemove(permission) }, enabled = enabled) {
                            Icon(Lucide.Trash2, stringResource(R.string.delete), tint = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        }
    }
}
