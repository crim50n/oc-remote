package dev.minios.ocremote.ui.screens.chat

import androidx.compose.material3.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.*
import dev.minios.ocremote.R
import dev.minios.ocremote.ui.components.AppDropdownMenu
import dev.minios.ocremote.ui.components.AppDropdownMenuItem
import dev.minios.ocremote.ui.components.AppDialog
import dev.minios.ocremote.ui.components.ApiFeatureMessage
import dev.minios.ocremote.ui.components.LocalSettingsDesktopLayout
import dev.minios.ocremote.ui.components.ResizeFloatingDialogForIme
import dev.minios.ocremote.domain.model.FeatureAvailability

internal enum class SessionMenuAction {
    COMPRESS_IMAGES, TERMINAL, FILES, WEB, RELOAD, RENAME, DELETE, NEW, FORK,
    COMPACT, REVIEW, EXPORT, FULL_WIDTH, SETTINGS, SERVERS, ABOUT, ADD_SERVER,
    MCP, EXTENSIONS,
    SCHEDULES,
    ARTIFACTS,
    SESSION_DETAILS,
    BACKGROUND_WORK,
    BACKGROUND,
    GENERATE_CONTEXT,
    GUI_PROTOTYPE,
    CAPABILITIES,
    COPY_ID,
}

private fun SessionMenuAction.label(): Int = when (this) {
    SessionMenuAction.COMPRESS_IMAGES -> R.string.menu_compress_images
    SessionMenuAction.TERMINAL -> R.string.tool_terminal
    SessionMenuAction.FILES -> R.string.menu_workspace_files
    SessionMenuAction.WEB -> R.string.menu_open_in_web
    SessionMenuAction.RELOAD -> R.string.menu_reload_session
    SessionMenuAction.RENAME -> R.string.menu_rename_session
    SessionMenuAction.DELETE -> R.string.session_delete
    SessionMenuAction.NEW -> R.string.menu_new_session
    SessionMenuAction.FORK -> R.string.menu_fork_session
    SessionMenuAction.COMPACT -> R.string.menu_compact_session
    SessionMenuAction.REVIEW -> R.string.menu_review_changes
    SessionMenuAction.EXPORT -> R.string.menu_export_session
    SessionMenuAction.FULL_WIDTH -> R.string.chat_use_window_width
    SessionMenuAction.SETTINGS -> R.string.settings_title
    SessionMenuAction.SERVERS -> R.string.menu_servers_sessions
    SessionMenuAction.ABOUT -> R.string.about_title
    SessionMenuAction.ADD_SERVER -> R.string.home_add_server
    SessionMenuAction.MCP -> R.string.server_mcp_title
    SessionMenuAction.EXTENSIONS -> R.string.extensions_title
    SessionMenuAction.SCHEDULES -> R.string.schedules_title
    SessionMenuAction.ARTIFACTS -> R.string.artifacts_title
    SessionMenuAction.SESSION_DETAILS -> R.string.session_details_title
    SessionMenuAction.BACKGROUND_WORK -> R.string.chat_background_work_title
    SessionMenuAction.BACKGROUND -> R.string.session_move_active_work_to_background
    SessionMenuAction.GENERATE_CONTEXT -> R.string.side_question_title
    SessionMenuAction.GUI_PROTOTYPE -> R.string.gui_prototype_title
    SessionMenuAction.CAPABILITIES -> R.string.session_menu_capabilities
    SessionMenuAction.COPY_ID -> R.string.menu_copy_session_id
}

