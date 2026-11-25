package dev.minios.ocremote.ui.screens.server

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.*
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.ServerPlugin
import dev.minios.ocremote.domain.model.ServerSkill
import dev.minios.ocremote.ui.components.AppSettingsDialogLayout
import dev.minios.ocremote.ui.components.LoadingLine
import dev.minios.ocremote.ui.components.backIcon
import dev.minios.ocremote.ui.components.isAmoledTheme

@Composable
internal fun ServerExtensionsDialog(
    state: ServerExtensionsUiState,
    controller: ServerExtensionsController,
    connected: Boolean,
    observeConnection: Boolean = true,
) {
    if (observeConnection) LaunchedEffect(controller, connected) { controller.connectionChanged(connected) }
    ServerExtensionsDialog(state, connected, controller::close, controller::refresh, controller::setDirectory,
        controller::setCatalog, controller::select, controller::activate, controller::checkUpdates, controller::update)
}

@Composable
internal fun ServerExtensionsDialog(
    state: ServerExtensionsUiState,
    connected: Boolean,
    onClose: () -> Unit,
    onRefresh: () -> Unit,
    onDirectory: (String) -> Unit,
    onCatalog: (ExtensionCatalog) -> Unit,
    onSelect: (ServerSkill?) -> Unit,
    onActivate: () -> Unit,
    onCheckUpdates: () -> Unit,
    onUpdate: (ServerPlugin) -> Unit,
) {
    val enabled = connected && !state.loading && !state.working
    var search by rememberSaveable(state.catalog.name) { mutableStateOf("") }
    var pluginMenu by remember { mutableStateOf(false) }
    LaunchedEffect(enabled) { if (!enabled) pluginMenu = false }
    val query = search.trim()
    val catalog = state.catalog
    val selected = state.selectedSkill.takeIf { catalog == ExtensionCatalog.SKILLS && !state.unsupported }
    AppSettingsDialogLayout(
        title = selected?.name ?: stringResource(if (state.v2) R.string.extensions_title else R.string.skills_title),
        onDismissRequest = onClose,
        actions = {
            if (selected != null) {
                IconButton(onClick = { onSelect(null) }, enabled = !state.working) {
                    Icon(backIcon(), stringResource(R.string.back), Modifier.size(20.dp))
                }
            }
            IconButton(onClick = onRefresh, enabled = enabled) {
                Icon(Lucide.RefreshCw, stringResource(R.string.usage_refresh), Modifier.size(20.dp))
            }
            IconButton(onClick = onClose) { Icon(Lucide.X, stringResource(R.string.close), Modifier.size(20.dp)) }
        },
    ) {
        val bodyModifier = Modifier.fillMaxWidth().weight(1f, fill = false).padding(horizontal = 16.dp)
        val status: @Composable () -> Unit = {
            if (!connected) ServerSettingNote(stringResource(R.string.chat_server_disconnected), color = MaterialTheme.colorScheme.error)
            if (state.loading || state.working) LoadingLine(Modifier.fillMaxWidth())
            if (state.error) ServerSettingNote(stringResource(R.string.extensions_error), color = MaterialTheme.colorScheme.error)
        }
        if (selected != null) {
            Column(
                bodyModifier.verticalScroll(rememberScrollState()).padding(vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                status()
                SkillDetails(state, selected, enabled, onActivate)
            }
        } else {
            LazyColumn(
                modifier = bodyModifier,
                contentPadding = PaddingValues(vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (!connected || state.loading || state.working || state.error) item("status") {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) { status() }
                }
                if (state.v2) item("tabs") {
                    TabRow(catalog.ordinal, containerColor = if (isAmoledTheme()) Color.Black else MaterialTheme.colorScheme.surface) {
                        ExtensionCatalog.entries.forEach { tab ->
                            Tab(selected = catalog == tab, onClick = { pluginMenu = false; onCatalog(tab) }, enabled = !state.working,
                                text = { Text(stringResource(if (tab == ExtensionCatalog.SKILLS) R.string.skills_title else R.string.plugins_title)) })
                        }
                    }
                }
                if (state.unsupported) item("unsupported") { ServerSettingNote(stringResource(R.string.extensions_unsupported)) }
                else item("search") {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Box(Modifier.weight(1f)) { ServerSettingSearch(search, { search = it }) }
                        if (catalog == ExtensionCatalog.PLUGINS) Box {
                            IconButton(onClick = { pluginMenu = true }, enabled = enabled && state.v2) {
                                Icon(Lucide.EllipsisVertical, stringResource(R.string.more_options), Modifier.size(20.dp))
                            }
                            DropdownMenu(expanded = pluginMenu && enabled && state.v2, onDismissRequest = { pluginMenu = false }) {
                                DropdownMenuItem(text = { Text(stringResource(R.string.about_check_updates)) },
                                    leadingIcon = { Icon(Lucide.Download, null) },
                                    onClick = { pluginMenu = false; onCheckUpdates() })
                            }
                        }
                    }
                }
                item("scope") {
                    ServerSettingDirectory(state.directory, onDirectory.takeIf { state.session == null },
                        enabled = connected && !state.working, onRefresh = onRefresh, refreshEnabled = enabled)
                }
                if (!state.unsupported) when (catalog) {
                    ExtensionCatalog.SKILLS -> {
                        val skills = state.skills.filter {
                            it.name.contains(query, true) || it.description?.contains(query, true) == true ||
                                it.sourcePath.contains(query, true)
                        }
                        if (state.loaded && !state.loading && skills.isEmpty()) item("empty") { CatalogEmpty(query) }
                        items(skills) { skill ->
                            ServerSettingCard(inDialog = true) {
                                ServerSettingRow(skill.name, Modifier.clickable(enabled = !state.working) { onSelect(skill) }, Lucide.BookOpen,
                                    subtitle = skill.description, heading = true, trailing = {
                                        Icon(Lucide.ChevronRight, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                    })
                            }
                        }
                    }
                    ExtensionCatalog.PLUGINS -> {
                        val plugins = state.plugins.filter {
                            pluginLabel(it).contains(query, true) || it.id?.contains(query, true) == true ||
                                it.source.target?.contains(query, true) == true || it.source.path?.contains(query, true) == true
                        }
                        if (state.loaded && !state.loading && plugins.isEmpty()) item("empty") { CatalogEmpty(query) }
                        items(plugins) { plugin ->
                            key(plugin.id, plugin.source.target, plugin.source.path) {
                                PluginCard(plugin, enabled = enabled, onUpdate = { onUpdate(plugin) })
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CatalogEmpty(query: String) {
    ServerSettingNote(stringResource(if (query.isBlank()) R.string.extensions_empty else R.string.websearch_results_empty),
        Modifier.padding(horizontal = 10.dp, vertical = 8.dp))
}

@Composable
private fun SkillDetails(state: ServerExtensionsUiState, skill: ServerSkill, enabled: Boolean, onActivate: () -> Unit) {
    var showPath by remember(skill) { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current
    val content = skill.content.take(65_536)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        skill.description?.let { ServerSettingNote(it) }
        if (skill.autoinvoke == true) ServerSettingNote(stringResource(R.string.skills_autoinvoke))
        if (state.session != null && state.v2 && !skill.id.isNullOrBlank()) {
            TextButton(onClick = onActivate, enabled = enabled && !state.activationRequested) {
                Text(stringResource(R.string.skills_activate))
            }
            if (state.activationRequested) ServerSettingNote(stringResource(R.string.skills_requested), color = MaterialTheme.colorScheme.primary)
        }
        if (skill.sourcePath.isNotBlank()) ServerSettingCard(inDialog = true) {
            ServerSettingDisclosure(stringResource(R.string.local_runtime_error_details), showPath, { showPath = !showPath }, Lucide.Info)
            if (showPath) SelectionContainer {
                ServerSettingNote(skill.sourcePath, Modifier.padding(start = 14.dp, end = 14.dp, bottom = 12.dp))
            }
        }
        if (content.length < skill.content.length) ServerSettingNote(stringResource(R.string.persistent_truncated))
        SelectionContainer { Text(content, style = MaterialTheme.typography.bodySmall) }
        TextButton(onClick = { clipboard.setText(AnnotatedString(content)) }) { Text(stringResource(R.string.chat_copy)) }
    }
}

private fun pluginLabel(plugin: ServerPlugin): String {
    fun basename(path: String) =
        path.trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\').takeIf(String::isNotBlank)
    val target = plugin.source.target?.takeIf(String::isNotBlank)
    return (if (plugin.source.type == "package") target?.removePrefix("npm:")
        else plugin.source.path?.let(::basename) ?: target?.let(::basename))
        ?: plugin.id?.takeIf(String::isNotBlank) ?: plugin.source.type
}

@Composable
private fun PluginCard(plugin: ServerPlugin, enabled: Boolean, onUpdate: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val failed = plugin.state.status == "failed"
    val active = plugin.state.status == "active"
    val status = when {
        failed -> stringResource(R.string.extensions_failed)
        active -> stringResource(R.string.extensions_active)
        else -> plugin.state.status
    }
    ServerSettingCard(inDialog = true) {
        val title = pluginLabel(plugin)
        ServerSettingRow(title, icon = Lucide.Puzzle, heading = true,
            subtitle = listOfNotNull(status.takeIf(String::isNotBlank), plugin.source.version).joinToString(" · "),
            subtitleColor = when {
                failed -> MaterialTheme.colorScheme.error
                active -> MaterialTheme.colorScheme.primary
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            },
            trailing = {
                IconButton(onClick = { expanded = !expanded }) {
                    Icon(Lucide.Info, stringResource(R.string.provider_accounts_details, title), Modifier.size(18.dp))
                }
            })
        plugin.state.error?.takeIf(String::isNotBlank)?.let {
            ServerSettingNote(it.take(4096), Modifier.padding(start = 14.dp, end = 14.dp, bottom = 8.dp), MaterialTheme.colorScheme.error)
        }
        if (plugin.source.updating) LoadingLine(Modifier.fillMaxWidth())
        if (plugin.source.outdated && plugin.source.type == "package") {
            TextButton(onClick = onUpdate, modifier = Modifier.padding(start = 8.dp),
                enabled = enabled && !plugin.source.updating && !plugin.source.target.isNullOrBlank()) {
                Text(stringResource(R.string.plugins_update))
            }
        }
        if (expanded) {
            ServerSettingDivider()
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val source = listOfNotNull(plugin.id, plugin.source.type, plugin.source.target, plugin.source.path)
                    .filter { it.isNotBlank() && it != title }.distinct()
                SelectionContainer { ServerSettingNote(source.joinToString("\n")) }
                val features = listOfNotNull("server".takeIf { plugin.features.server }, "tui".takeIf { plugin.features.tui },
                    "rpc".takeIf { plugin.features.rpc }, "gui".takeIf { plugin.features.gui })
                if (features.isNotEmpty()) ServerSettingNote(features.joinToString(" · "))
                if (plugin.features.gui) ServerSettingNote(stringResource(R.string.plugins_gui_desktop_only))
            }
        }
    }
}
