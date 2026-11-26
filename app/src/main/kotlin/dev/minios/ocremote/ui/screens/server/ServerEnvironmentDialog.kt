package dev.minios.ocremote.ui.screens.server

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.*
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.ConsoleOrganization
import dev.minios.ocremote.domain.model.ServerShellOption
import dev.minios.ocremote.ui.components.ApiFeatureMessage
import dev.minios.ocremote.ui.components.AppDialog
import dev.minios.ocremote.ui.components.AppDialogActions
import dev.minios.ocremote.ui.components.LoadingLine

@Composable
internal fun ServerEnvironmentDialog(state: ServerEnvironmentUiState, connected: Boolean, viewModel: ServerEnvironmentViewModel) {
    ServerEnvironmentDialog(state, connected, viewModel::close, viewModel::refresh,
        viewModel::setShell, viewModel::switchOrganization)
}

@Composable
internal fun ServerEnvironmentDialog(
    state: ServerEnvironmentUiState,
    connected: Boolean,
    onClose: () -> Unit,
    onRefresh: () -> Unit,
    onSetShell: (String?) -> Unit,
    onSwitchOrganization: (ConsoleOrganization) -> Unit,
) {
    var selectedShell by remember { mutableStateOf<ServerShellOption?>(null) }
    var shellConfirmation by remember { mutableStateOf(false) }
    var organization by remember { mutableStateOf<ConsoleOrganization?>(null) }
    val enabled = connected && !state.loading && !state.working && state.availability?.allowsActions != false
    val confirming = shellConfirmation || organization != null

    AppDialog(onDismissRequest = onClose) {
        Column(Modifier.fillMaxWidth().padding(14.dp)) {
            ServerSettingDialogHeader(stringResource(R.string.server_environment_title), onClose) {
                if (!confirming) IconButton(onClick = onRefresh, enabled = connected && !state.loading && !state.working) {
                    Icon(Lucide.RefreshCw, stringResource(R.string.usage_refresh), Modifier.size(20.dp))
                }
            }
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!connected) ServerSettingNote(stringResource(R.string.chat_server_disconnected), color = MaterialTheme.colorScheme.error)
                if (state.loading || state.working) LoadingLine(Modifier.fillMaxWidth())
                if (state.error) {
                    if (state.availability?.allowsActions == false) ApiFeatureMessage(state.availability)
                    else ServerSettingNote(stringResource(R.string.server_environment_error), color = MaterialTheme.colorScheme.error)
                }
                when {
                    shellConfirmation -> {
                        Text(stringResource(R.string.server_shell_confirm,
                            selectedShell?.name ?: stringResource(R.string.server_shell_default)), style = MaterialTheme.typography.bodyMedium)
                        selectedShell?.let { SelectionContainer { ServerSettingNote(it.path) } }
                        ServerSettingNote(stringResource(R.string.server_shell_limitations))
                        AppDialogActions(stringResource(R.string.cancel), stringResource(R.string.server_save),
                            onDismiss = { shellConfirmation = false },
                            onConfirm = { onSetShell(selectedShell?.path); shellConfirmation = false },
                            confirmEnabled = enabled)
                    }
                    organization != null -> {
                        Text(stringResource(R.string.server_console_confirm, organization!!.orgName), style = MaterialTheme.typography.bodyMedium)
                        AppDialogActions(stringResource(R.string.cancel), stringResource(R.string.server_save),
                            onDismiss = { organization = null },
                            onConfirm = { organization?.let(onSwitchOrganization); organization = null },
                            confirmEnabled = enabled)
                    }
                    else -> {
                        state.shells?.let { shells ->
                            var expanded by remember { mutableStateOf(false) }
                            ServerSettingCard(inDialog = true) {
                                ServerSettingRow(stringResource(R.string.tool_shell), icon = Lucide.Terminal, heading = true)
                                ServerSettingDivider()
                                Column(Modifier.selectableGroup()) {
                                    ShellChoice(stringResource(R.string.server_shell_default), shells.effectiveShell == null, enabled) {
                                        selectedShell = null; shellConfirmation = true
                                    }
                                    if (shells.effectiveShell != null && shells.options.none { it.path == shells.effectiveShell }) {
                                        ServerSettingDivider()
                                        ShellChoice(shellName(shells.effectiveShell), selected = true, enabled = false) {}
                                    }
                                    val duplicates = shells.options.groupingBy(ServerShellOption::name).eachCount()
                                    shells.options.forEach { option ->
                                        ServerSettingDivider()
                                        ShellChoice(option.name.ifBlank { shellName(option.path) }, option.path == shells.effectiveShell,
                                            enabled && option.acceptable, option.path.takeIf { duplicates[option.name] != 1 }) {
                                            selectedShell = option; shellConfirmation = true
                                        }
                                    }
                                }
                                ServerSettingDivider()
                                ServerSettingDisclosure(stringResource(R.string.local_runtime_error_details), expanded, { expanded = !expanded }, Lucide.Info)
                                if (expanded) {
                                    Column(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 12.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        ServerSettingNote(stringResource(R.string.server_shell_limitations))
                                        SelectionContainer {
                                            ServerSettingNote((listOfNotNull(shells.effectiveShell) + shells.options.map { it.path })
                                                .distinct().joinToString("\n"))
                                        }
                                    }
                                }
                            }
                        }
                        if (state.v2 == false) {
                            ServerSettingCard(inDialog = true) {
                                ServerSettingRow(stringResource(R.string.server_console_organizations), icon = Lucide.Building2, heading = true)
                                if (state.organizations.isEmpty() && !state.loading && !state.error) {
                                    ServerSettingNote(stringResource(R.string.server_console_empty), Modifier.padding(horizontal = 14.dp, vertical = 8.dp))
                                }
                                Column(Modifier.selectableGroup()) {
                                    state.organizations.forEach { item ->
                                        ServerSettingDivider()
                                        ShellChoice(item.orgName, item.active, enabled && !item.active, item.accountEmail) {
                                            organization = item
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun shellName(path: String) = path.substringAfterLast('/').substringAfterLast('\\').ifBlank { path }

@Composable
private fun ShellChoice(title: String, selected: Boolean, enabled: Boolean, subtitle: String? = null, onClick: () -> Unit) {
    ServerSettingRow(
        title = title,
        subtitle = subtitle,
        modifier = Modifier.selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick),
        enabled = selected || enabled,
        trailing = {
            if (selected) Icon(Lucide.Check, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
        },
    )
}
