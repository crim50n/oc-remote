package dev.minios.ocremote.ui.navigation

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import dev.minios.ocremote.R
import dev.minios.ocremote.data.repository.SavedServerRegistry
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.data.voice.VoiceCallPhase
import dev.minios.ocremote.data.voice.VoiceCallRuntime
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.VoiceSessionLaunch
import dev.minios.ocremote.ui.screens.chat.ChatScreen
import dev.minios.ocremote.ui.screens.chat.ChatViewModel
import dev.minios.ocremote.ui.screens.files.WorkspaceFilesScreen
import dev.minios.ocremote.ui.screens.sessions.CrossServerSessionsScreen
import dev.minios.ocremote.ui.screens.sessions.SessionListScreen
import dev.minios.ocremote.ui.screens.webview.WebViewScreen
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** Chat's view of window chrome; the app shell still owns tab and terminal-focus state. */
internal class SessionChatChrome(
    val desktopTabs: Boolean,
    val tabsOverlayVisible: () -> Boolean,
    val openTabCount: () -> Int,
    val requestedTabAction: (String) -> SessionTabAction?,
    val onTabActionHandled: (String) -> Unit,
    val onTerminalFocusChange: (Boolean) -> Unit,
    val onOpenTabs: () -> Unit,
    val onAddServer: () -> Unit,
)

internal fun NavHostController.currentChildEntry(): NavBackStackEntry? = try {
    getBackStackEntry(Screen.Chat.routePattern)
        .takeIf { !it.arguments?.getString(ServerRouteArgument.OWNER_TAB_KEY.key).isNullOrBlank() }
} catch (_: IllegalArgumentException) {
    null // No chat destination on the stack.
}

internal fun NavHostController.leaveChildSessions() {
    // A file/settings page can cover a child chat. Browser-level switching discards
    // that excursion too, while ordinary Back still walks the actual origin chain.
    val child = currentChildEntry()
    while (child != null && currentBackStackEntry?.id != child.id) {
        if (!popBackStack()) break
    }
    while (!currentBackStackEntry?.arguments?.getString(ServerRouteArgument.OWNER_TAB_KEY.key).isNullOrBlank()) {
        if (!popBackStack()) break
    }
}

