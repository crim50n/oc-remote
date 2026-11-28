package dev.minios.ocremote.ui.navigation

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.*
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import dev.minios.ocremote.data.repository.BrowserTabs
import dev.minios.ocremote.data.repository.SessionTab
import dev.minios.ocremote.data.repository.SessionWorkspaceRepository
import dev.minios.ocremote.data.repository.WorkspaceTab
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.SessionStatus
import dev.minios.ocremote.ui.components.AppSnackbarHost
import dev.minios.ocremote.ui.components.LocalSettingsDesktopLayout
import dev.minios.ocremote.ui.components.LocalSettingsTabNavigation

/** The desktop Servers menu and fixed Home button share the same single-instance action. */
internal fun NavHostController.openServersHome() {
    navigate(Screen.Home.route) { popUpTo(Screen.Home.route); launchSingleTop = true }
}

internal data class NavigationWindowTabs(
    val workspace: BrowserTabs,
    val servers: List<ServerConfig>,
    val sessions: List<Session>,
    val statuses: Map<String, SessionStatus>,
    val attention: Set<String>,
    val connected: Set<String>,
    val activeKey: String?,
)

@Composable
internal fun NavigationWindow(content: @Composable BoxScope.(desktopTabs: Boolean) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        // Width, not height: keep the desktop strip stable when the soft keyboard opens.
        val desktop = maxWidth >= 840.dp
        CompositionLocalProvider(LocalSettingsDesktopLayout provides desktop) { content(desktop) }
    }
}

/** Puts desktop chrome and its shortcuts around the same content used in a compact window. */
@Composable
internal fun NavigationWindowContent(
    nav: NavHostController,
    desktopTabs: Boolean,
    tabsEnabled: Boolean,
    terminalModeActive: Boolean,
    tabs: NavigationWindowTabs,
    sessionActive: Boolean,
    homeActive: Boolean,
    onSelect: (WorkspaceTab) -> Unit,
    onClose: (WorkspaceTab) -> Unit,
    onRestore: () -> Unit,
    onOrder: (List<String>, List<String>) -> Unit,
    onAdd: () -> Unit,
    onHistory: () -> Unit,
    onTabAction: (WorkspaceTab, SessionTabAction) -> Unit,
    onOpenVoice: () -> Unit,
    onAddServer: () -> Unit,
    content: @Composable (Modifier) -> Unit,
) {
    val openTabs = tabs.workspace.tabs
    Row(Modifier.fillMaxSize().onPreviewKeyEvent { event ->
        if (!desktopTabs || !tabsEnabled || terminalModeActive || !event.isCtrlPressed ||
            event.type != KeyEventType.KeyDown
        ) false
        else when (event.key) {
            Key.Tab -> {
                val available = openTabs.filter { workspaceTabAvailable(it, tabs.servers) }
                adjacentSessionTab(available, tabs.activeKey, event.isShiftPressed)?.let(onSelect)
                true
            }
            Key.W -> {
                if (event.nativeKeyEvent.repeatCount == 0) {
                    openTabs.firstOrNull { it.key == tabs.activeKey }?.let(onClose)
                }
                true
            }
            Key.T -> if (event.isShiftPressed) { onRestore(); true } else false
            else -> false
        }
    }) {
        Column(Modifier.weight(1f).fillMaxHeight().then(if (desktopTabs) Modifier.statusBarsPadding() else Modifier)) {
            if (desktopTabs) {
                DesktopSessionTabs(
                    tabs = if (tabsEnabled) openTabs else emptyList(),
                    servers = tabs.servers,
                    statuses = tabs.statuses,
                    attention = tabs.attention,
                    connected = tabs.connected,
                    activeKey = tabs.activeKey,
                    onSelect = onSelect,
                    onClose = onClose,
                    onOrder = onOrder,
                    onAdd = onAdd,
                    onHistory = onHistory,
                    onMenu = {
                        openTabs.firstOrNull { it.key == tabs.activeKey }?.let {
                            onTabAction(it, SessionTabAction.OPEN_MENU)
                        }
                    },
                    onTabAction = onTabAction,
                    canRestore = tabs.workspace.closed.isNotEmpty(),
                    sessions = tabs.sessions,
                    tabsEnabled = tabsEnabled,
                    sessionActive = sessionActive,
                    homeActive = homeActive,
                    onSettings = { nav.navigate(Screen.Settings.route) { launchSingleTop = true } },
                    onAbout = { nav.navigate(Screen.About.route) { launchSingleTop = true } },
                    onOpenVoice = onOpenVoice,
                    onServers = { nav.openServersHome() },
                    onAddServer = onAddServer,
                )
            }
            CompositionLocalProvider(LocalSettingsTabNavigation provides (desktopTabs && tabsEnabled)) {
                content(Modifier.weight(1f).fillMaxWidth())
            }
        }
    }
}

@Composable
internal fun CompactTabsOverlay(
    visibleState: MutableTransitionState<Boolean>,
    tabs: NavigationWindowTabs,
    serverSessions: Map<String, Set<String>>,
    sessionWorkspace: SessionWorkspaceRepository,
    openSessionPicker: Boolean,
    onSelect: (WorkspaceTab) -> Unit,
    onClose: (WorkspaceTab) -> Unit,
    onUndo: () -> Unit,
    onAdd: () -> Unit,
    onDismiss: () -> Unit,
    onSessionPickerOpened: () -> Unit,
    onPickerDismissed: () -> Unit,
    onTabAction: (WorkspaceTab, SessionTabAction) -> Unit,
    onHistory: () -> Unit,
) {
    AnimatedVisibility(
        visibleState = visibleState,
        modifier = Modifier.fillMaxSize(),
        enter = fadeIn(tween(220)) + scaleIn(tween(220), initialScale = 0.97f),
        exit = fadeOut(tween(180)) + scaleOut(tween(180), targetScale = 0.98f),
    ) {
        SessionTabsSheet(
            tabs = tabs.workspace.tabs.filterIsInstance<SessionTab>(),
            servers = tabs.servers,
            sessions = tabs.sessions,
            statuses = tabs.statuses,
            attentionSessionIds = tabs.attention,
            connectedServerIds = tabs.connected,
            activeKey = tabs.activeKey,
            canUndo = tabs.workspace.closed.any { it.tab is SessionTab },
            onSelect = onSelect,
            onClose = onClose,
            onUndo = onUndo,
            onMove = { tab, delta -> sessionWorkspace.moveSession(tab.key, delta) },
            onAdd = onAdd,
            onDismiss = onDismiss,
            onOrder = sessionWorkspace::reorderSessions,
            serverSessions = serverSessions,
            openSessionPicker = openSessionPicker,
            onSessionPickerOpened = onSessionPickerOpened,
            onPickerDismissed = onPickerDismissed,
            onTabAction = onTabAction,
            onHistory = onHistory,
        )
    }
}

@Composable
internal fun BoxScope.NavigationWindowFeedback(
    desktopTabs: Boolean,
    tabs: NavigationWindowTabs,
    showClosedTabs: Boolean,
    onRestore: (String) -> Unit,
    onDismiss: () -> Unit,
    snackbar: SnackbarHostState,
) {
    if (showClosedTabs) {
        val entries = if (desktopTabs) tabs.workspace.closed else tabs.workspace.closed.filter { it.tab is SessionTab }
        ClosedTabsDialog(entries, tabs.servers, onRestore, onDismiss)
    }
    AppSnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).navigationBarsPadding().widthIn(max = 560.dp))
}
