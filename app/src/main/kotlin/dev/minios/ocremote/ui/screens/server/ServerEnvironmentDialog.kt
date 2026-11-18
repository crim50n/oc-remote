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
import dev.minios.ocremote.domain.model.ConsoleOrganization
import dev.minios.ocremote.ui.components.AppDialog
import dev.minios.ocremote.ui.components.AppDialogActions

@Composable
internal fun ServerEnvironmentDialog(state: ServerEnvironmentUiState, connected: Boolean, viewModel: ServerEnvironmentViewModel) {
    var selectedShell by remember { mutableStateOf<String?>(null) }
    var shellConfirmation by remember { mutableStateOf(false) }
    var selectedOrganization by remember { mutableStateOf<ConsoleOrganization?>(null) }
    val enabled = connected && !state.loading && !state.working && state.availability?.allowsActions != false
    AppDialog(onDismissRequest = viewModel::close) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.server_environment_title), style = MaterialTheme.typography.titleLarge)
            if (!connected) Text(stringResource(R.string.chat_server_disconnected), color = MaterialTheme.colorScheme.error)
            if (state.loading || state.working) dev.minios.ocremote.ui.components.LoadingLine(Modifier.fillMaxWidth())
            if (state.error) {
                if (state.availability?.allowsActions == false) dev.minios.ocremote.ui.components.ApiFeatureMessage(state.availability)
                else Text(stringResource(R.string.server_environment_error), color = MaterialTheme.colorScheme.error)
            }
            if (shellConfirmation) {
                Text(stringResource(R.string.server_shell_confirm, selectedShell ?: stringResource(R.string.server_shell_default)))
                AppDialogActions(stringResource(R.string.cancel), stringResource(R.string.server_save),
                    onDismiss = { shellConfirmation = false }, onConfirm = { viewModel.setShell(selectedShell); shellConfirmation = false }, confirmEnabled = enabled)
            } else if (selectedOrganization != null) {
                Text(stringResource(R.string.server_console_confirm, selectedOrganization!!.orgName))
                AppDialogActions(stringResource(R.string.cancel), stringResource(R.string.server_save),
                    onDismiss = { selectedOrganization = null }, onConfirm = { selectedOrganization?.let(viewModel::switchOrganization); selectedOrganization = null }, confirmEnabled = enabled)
            } else {
                state.shells?.let { settings ->
                    Text(stringResource(R.string.server_shell_limitations), style = MaterialTheme.typography.bodySmall)
                    Text(settings.effectiveShell ?: stringResource(R.string.server_shell_default), style = MaterialTheme.typography.labelLarge)
                    TextButton(onClick = { selectedShell = null; shellConfirmation = true }, enabled = enabled) { Text(stringResource(R.string.server_shell_default)) }
                    settings.options.forEach { option ->
                        TextButton(onClick = { selectedShell = option.path; shellConfirmation = true }, enabled = enabled && option.acceptable) {
                            Column(Modifier.fillMaxWidth()) {
                                Text(option.name)
                                Text(option.path, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
                if (state.v2 == false) {
                    Text(stringResource(R.string.server_console_organizations), style = MaterialTheme.typography.titleMedium)
                    if (state.organizations.isEmpty() && !state.loading && !state.error) Text(stringResource(R.string.server_console_empty))
                    state.organizations.forEach { organization ->
                        TextButton(onClick = { selectedOrganization = organization }, enabled = enabled && !organization.active) {
                            Column(Modifier.fillMaxWidth()) {
                                Text(organization.orgName)
                                Text(organization.accountEmail, style = MaterialTheme.typography.bodySmall)
                                if (organization.active) Text(stringResource(R.string.extensions_active), style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = viewModel::refresh, enabled = connected && !state.loading && !state.working) { Text(stringResource(R.string.usage_refresh)) }
                    TextButton(onClick = viewModel::close) { Text(stringResource(R.string.close)) }
                }
            }
        }
    }
}
