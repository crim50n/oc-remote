package dev.minios.ocremote.ui.screens.server

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.*
import dev.minios.ocremote.R
import dev.minios.ocremote.ui.components.AppDialog
import dev.minios.ocremote.ui.components.AppDialogActions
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
    AppDialog(onDismissRequest = onDismiss, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.mcp_runtime_add), style = MaterialTheme.typography.titleLarge)
            Text(stringResource(R.string.mcp_runtime_description), style = MaterialTheme.typography.bodySmall)
            if (state.loadingName != null) dev.minios.ocremote.ui.components.LoadingLine(Modifier.fillMaxWidth())
            if (state.runtimeInvalid) Text(stringResource(R.string.mcp_runtime_invalid), color = MaterialTheme.colorScheme.error)
            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            dev.minios.ocremote.ui.components.HardwareSubmitTextField(name, { name = it }, Modifier.fillMaxWidth(), enabled = enabled,
                submitEnabled = canApply, onSubmit = apply,
                label = { Text(stringResource(R.string.mcp_runtime_name)) })
            listOf(true to R.string.mcp_runtime_remote, false to R.string.mcp_runtime_local).forEach { (value, label) ->
                Row(Modifier.fillMaxWidth().clickable(enabled = enabled) { remote = value }, verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(remote == value, onClick = null, enabled = enabled)
                    Text(stringResource(label), style = MaterialTheme.typography.bodyMedium)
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
            AppDialogActions(stringResource(R.string.cancel), stringResource(R.string.server_mcp_connect),
                onDismiss = onDismiss, onConfirm = apply, confirmEnabled = canApply)
        }
    }
}

@Composable
internal fun McpResourcesDialog(state: ServerMcpUiState, connected: Boolean, onDismiss: () -> Unit, onRefresh: () -> Unit) {
    AppDialog(onDismissRequest = onDismiss, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.mcp_resources_title), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                IconButton(onClick = onRefresh, enabled = connected && !state.resourcesLoading) { Icon(Lucide.RefreshCw, stringResource(R.string.usage_refresh)) }
                IconButton(onClick = onDismiss) { Icon(Lucide.X, stringResource(R.string.close)) }
            }
            if (state.directory.isNotBlank()) Text(state.directory, style = MaterialTheme.typography.bodySmall)
            if (!connected) Text(stringResource(R.string.chat_server_disconnected), color = MaterialTheme.colorScheme.error)
            if (state.resourcesLoading) dev.minios.ocremote.ui.components.LoadingLine(Modifier.fillMaxWidth())
            if (state.resourcesError) Text(stringResource(R.string.mcp_resources_error), color = MaterialTheme.colorScheme.error)
            val resources = state.resources
            if (resources != null && resources.resources.isEmpty() && resources.templates.isEmpty()) Text(stringResource(R.string.mcp_resources_empty))
            LazyColumn(Modifier.weight(1f, fill = false).heightIn(max = 440.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(resources?.resources.orEmpty()) { resource ->
                    ResourceDetails(resource.server, resource.name, resource.uri, resource.description, resource.mimeType)
                }
                if (!resources?.templates.isNullOrEmpty()) item { Text(stringResource(R.string.mcp_resources_templates), style = MaterialTheme.typography.titleMedium) }
                items(resources?.templates.orEmpty()) { template ->
                    ResourceDetails(template.server, template.name, template.uriTemplate, template.description, template.mimeType)
                }
            }
        }
    }
}

@Composable
private fun ResourceDetails(server: String, name: String, uri: String, description: String?, mime: String?) {
    val clipboard = LocalClipboardManager.current
    HorizontalDivider()
    Text(name, style = MaterialTheme.typography.titleSmall)
    Text(server, style = MaterialTheme.typography.labelSmall)
    description?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    SelectionContainer { Text(uri, style = MaterialTheme.typography.bodySmall) }
    mime?.let { Text(it, style = MaterialTheme.typography.labelSmall) }
    TextButton(onClick = { clipboard.setText(AnnotatedString(uri)) }) { Text(stringResource(R.string.chat_copy)) }
}
