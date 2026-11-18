package dev.minios.ocremote.ui.screens.server

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.*
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.SavedPermission
import dev.minios.ocremote.ui.components.AppDialog
import dev.minios.ocremote.ui.components.AppDialogActions
import dev.minios.ocremote.ui.components.ServerConnectionBanner

@Composable
internal fun SavedPermissionsDialog(state: SavedPermissionsUiState, connected: Boolean, connecting: Boolean,
    onConnect: () -> Unit, onClose: () -> Unit, onProject: (String) -> Unit, onRefresh: () -> Unit,
    onEdit: (SavedPermission?) -> Unit, onSave: (String, String) -> Unit, onRemove: (SavedPermission) -> Unit,
    onAction: (String) -> Unit, onResource: (String) -> Unit,
) {
    val enabled = connected && !state.loading && !state.working
    AppDialog(onDismissRequest = onClose) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.saved_permissions_title), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                IconButton(onClick = onClose) { Icon(Lucide.X, stringResource(R.string.close)) }
            }
            if (!connected) ServerConnectionBanner(connecting, onConnect)
            if (state.loading || state.working) dev.minios.ocremote.ui.components.LoadingLine(Modifier.fillMaxWidth())
            if (state.error) Text(stringResource(if (state.conflict) R.string.saved_permissions_conflict else R.string.saved_permissions_error),
                color = MaterialTheme.colorScheme.error)
            if (state.editing != null) {
                val canSave = enabled && state.draftAction.isNotBlank() && state.draftResource.isNotBlank()
                val save = { if (canSave) onSave(state.draftAction, state.draftResource) }
                Text(state.editing.projectId, style = MaterialTheme.typography.bodySmall)
                dev.minios.ocremote.ui.components.HardwareSubmitTextField(state.draftAction, onAction, Modifier.fillMaxWidth(), enabled = enabled,
                    submitEnabled = canSave, onSubmit = save,
                    label = { Text(stringResource(R.string.saved_permissions_action)) })
                dev.minios.ocremote.ui.components.HardwareSubmitTextField(state.draftResource, onResource, Modifier.fillMaxWidth(), enabled = enabled,
                    submitEnabled = canSave, onSubmit = save,
                    label = { Text(stringResource(R.string.saved_permissions_resource)) })
                AppDialogActions(stringResource(R.string.cancel), stringResource(R.string.workspace_save_file),
                    onDismiss = { onEdit(null) }, onConfirm = save, confirmEnabled = canSave)
            } else {
                OutlinedTextField(state.projectId, onProject, Modifier.fillMaxWidth(), enabled = connected && !state.working,
                    singleLine = true, label = { Text(stringResource(R.string.saved_permissions_project)) })
                TextButton(onClick = onRefresh, enabled = enabled) { Text(stringResource(R.string.usage_refresh)) }
                when {
                    state.unsupported -> Text(stringResource(R.string.saved_permissions_unsupported))
                    state.loaded && state.permissions.isEmpty() -> Text(stringResource(R.string.saved_permissions_empty))
                }
                state.permissions.forEach { permission ->
                    HorizontalDivider()
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(permission.action, style = MaterialTheme.typography.titleSmall)
                            Text(permission.resource, style = MaterialTheme.typography.bodyMedium)
                            Text(permission.projectId, style = MaterialTheme.typography.bodySmall)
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