private fun SessionMenuAction.icon(): ImageVector = when (this) {
    SessionMenuAction.COMPRESS_IMAGES -> Lucide.Scaling
    SessionMenuAction.TERMINAL -> Lucide.Terminal
    SessionMenuAction.BACKGROUND_WORK -> Lucide.Activity
    SessionMenuAction.FILES -> Lucide.FolderOpen
    SessionMenuAction.WEB -> Lucide.Globe
    SessionMenuAction.RELOAD -> Lucide.RefreshCw
    SessionMenuAction.RENAME -> Lucide.Pencil
    SessionMenuAction.DELETE -> Lucide.Trash2
    SessionMenuAction.NEW, SessionMenuAction.ADD_SERVER -> Lucide.Plus
    SessionMenuAction.FORK -> Lucide.GitFork
    SessionMenuAction.COMPACT -> Lucide.Shrink
    SessionMenuAction.REVIEW -> Lucide.ClipboardCheck
    SessionMenuAction.EXPORT -> Lucide.FileDown
    SessionMenuAction.FULL_WIDTH -> Lucide.Maximize2
    SessionMenuAction.SETTINGS -> Lucide.Settings
    SessionMenuAction.SERVERS, SessionMenuAction.CAPABILITIES -> Lucide.Server
    SessionMenuAction.ABOUT -> Lucide.Info
    SessionMenuAction.MCP -> Lucide.Plug
    SessionMenuAction.EXTENSIONS, SessionMenuAction.GUI_PROTOTYPE -> Lucide.Puzzle
    SessionMenuAction.SCHEDULES -> Lucide.CalendarClock
    SessionMenuAction.ARTIFACTS -> Lucide.AppWindow
    SessionMenuAction.SESSION_DETAILS -> Lucide.ListTree
    SessionMenuAction.BACKGROUND -> Lucide.ArrowDownToLine
    SessionMenuAction.GENERATE_CONTEXT -> Lucide.Sparkles
    SessionMenuAction.COPY_ID -> Lucide.Copy
}

@Composable
internal fun ChatSessionMenu(
    expanded: Boolean, onDismiss: () -> Unit, onAction: (SessionMenuAction) -> Unit,
    sessionActions: Boolean, connected: Boolean,
    desktop: Boolean, fullWidth: Boolean,
    v2Supported: Boolean = false,
    persistentSupported: Boolean = false,
    compressImages: Boolean = false,
    capabilities: SessionMenuCapabilities = SessionMenuCapabilities(),
    copyState: SessionCopyState = SessionCopyState(),
    additionalFeatures: Boolean = false,
    deleteVisible: Boolean = sessionActions,
    deleteEnabled: Boolean = true,
    backgroundWorkVisible: Boolean = sessionActions,
    mcpVisible: Boolean = sessionActions,
) {
    val openDownloads = dev.minios.ocremote.ui.components.LocalOpenFileTransfers.current
    @Composable
    fun Item(action: SessionMenuAction) {
        val enabled = sessionMenuActionEnabled(action, connected) &&
            (action != SessionMenuAction.DELETE || deleteEnabled) &&
            (action != SessionMenuAction.COPY_ID || copyState.sessionId != null) &&
            (action != SessionMenuAction.WEB || copyState.webLink != null) &&
            (action !in listOf(SessionMenuAction.SCHEDULES, SessionMenuAction.ARTIFACTS) || !capabilities.refreshing)
        val destructive = action == SessionMenuAction.DELETE
        AppDropdownMenuItem(text = { Text(stringResource(action.label())) }, leadingIcon = { Icon(action.icon(), null) },
            trailingIcon = when (action) {
                SessionMenuAction.FULL_WIDTH -> ({ Checkbox(fullWidth, onCheckedChange = null) })
                SessionMenuAction.COMPRESS_IMAGES -> ({ Checkbox(compressImages, onCheckedChange = null) })
                else -> null
            },
            enabled = enabled,
            colors = if (destructive) MenuDefaults.itemColors(
                textColor = MaterialTheme.colorScheme.error,
                leadingIconColor = MaterialTheme.colorScheme.error,
            ) else MenuDefaults.itemColors(),
            onClick = { onAction(action) })
    }
    AppDropdownMenu(expanded, onDismiss) {
        val sections = SessionMenuSection.entries.mapNotNull { section ->
            val actions = sessionMenuActions(section, sessionActions, desktop, v2Supported, persistentSupported, capabilities,
                additionalFeatures, deleteVisible, backgroundWorkVisible, mcpVisible)
            actions.takeIf { it.isNotEmpty() }?.let { section to it }
        }
        sections.forEachIndexed { index, (section, actions) ->
            if (index > 0) HorizontalDivider(Modifier.padding(vertical = 4.dp))
            Text(
                stringResource(when (section) {
                    SessionMenuSection.MESSAGE -> R.string.session_menu_message
                    SessionMenuSection.WORKSPACE -> R.string.session_menu_workspace
                    SessionMenuSection.ACTIVITY -> R.string.session_menu_activity_results
                    SessionMenuSection.SESSION -> R.string.session_menu_session
                    SessionMenuSection.DATA -> R.string.session_menu_data
                    SessionMenuSection.EXPERIMENTAL -> R.string.session_menu_experimental
                    SessionMenuSection.APP -> R.string.session_menu_app
                }),
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).semantics { heading() },
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            actions.forEach { action ->
                // Match the server-window menu: Downloads, Servers, Add Server, Settings, About.
                // The chat-only full-width toggle stays above those shared app actions.
                if (section == SessionMenuSection.APP && action == SessionMenuAction.SERVERS) AppDropdownMenuItem(
                    text = { Text(stringResource(R.string.downloads_title)) },
                    leadingIcon = { Icon(Lucide.FolderDown, null) },
                    onClick = { onDismiss(); openDownloads() })
                Item(action)
            }
        }
    }
}

