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
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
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
import dev.minios.ocremote.ui.components.LoadingLine
import dev.minios.ocremote.ui.components.forwardChevronIcon
import dev.minios.ocremote.ui.components.isAmoledTheme

internal class ServerExtensionsActions(
    val onRefresh: () -> Unit,
    val onDirectory: (String) -> Unit,
    val onCatalog: (ExtensionCatalog) -> Unit,
    val onSelect: (ServerSkill?) -> Unit,
    val onActivate: () -> Unit,
    val onCheckUpdates: () -> Unit,
    val onUpdate: (ServerPlugin) -> Unit,
) {
    constructor(controller: ServerExtensionsController) : this(
        controller::refresh,
        controller::setDirectory,
        controller::setCatalog,
        controller::select,
        controller::activate,
        controller::checkUpdates,
        controller::update,
    )
}

internal val ServerExtensionsUiState.openSkill: ServerSkill?
    get() = selectedSkill.takeIf { catalog == ExtensionCatalog.SKILLS && !unsupported }

internal fun ServerExtensionsUiState.canRefresh(connected: Boolean) = connected && !loading && !working

@Composable
internal fun ExtensionRefreshButton(enabled: Boolean, onRefresh: () -> Unit) {
    IconButton(onClick = onRefresh, enabled = enabled) {
        Icon(Lucide.RefreshCw, stringResource(R.string.usage_refresh), Modifier.size(20.dp))
    }
}

@Composable
internal fun ServerExtensionsCatalog(
    state: ServerExtensionsUiState,
    connected: Boolean,
    actions: ServerExtensionsActions,
    inDialog: Boolean,
    modifier: Modifier = Modifier,
    showInlineRefresh: Boolean = false,
) {
    val enabled = state.canRefresh(connected)
    val listState = rememberSaveableStateHolder()
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (state.loading || state.working) LoadingLine(Modifier.fillMaxWidth())
        if (state.error) {
            ServerSettingNote(stringResource(R.string.extensions_error), color = MaterialTheme.colorScheme.error)
        }
        val selected = state.openSkill
        if (selected != null) {
            Column(Modifier.weight(1f, fill = !inDialog).verticalScroll(rememberScrollState())) {
                SkillDetails(state, selected, enabled, actions.onActivate, inDialog)
            }
        } else {
            if (state.v2) {
                TabRow(
                    selectedTabIndex = state.catalog.ordinal,
                    containerColor = if (isAmoledTheme()) Color.Black else MaterialTheme.colorScheme.surface,
                ) {
                    ExtensionCatalog.entries.forEach { tab ->
                        Tab(
                            selected = state.catalog == tab,
                            onClick = { if (state.catalog != tab) actions.onCatalog(tab) },
                            enabled = !state.working,
                            text = {
                                Text(stringResource(if (tab == ExtensionCatalog.SKILLS) R.string.skills_title else R.string.plugins_title))
                            },
                        )
                    }
                }
            }
            listState.SaveableStateProvider(state.catalog.name) {
                ExtensionList(state, connected, actions, inDialog, showInlineRefresh)
            }
        }
    }
}

@Composable
private fun ColumnScope.ExtensionList(
    state: ServerExtensionsUiState,
    connected: Boolean,
    actions: ServerExtensionsActions,
    inDialog: Boolean,
    showInlineRefresh: Boolean,
) {
    val enabled = state.canRefresh(connected)
    var search by rememberSaveable { mutableStateOf("") }
    var pluginMenu by remember { mutableStateOf(false) }
    LaunchedEffect(enabled) { if (!enabled) pluginMenu = false }
    val query = search.trim()
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        if (state.unsupported) {
            ServerSettingNote(stringResource(R.string.extensions_unsupported), Modifier.weight(1f))
        } else {
            ServerSettingSearch(search, { search = it }, modifier = Modifier.weight(1f))
        }
        if (showInlineRefresh) ExtensionRefreshButton(enabled, actions.onRefresh)
        if (!state.unsupported && state.catalog == ExtensionCatalog.PLUGINS && state.v2) {
            Box {
                IconButton(onClick = { pluginMenu = true }, enabled = enabled) {
                    Icon(Lucide.EllipsisVertical, stringResource(R.string.more_options), Modifier.size(20.dp))
                }
                DropdownMenu(expanded = pluginMenu && enabled, onDismissRequest = { pluginMenu = false }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.about_check_updates)) },
                        leadingIcon = { Icon(Lucide.Download, null) },
                        onClick = { pluginMenu = false; actions.onCheckUpdates() },
                    )
                }
            }
        }
    }
    LazyColumn(
        modifier = Modifier.weight(1f, fill = !inDialog),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item("scope") {
            ServerSettingDirectory(
                state.directory, actions.onDirectory.takeIf { state.session == null },
                enabled = connected && !state.working, inDialog = inDialog,
                onRefresh = actions.onRefresh, refreshEnabled = enabled,
            )
        }
        if (!state.unsupported) when (state.catalog) {
            ExtensionCatalog.SKILLS -> {
                val skills = state.skills.filter {
                    it.name.contains(query, true) || it.description?.contains(query, true) == true ||
                        it.sourcePath.contains(query, true)
                }
                if (state.loaded && !state.loading && skills.isEmpty()) item("empty") { CatalogEmpty(query) }
                items(skills) { skill ->
                    ServerSettingCard(inDialog) {
                        ServerSettingRow(
                            skill.name,
                            Modifier.clickable(enabled = !state.working) { actions.onSelect(skill) },
                            Lucide.BookOpen, subtitle = skill.description, heading = true,
                            trailing = {
                                Icon(forwardChevronIcon(), null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            },
                        )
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
                        PluginCard(plugin, enabled = enabled, inDialog = inDialog, onUpdate = { actions.onUpdate(plugin) })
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
private fun SkillDetails(
    state: ServerExtensionsUiState,
    skill: ServerSkill,
    enabled: Boolean,
    onActivate: () -> Unit,
    inDialog: Boolean,
) {
    var showPath by rememberSaveable(skill.id, skill.name, skill.sourcePath) { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current
    val content = skill.content.take(65_536)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        skill.description?.let { ServerSettingNote(it) }
        if (skill.autoinvoke == true) ServerSettingNote(stringResource(R.string.skills_autoinvoke))
        if (state.session != null && state.v2 && !skill.id.isNullOrBlank()) {
            TextButton(onClick = onActivate, enabled = enabled && !state.activationRequested) {
                Text(stringResource(R.string.skills_activate))
            }
            if (state.activationRequested) ServerSettingNote(
                stringResource(R.string.skills_requested), color = MaterialTheme.colorScheme.primary,
            )
        }
        if (skill.sourcePath.isNotBlank()) ServerSettingCard(inDialog) {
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
private fun PluginCard(plugin: ServerPlugin, enabled: Boolean, inDialog: Boolean, onUpdate: () -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val failed = plugin.state.status == "failed"
    val active = plugin.state.status == "active"
    val status = when {
        failed -> stringResource(R.string.extensions_failed)
        active -> stringResource(R.string.extensions_active)
        else -> plugin.state.status
    }
    ServerSettingCard(inDialog) {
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
