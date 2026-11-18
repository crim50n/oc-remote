package dev.minios.ocremote.ui.screens.server

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.ServerCredential
import dev.minios.ocremote.ui.components.AppDialog
import dev.minios.ocremote.ui.components.AppDialogActions

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CredentialsDialog(state: CredentialsUiState, connected: Boolean, viewModel: CredentialsViewModel) {
    var removing by remember { mutableStateOf<ServerCredential?>(null) }
    var filter by remember { mutableStateOf("") }
    val enabled = connected && !state.busy && state.availability?.allowsActions != false
    AppDialog(onDismissRequest = viewModel::close) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.credentials_title), style = MaterialTheme.typography.titleLarge)
            if (!connected) Text(stringResource(R.string.chat_server_disconnected), color = MaterialTheme.colorScheme.error)
            if (state.busy) dev.minios.ocremote.ui.components.LoadingLine(Modifier.fillMaxWidth())
            if (state.error) {
                if (state.availability?.allowsActions == false) dev.minios.ocremote.ui.components.ApiFeatureMessage(state.availability)
                else Text(stringResource(if (state.unsupported) R.string.credentials_unsupported else R.string.credentials_error), color = MaterialTheme.colorScheme.error)
                if (state.editing != null) TextButton(onClick = viewModel::refresh, enabled = connected && !state.busy) { Text(stringResource(R.string.usage_refresh)) }
            }
            if (state.editing != null) {
                Text(state.editing.integrationId, style = MaterialTheme.typography.labelSmall)
                dev.minios.ocremote.ui.components.HardwareSubmitTextField(state.label, viewModel::setLabel, Modifier.fillMaxWidth(), enabled = enabled,
                    onSubmit = viewModel::save, label = { Text(stringResource(R.string.credentials_label)) })
                AppDialogActions(stringResource(R.string.cancel), stringResource(R.string.server_save),
                    onDismiss = { viewModel.edit(null) }, onConfirm = viewModel::save, confirmEnabled = enabled)
            } else if (removing != null) {
                Text(stringResource(R.string.credentials_remove_confirm, removing!!.label))
                AppDialogActions(stringResource(R.string.cancel), stringResource(R.string.delete),
                    onDismiss = { removing = null }, onConfirm = { removing?.let(viewModel::remove); removing = null },
                    confirmEnabled = enabled, destructiveConfirm = true)
            } else {
                OutlinedTextField(filter, { filter = it }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text(stringResource(R.string.credentials_filter)) })
                if (state.entries.isEmpty() && !state.busy && !state.error) Text(stringResource(R.string.credentials_empty))
                state.entries.filter { it.integrationId.contains(filter, ignoreCase = true) || it.label.contains(filter, ignoreCase = true) }.forEach { credential ->
                    HorizontalDivider()
                    Text(credential.label, style = MaterialTheme.typography.titleSmall)
                    Text("${credential.integrationId} · ${credential.value.type}", style = MaterialTheme.typography.bodySmall)
                    if (credential.active) Text(stringResource(R.string.extensions_active), style = MaterialTheme.typography.labelSmall)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = { viewModel.activate(credential) }, enabled = enabled && !credential.active) { Text(stringResource(R.string.credentials_activate)) }
                        TextButton(onClick = { viewModel.edit(credential) }, enabled = enabled) { Text(stringResource(R.string.session_rename_button)) }
                        TextButton(onClick = { removing = credential }, enabled = enabled) { Text(stringResource(R.string.delete)) }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = viewModel::refresh, enabled = connected && !state.busy) { Text(stringResource(R.string.usage_refresh)) }
                    TextButton(onClick = viewModel::close) { Text(stringResource(R.string.close)) }
                }
            }
        }
    }
}