/** Focused availability diagnostics; opening this dialog never probes the server. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SessionCapabilitiesDialog(
    state: SessionMenuCapabilities,
    sessionTitle: String,
    connected: Boolean,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit,
) {
    val desktop = LocalSettingsDesktopLayout.current
    val refresh: @Composable () -> Unit = {
        TextButton(
            onClick = onRefresh,
            enabled = connected && state.target != null && !state.refreshing &&
                state.target.protocol != dev.minios.ocremote.data.api.ServerProtocol.V1,
        ) {
            Text(stringResource(R.string.usage_refresh))
        }
    }
    AppDialog(onDismissRequest = onDismiss) {
        if (!desktop) ResizeFloatingDialogForIme()
        val body = if (desktop) Modifier else Modifier.weight(1f, fill = false)
        Column(body.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.session_menu_capabilities), style = MaterialTheme.typography.titleLarge)
            Text(sessionTitle, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            state.target?.directory?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (state.target == null) Text(stringResource(R.string.workspace_context_unavailable), style = MaterialTheme.typography.bodySmall)
            if (!connected) Text(stringResource(R.string.chat_server_disconnected), color = MaterialTheme.colorScheme.error)
            Text(stringResource(R.string.session_menu_availability_hint), style = MaterialTheme.typography.bodySmall)
            SessionCapabilitiesArea(state)
            if (desktop) {
                refresh()
                TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.close)) }
            }
        }
        if (!desktop) {
            HorizontalDivider()
            FlowRow(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                refresh()
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) }
            }
        }
    }
}

@Composable
private fun SessionCapabilitiesArea(state: SessionMenuCapabilities) {
    listOf(R.string.schedules_title to state.schedules, R.string.artifacts_title to state.artifacts).forEach { (label, availability) ->
        Text(stringResource(label), style = MaterialTheme.typography.labelLarge)
        when (availability) {
            FeatureAvailability.UNKNOWN -> Text(stringResource(R.string.session_menu_capability_unknown), style = MaterialTheme.typography.bodySmall)
            FeatureAvailability.AVAILABLE -> Text(stringResource(R.string.session_menu_capability_available), style = MaterialTheme.typography.bodySmall)
            else -> ApiFeatureMessage(availability)
        }
    }
    if (state.refreshing) dev.minios.ocremote.ui.components.LoadingLine(Modifier.fillMaxWidth())
}
