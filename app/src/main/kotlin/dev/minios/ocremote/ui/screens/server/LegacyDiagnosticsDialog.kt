package dev.minios.ocremote.ui.screens.server

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.RefreshCw
import com.composables.icons.lucide.X
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.FeatureAvailability
import dev.minios.ocremote.ui.components.ApiFeatureMessage
import dev.minios.ocremote.ui.components.AppDialog

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LegacyDiagnosticsDialog(
    state: LegacyDiagnosticsUiState,
    controller: LegacyDiagnosticsController,
    connected: Boolean,
) {
    val clipboard = LocalClipboardManager.current
    AppDialog(onDismissRequest = controller::close, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.legacy_diagnostics_title), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            IconButton(onClick = controller::refresh, enabled = connected && !state.loading && state.canRead) {
                Icon(Lucide.RefreshCw, stringResource(R.string.usage_refresh))
            }
            IconButton(onClick = controller::close) { Icon(Lucide.X, stringResource(R.string.close)) }
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false), contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                Text(stringResource(R.string.legacy_diagnostics_description), style = MaterialTheme.typography.bodySmall)
                if (!connected) Text(stringResource(R.string.chat_server_disconnected), color = MaterialTheme.colorScheme.error)
            }
            item {
                OutlinedTextField(state.directory, controller::setDirectory, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text(stringResource(R.string.usage_directory)) })
            }
            item {
                OutlinedTextField(state.workspaceId, controller::setWorkspace, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text(stringResource(R.string.legacy_diagnostics_workspace)) })
            }
            item {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DiagnosticSection.entries.forEach { section ->
                        val label = when (section) {
                            DiagnosticSection.TOOL_IDS -> R.string.legacy_diagnostics_ids
                            DiagnosticSection.TOOL_SCHEMAS -> R.string.legacy_diagnostics_schemas
                            DiagnosticSection.LSP -> R.string.legacy_diagnostics_lsp
                            DiagnosticSection.FORMATTERS -> R.string.legacy_diagnostics_formatters
                        }
                        FilterChip(selected = state.section == section, onClick = { controller.setSection(section) },
                            label = { Text(stringResource(label)) })
                    }
                }
            }
            if (state.section == DiagnosticSection.TOOL_SCHEMAS) {
                item { Text(stringResource(R.string.legacy_diagnostics_model_hint), style = MaterialTheme.typography.bodySmall) }
                item {
                    OutlinedTextField(state.provider, controller::setProvider, Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text(stringResource(R.string.legacy_diagnostics_provider)) })
                }
                item {
                    OutlinedTextField(state.model, controller::setModel, Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text(stringResource(R.string.legacy_diagnostics_model)) })
                }
            }
            item {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = controller::refresh, enabled = connected && !state.loading && state.canRead) {
                        Text(stringResource(R.string.usage_refresh))
                    }
                    if (state.loading) TextButton(onClick = controller::cancel) { Text(stringResource(R.string.cancel)) }
                }
                if (state.loading) dev.minios.ocremote.ui.components.LoadingLine(Modifier.fillMaxWidth())
                if (state.error) {
                    if (state.availability == FeatureAvailability.UNKNOWN) {
                        Text(stringResource(R.string.legacy_diagnostics_error), color = MaterialTheme.colorScheme.error)
                    } else ApiFeatureMessage(state.availability)
                }
                if (state.loaded && state.error) Text(stringResource(R.string.legacy_diagnostics_cached), style = MaterialTheme.typography.bodySmall)
            }
            when (state.section) {
                DiagnosticSection.TOOL_IDS -> {
                    if (state.loaded && state.toolIds.isEmpty()) item { DiagnosticEmpty() }
                    items(state.toolIds) { id -> SelectionContainer { Text(id, style = MaterialTheme.typography.bodyMedium) } }
                }
                DiagnosticSection.TOOL_SCHEMAS -> {
                    val selected = state.selectedTool?.let { state.tools.getOrNull(it) }
                    if (selected == null) {
                        if (state.loaded && state.tools.isEmpty()) item { DiagnosticEmpty() }
                        itemsIndexed(state.tools) { index, tool ->
                            Column(Modifier.fillMaxWidth().clickable { controller.selectTool(index) }.padding(vertical = 8.dp)) {
                                Text(tool.id, style = MaterialTheme.typography.titleSmall)
                                Text(tool.description, style = MaterialTheme.typography.bodySmall, maxLines = 3)
                            }
                        }
                    } else {
                        item {
                            TextButton(onClick = { controller.selectTool(null) }) { Text(stringResource(R.string.back)) }
                            SelectionContainer {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(selected.id, style = MaterialTheme.typography.titleMedium)
                                    Text(selected.description, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                            if (selected.truncated) Text(stringResource(R.string.persistent_truncated))
                            TextButton(onClick = { clipboard.setText(AnnotatedString(selected.preview)) }) {
                                Text(stringResource(R.string.legacy_diagnostics_copy_preview))
                            }
                        }
                        item {
                            SelectionContainer {
                                Text(selected.preview, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                            }
                        }
                    }
                }
                DiagnosticSection.LSP -> {
                    if (state.loaded && state.lsp.isEmpty()) item { DiagnosticEmpty() }
                    items(state.lsp) { status ->
                        SelectionContainer {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(status.name, style = MaterialTheme.typography.titleSmall)
                                Text(status.id, style = MaterialTheme.typography.labelSmall)
                                Text(status.root, style = MaterialTheme.typography.bodySmall)
                                Text(when (status.status) {
                                    "connected" -> stringResource(R.string.server_settings_provider_connected)
                                    "error" -> stringResource(R.string.extensions_failed)
                                    else -> status.status
                                }, color = if (status.status == "error") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
                            }
                        }
                    }
                }
                DiagnosticSection.FORMATTERS -> {
                    if (state.loaded && state.formatters.isEmpty()) item { DiagnosticEmpty() }
                    items(state.formatters) { status ->
                        val extensions = remember(status.extensions) { status.extensions.joinToString(", ") }
                        SelectionContainer {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(status.name, style = MaterialTheme.typography.titleSmall)
                                Text(stringResource(if (status.enabled) R.string.legacy_diagnostics_enabled else R.string.server_mcp_status_disabled))
                                Text(extensions, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DiagnosticEmpty() {
    Text(stringResource(R.string.legacy_diagnostics_empty), style = MaterialTheme.typography.bodySmall)
}
