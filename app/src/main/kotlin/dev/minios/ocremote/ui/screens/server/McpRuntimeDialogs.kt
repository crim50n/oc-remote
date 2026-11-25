package dev.minios.ocremote.ui.screens.server

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.*
import dev.minios.ocremote.R
import dev.minios.ocremote.ui.components.AppPrimaryButton
import dev.minios.ocremote.ui.components.AppSecondaryButton
import dev.minios.ocremote.ui.components.AppSettingsDialog
import dev.minios.ocremote.ui.components.AppSettingsDialogLayout
import dev.minios.ocremote.ui.screens.chat.TerminalKeyboardInput

@Composable
internal fun McpRuntimeDialog(state: ServerMcpUiState, connected: Boolean, onDismiss: () -> Unit,
    onApply: (String, Boolean, String, String) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var remote by remember { mutableStateOf(true) }
    var target by remember(remote) { mutableStateOf("") }
    var extras by remember(remote) { mutableStateOf("{}") }
    val enabled = connected && state.loadingName == null
    val canApply = enabled && name.isNotBlank() && target.isNotBlank()
    val apply = { if (canApply) onApply(name, remote, target, extras) }
    AppSettingsDialog(
        title = stringResource(R.string.mcp_runtime_add),
        onDismissRequest = onDismiss,
        actions = {
            AppSecondaryButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
            AppPrimaryButton(onClick = apply, enabled = canApply) { Text(stringResource(R.string.server_mcp_connect)) }
        },
    ) {
        ServerSettingNote(stringResource(R.string.mcp_runtime_description))
        if (state.loadingName != null) dev.minios.ocremote.ui.components.LoadingLine(Modifier.fillMaxWidth())
        if (state.runtimeInvalid) Text(stringResource(R.string.mcp_runtime_invalid), color = MaterialTheme.colorScheme.error)
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        dev.minios.ocremote.ui.components.HardwareSubmitTextField(name, { name = it }, Modifier.fillMaxWidth(), enabled = enabled,
            submitEnabled = canApply, onSubmit = apply,
            label = { Text(stringResource(R.string.mcp_runtime_name)) })
        ServerSettingCard(inDialog = true) {
            Column(Modifier.selectableGroup()) {
                listOf(true to R.string.mcp_runtime_remote, false to R.string.mcp_runtime_local).forEach { (value, label) ->
                    if (!value) ServerSettingDivider()
                    ServerSettingChoice(
                        title = stringResource(label),
                        selected = remote == value,
                        enabled = enabled,
                    ) { remote = value }
                }
            }
        }
        TerminalKeyboardInput {
            OutlinedTextField(target, { target = it }, Modifier.fillMaxWidth(), enabled = enabled,
                label = { Text(stringResource(if (remote) R.string.mcp_runtime_url else R.string.mcp_runtime_command)) },
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false), maxLines = 4)
            OutlinedTextField(extras, { extras = it }, Modifier.fillMaxWidth(), enabled = enabled,
                label = { Text(stringResource(if (remote) R.string.mcp_runtime_headers else R.string.mcp_runtime_environment)) },
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false), maxLines = 6)
        }
    }
}

@Composable
internal fun McpResourcesDialog(state: ServerMcpUiState, connected: Boolean, onDismiss: () -> Unit, onRefresh: () -> Unit) {
    AppSettingsDialogLayout(
        title = stringResource(R.string.mcp_resources_title),
        onDismissRequest = onDismiss,
        actions = {
            IconButton(onClick = onRefresh, enabled = connected && !state.resourcesLoading) {
                Icon(Lucide.RefreshCw, stringResource(R.string.usage_refresh))
            }
            IconButton(onClick = onDismiss) { Icon(Lucide.X, stringResource(R.string.close)) }
        },
    ) {
        val resources = state.resources
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
            contentPadding = PaddingValues(horizontal = 24.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (state.directory.isNotBlank()) item { ServerSettingNote(state.directory) }
            if (!connected) item {
                ServerSettingNote(stringResource(R.string.chat_server_disconnected), color = MaterialTheme.colorScheme.error)
            }
            if (state.resourcesLoading) item { dev.minios.ocremote.ui.components.LoadingLine(Modifier.fillMaxWidth()) }
            if (state.resourcesError) item {
                ServerSettingNote(stringResource(R.string.mcp_resources_error), color = MaterialTheme.colorScheme.error)
            }
            if (resources != null && resources.resources.isEmpty() && resources.templates.isEmpty()) item {
                ServerSettingNote(stringResource(R.string.mcp_resources_empty))
            }
            items(resources?.resources.orEmpty()) { resource ->
                ResourceDetails(resource.server, resource.name, resource.uri, resource.description, resource.mimeType)
            }
            if (!resources?.templates.isNullOrEmpty()) item {
                Text(stringResource(R.string.mcp_resources_templates), style = MaterialTheme.typography.titleMedium)
            }
            items(resources?.templates.orEmpty()) { template ->
                ResourceDetails(template.server, template.name, template.uriTemplate, template.description, template.mimeType)
            }
        }
    }
}

@Composable
private fun ResourceDetails(server: String, name: String, uri: String, description: String?, mime: String?) {
    val clipboard = LocalClipboardManager.current
    ServerSettingCard(inDialog = true) {
        ServerSettingRow(name, icon = Lucide.Library, subtitle = server, heading = true)
        Column(Modifier.padding(horizontal = 14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            description?.let { ServerSettingNote(it) }
            SelectionContainer { ServerSettingNote(uri) }
            mime?.let { Text(it, style = MaterialTheme.typography.labelSmall) }
        }
        TextButton(onClick = { clipboard.setText(AnnotatedString(uri)) }, modifier = Modifier.padding(start = 8.dp)) {
            Text(stringResource(R.string.chat_copy))
        }
    }
}
