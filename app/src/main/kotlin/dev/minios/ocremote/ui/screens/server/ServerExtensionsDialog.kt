package dev.minios.ocremote.ui.screens.server

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.*
import dev.minios.ocremote.R
import dev.minios.ocremote.ui.components.AppDialog
import dev.minios.ocremote.ui.components.isAmoledTheme

@Composable
internal fun ServerExtensionsDialog(state: ServerExtensionsUiState, controller: ServerExtensionsController, connected: Boolean,
    observeConnection: Boolean = true,
) {
    if (observeConnection) LaunchedEffect(controller, connected) { controller.connectionChanged(connected) }
    val enabled = connected && !state.loading && !state.working
    val clipboard = LocalClipboardManager.current
    AppDialog(onDismissRequest = controller::close, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(if (state.v2) R.string.extensions_title else R.string.skills_title), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                IconButton(onClick = controller::refresh, enabled = enabled) { Icon(Lucide.RefreshCw, stringResource(R.string.usage_refresh)) }
                IconButton(onClick = controller::close) { Icon(Lucide.X, stringResource(R.string.close)) }
            }
            if (!connected) Text(stringResource(R.string.chat_server_disconnected), color = MaterialTheme.colorScheme.error)
            if (state.session == null) OutlinedTextField(state.directory, controller::setDirectory, Modifier.fillMaxWidth(),
                enabled = connected && !state.working, singleLine = true, label = { Text(stringResource(R.string.usage_directory)) })
            else Text(state.directory, style = MaterialTheme.typography.bodySmall)
            if (state.v2) TabRow(state.catalog.ordinal, containerColor = if (isAmoledTheme()) Color.Black else MaterialTheme.colorScheme.surface) {
                listOf(R.string.skills_title, R.string.plugins_title).forEachIndexed { index, label ->
                    Tab(state.catalog.ordinal == index, { controller.setCatalog(ExtensionCatalog.entries[index]) }, enabled = !state.working,
                        text = { Text(stringResource(label)) })
                }
            }
            if (state.loading || state.working) dev.minios.ocremote.ui.components.LoadingLine(Modifier.fillMaxWidth())
            if (state.error) Text(stringResource(R.string.extensions_error), color = MaterialTheme.colorScheme.error)
            if (state.unsupported) Text(stringResource(R.string.extensions_unsupported))
            else if (state.catalog == ExtensionCatalog.SKILLS) {
                val selected = state.selectedSkill
                if (selected != null) {
                    TextButton(onClick = { controller.select(null) }, enabled = !state.working) { Text(stringResource(R.string.back)) }
                    Text(selected.name, style = MaterialTheme.typography.titleMedium)
                    selected.description?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    Text(selected.sourcePath, style = MaterialTheme.typography.bodySmall)
                    if (selected.autoinvoke == true) Text(stringResource(R.string.skills_autoinvoke), style = MaterialTheme.typography.labelSmall)
                    val content = selected.content.take(65_536)
                    if (content.length < selected.content.length) Text(stringResource(R.string.persistent_truncated))
                    SelectionContainer { Text(content, style = MaterialTheme.typography.bodySmall) }
                    TextButton(onClick = { clipboard.setText(AnnotatedString(content)) }) { Text(stringResource(R.string.chat_copy)) }
                    if (state.session != null && state.v2 && !selected.id.isNullOrBlank()) {
                        TextButton(onClick = controller::activate, enabled = enabled && !state.activationRequested) {
                            Text(stringResource(R.string.skills_activate))
                        }
                        if (state.activationRequested) Text(stringResource(R.string.skills_requested), color = MaterialTheme.colorScheme.primary)
                    }
                } else {
                    if (state.loaded && !state.loading && state.skills.isEmpty()) Text(stringResource(R.string.extensions_empty))
                    state.skills.forEach { skill ->
                        HorizontalDivider()
                        Column(Modifier.fillMaxWidth().clickable { controller.select(skill) }.padding(vertical = 8.dp)) {
                            Text(skill.name, style = MaterialTheme.typography.titleSmall)
                            skill.description?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                            Text(skill.sourcePath, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            } else {
                TextButton(onClick = controller::checkUpdates, enabled = enabled && state.v2) { Text(stringResource(R.string.about_check_updates)) }
                if (state.loaded && !state.loading && state.plugins.isEmpty()) Text(stringResource(R.string.extensions_empty))
                state.plugins.forEach { plugin ->
                    HorizontalDivider()
                    Text(plugin.id ?: plugin.source.target ?: plugin.source.path ?: plugin.source.type,
                        style = MaterialTheme.typography.titleSmall)
                    Text(listOfNotNull(plugin.source.type, plugin.source.version, plugin.source.target, plugin.source.path).distinct().joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall)
                    Text(when (plugin.state.status) {
                        "active" -> stringResource(R.string.extensions_active)
                        "failed" -> stringResource(R.string.extensions_failed)
                        else -> plugin.state.status
                    }, style = MaterialTheme.typography.labelSmall)
                    val features = listOfNotNull("server".takeIf { plugin.features.server }, "tui".takeIf { plugin.features.tui },
                        "rpc".takeIf { plugin.features.rpc }, "gui".takeIf { plugin.features.gui })
                    if (features.isNotEmpty()) Text(features.joinToString(" · "), style = MaterialTheme.typography.labelSmall)
                    if (plugin.features.gui) Text(stringResource(R.string.plugins_gui_desktop_only), style = MaterialTheme.typography.bodySmall)
                    plugin.state.error?.let { Text(it.take(4096), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                    if (plugin.source.updating) dev.minios.ocremote.ui.components.LoadingLine(Modifier.fillMaxWidth())
                    if (plugin.source.outdated && plugin.source.type == "package") TextButton(onClick = { controller.update(plugin) },
                        enabled = enabled && !plugin.source.updating && !plugin.source.target.isNullOrBlank()) { Text(stringResource(R.string.plugins_update)) }
                }
            }
        }
    }
}