/** Session lists, chat, and the web and file pages reached from chat share the caller's stack. */
internal fun NavGraphBuilder.sessionDestinations(
    nav: NavHostController,
    savedServers: Flow<SavedServerRegistry>,
    recovery: SavedServerRecovery,
    isConnected: (String) -> Boolean,
    isConnecting: (String) -> Boolean,
    connect: (String) -> Unit,
    shares: SharedDraftNavigation,
    settings: SettingsRepository,
    sessions: () -> List<Session>,
    isForeground: () -> Boolean,
    currentEntryId: () -> String?,
    ownerTabKey: (NavBackStackEntry) -> String?,
    voiceCallRuntime: VoiceCallRuntime?,
    voiceAssistantConfigured: Flow<Boolean>?,
    openVoice: (VoiceSessionLaunch) -> Unit,
    chrome: SessionChatChrome,
    onWebOpeningFailed: () -> Unit,
) {
    val back: () -> Unit = { nav.popBackStack() }
    composable(Screen.CrossServerSessions.route) {
        CrossServerSessionsScreen(
            onNavigateBack = back,
            onOpenSession = { item ->
                nav.navigate(Screen.Chat.createRoute(item.server.id, item.session.id))
            },
            onConnectServer = { server -> connect(server.id) },
        )
    }

    serverDestination(Screen.WebView, savedServers, back, recovery) { entry, server ->
        val baseUrl = sessionWebBaseUrl(server.url)
        val initialPath = baseUrl?.let {
            webViewPathForServer(it, entry.arguments?.getString(ServerRouteArgument.INITIAL_PATH.key).orEmpty())
        }
        if (baseUrl == null || initialPath == null) {
            NavigationUnavailable(R.string.web_opening_failed, back)
            return@serverDestination
        }
        WebViewScreen(
            serverUrl = baseUrl,
            username = server.username,
            password = server.password.orEmpty(),
            serverName = server.displayName,
            isServerConnected = isConnected(server.id),
            isServerConnecting = isConnecting(server.id),
            onConnectServer = { connect(server.id) },
            initialPath = initialPath,
            onNavigateBack = back,
        )
    }

    serverDestination(Screen.SessionList, savedServers, back, recovery) { entry, server ->
        val serverId = server.id
        SessionListScreen(
            isServerConnected = isConnected(serverId),
            isServerConnecting = isConnecting(serverId),
            onConnectServer = { connect(serverId) },
            onNavigateToChat = { sessionId, openTerminal ->
                nav.navigate(Screen.Chat.createRoute(serverId, sessionId, openTerminal))
            },
            onSessionCreated = { sessionId ->
                shares.sessionCreated(serverId, sessionId, entry.id)
                nav.navigate(Screen.Chat.createRoute(serverId, sessionId))
            },
            onNavigateBack = back,
        )
    }

    serverDestination(Screen.Chat, savedServers, back, recovery) { entry, server ->
        val serverId = server.id
        val sessionId = entry.arguments?.getString(ServerRouteArgument.SESSION_ID.key)
        if (sessionId.isNullOrBlank() || sessionId.any(Char::isISOControl)) {
            NavigationUnavailable(R.string.session_link_unavailable, back)
            return@serverDestination
        }
        val openTerminal = entry.arguments?.getBoolean(ServerRouteArgument.OPEN_TERMINAL.key) ?: false

        // Acknowledge only this delivery to this exact session.
        val shareDelivery = shares.forSession(serverId, sessionId)
        val chatViewModel = serverViewModel(ChatViewModel.Factory::create)
        val readUiState by chatViewModel.uiState.collectAsState()
        val readHistoryLoaded by chatViewModel.historyLoaded.collectAsState()
        val activeVoiceCall = remember(voiceCallRuntime) {
            voiceCallRuntime?.state?.map { it != null && it.status.phase != VoiceCallPhase.STOPPING }
                ?.distinctUntilChanged()
        }?.collectAsState(initial = false)?.value == true
        val voiceConfigured = voiceAssistantConfigured?.collectAsState(initial = false)?.value == true
        val readSession = sessions().singleOrNull {
            it.serverId == serverId && it.id == sessionId && it.parentId == null &&
                !it.isArchived && !it.isVoiceReasoning
        }
        LaunchedEffect(
            isForeground(), currentEntryId(), readHistoryLoaded,
            readUiState.sessionLoaded, readUiState.isLoading, readUiState.error, readSession?.time,
            isConnected(serverId),
        ) {
            if (isForeground() && nav.currentBackStackEntry?.id == entry.id &&
                isConnected(serverId) && readHistoryLoaded && readUiState.sessionLoaded &&
                !readUiState.isLoading && readUiState.error == null && readSession != null
            ) {
                withFrameNanos { }
                if (isForeground() && nav.currentBackStackEntry?.id == entry.id) {
                    settings.markSessionRead(serverId, sessionId, readSession.time.created, readSession.time.updated)
                }
            }
        }

        val key = "$serverId:$sessionId"
        ChatScreen(
            viewModel = chatViewModel,
            requestedTabAction = chrome.requestedTabAction(key),
            onTabActionHandled = { chrome.onTabActionHandled(key) },
            onOpenAppSettings = { nav.navigate(Screen.Settings.route) { launchSingleTop = true } },
            voiceAssistantAvailable = activeVoiceCall || voiceConfigured,
            onVoiceControl = { target ->
                if (nav.currentBackStackEntry?.id == entry.id) openVoice(target)
            },
            onOpenServers = { nav.openServersHome() },
            onOpenAbout = { nav.navigate(Screen.About.route) { launchSingleTop = true } },
            onAddServer = chrome.onAddServer,
            desktopTabsVisible = chrome.desktopTabs,
            onTerminalFocusChange = {
                if (nav.currentBackStackEntry?.id == entry.id) chrome.onTerminalFocusChange(it)
            },
            tabsOverlayVisible = chrome.tabsOverlayVisible(),
            openTabCount = chrome.openTabCount(),
            onOpenTabs = chrome.onOpenTabs,
            onNavigateBack = back,
            onNavigateToSession = { newSessionId ->
                if (nav.currentBackStackEntry?.id != entry.id || newSessionId.isBlank()) return@ChatScreen
                nav.leaveChildSessions()
                nav.popBackStack()
                nav.navigate(Screen.Chat.createRoute(serverId, newSessionId))
            },
            onOpenFork = { newSessionId -> nav.openForkSession(entry, newSessionId) },
            onNavigateToChildSession = { childSessionId ->
                if (nav.currentBackStackEntry?.id != entry.id ||
                    childSessionId.isBlank() || childSessionId == sessionId
                ) return@ChatScreen
                nav.navigate(
                    Screen.Chat.createRoute(
                        serverId = serverId,
                        sessionId = childSessionId,
                        ownerTabKey = ownerTabKey(entry),
                    ),
                )
            },
            onOpenInWebView = { sessionPath ->
                if (nav.currentBackStackEntry?.id != entry.id) return@ChatScreen
                val route = sessionWebNavigationPath(sessionPath)?.let { Screen.WebView.createRoute(serverId, it) }
                if (route != null) nav.navigate(route) else onWebOpeningFailed()
            },
            onOpenWorkspace = { directory, workspaceId ->
                nav.navigate(
                    Screen.WorkspaceFiles.createRoute(
                        serverId = serverId,
                        directory = directory,
                        workspaceId = workspaceId,
                    ),
                ) { launchSingleTop = true }
            },
            onOpenServerFile = { directory, href, workspaceId ->
                nav.openWorkspaceLink(entry, directory, href, workspaceId)
            },
            onManageModels = { nav.navigate(Screen.ServerModelFilter.createRoute(serverId)) },
            initialSharedAttachments = shareDelivery?.uris.orEmpty(),
            sharedAttachmentDeliveryId = shareDelivery?.id,
            onSharedAttachmentHandled = { uri -> shareDelivery?.let { shares.handled(it.id, uri) } },
            onSharedAttachmentsConsumed = { shareDelivery?.let { shares.clear(it.id) } },
            startInTerminalMode = openTerminal,
            isServerConnected = isConnected(serverId),
            isServerConnecting = isConnecting(serverId),
            onConnectServer = { connect(serverId) },
        )
    }

    serverDestination(Screen.WorkspaceFiles, savedServers, back, recovery) { _, server ->
        WorkspaceFilesScreen(
            isServerConnected = isConnected(server.id),
            isServerConnecting = isConnecting(server.id),
            onConnectServer = { connect(server.id) },
            onNavigateBack = back,
        )
    }
}
