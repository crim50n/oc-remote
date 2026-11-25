package dev.minios.ocremote.ui.screens.server

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.*
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.ConsoleOrganization
import dev.minios.ocremote.domain.model.ServerShellOption
import dev.minios.ocremote.ui.components.ApiFeatureMessage
import dev.minios.ocremote.ui.components.AppPrimaryButton
import dev.minios.ocremote.ui.components.AppSecondaryButton
import dev.minios.ocremote.ui.components.AppSettingsDialog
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
    AppSettingsDialog(
        title = stringResource(R.string.server_environment_title),
        onDismissRequest = onClose,
        horizontalContentPadding = 16.dp,
        actions = {
            when {
                shellConfirmation -> {
                    AppSecondaryButton(onClick = { shellConfirmation = false }) { Text(stringResource(R.string.cancel)) }
                    AppPrimaryButton(onClick = { onSetShell(selectedShell?.path); shellConfirmation = false }, enabled = enabled) {
                        Text(stringResource(R.string.server_save))
                    }
                }
                organization != null -> {
                    AppSecondaryButton(onClick = { organization = null }) { Text(stringResource(R.string.cancel)) }
                    AppPrimaryButton(onClick = { organization?.let(onSwitchOrganization); organization = null }, enabled = enabled) {
                        Text(stringResource(R.string.server_save))
                    }
                }
                else -> IconButton(onClick = onRefresh, enabled = connected && !state.loading && !state.working) {
                    Icon(Lucide.RefreshCw, stringResource(R.string.usage_refresh), Modifier.size(20.dp))
                }
            }
            IconButton(onClick = onClose) { Icon(Lucide.X, stringResource(R.string.close), Modifier.size(20.dp)) }
        },
    ) {
        if (!connected) ServerSettingNote(stringResource(R.string.chat_server_disconnected), color = MaterialTheme.colorScheme.error)
        if (state.loading || state.working) LoadingLine(Modifier.fillMaxWidth())
        if (state.error) {
            if (state.availability?.allowsActions == false) ApiFeatureMessage(state.availability)
            else ServerSettingNote(stringResource(R.string.server_environment_error), color = MaterialTheme.colorScheme.error)
        }
        val pendingOrganization = organization
        when {
            shellConfirmation -> {
                Text(stringResource(R.string.server_shell_confirm,
                    selectedShell?.name ?: stringResource(R.string.server_shell_default)), style = MaterialTheme.typography.bodyMedium)
                selectedShell?.let { SelectionContainer { ServerSettingNote(it.path) } }
                ServerSettingNote(stringResource(R.string.server_shell_limitations))
            }
            pendingOrganization != null -> {
                Text(stringResource(R.string.server_console_confirm, pendingOrganization.orgName), style = MaterialTheme.typography.bodyMedium)
            }
            else -> {
                state.shells?.let { shells ->
                    var expanded by remember { mutableStateOf(false) }
                    ServerSettingCard(inDialog = true) {
                        ServerSettingRow(stringResource(R.string.tool_shell), icon = Lucide.Terminal, heading = true)
                        ServerSettingDivider()
                        Column(Modifier.selectableGroup()) {
                            ServerSettingChoice(stringResource(R.string.server_shell_default), shells.effectiveShell == null, enabled) {
                                selectedShell = null; shellConfirmation = true
                            }
                            if (shells.effectiveShell != null && shells.options.none { it.path == shells.effectiveShell }) {
                                ServerSettingDivider()
                                ServerSettingChoice(shellName(shells.effectiveShell), selected = true, enabled = false) {}
                            }
                            val duplicates = shells.options.groupingBy(ServerShellOption::name).eachCount()
                            shells.options.forEach { option ->
                                ServerSettingDivider()
                                ServerSettingChoice(option.name.ifBlank { shellName(option.path) }, option.path == shells.effectiveShell,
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
                                ServerSettingChoice(item.orgName, item.active, enabled && !item.active, item.accountEmail) {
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

private fun shellName(path: String) = path.substringAfterLast('/').substringAfterLast('\\').ifBlank { path }
