package dev.minios.ocremote.ui.navigation

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import dev.minios.ocremote.R
import dev.minios.ocremote.data.repository.SavedServerRegistry
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.data.voice.VoiceCallPhase
import dev.minios.ocremote.data.voice.VoiceCallRuntime
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.domain.model.VoiceSessionLaunch
import dev.minios.ocremote.ui.components.LocalSettingsDesktopLayout
import dev.minios.ocremote.ui.screens.chat.ChatReadTracking
import dev.minios.ocremote.ui.screens.chat.ChatRoute
import dev.minios.ocremote.ui.screens.chat.ChatSharedAttachmentDelivery
import dev.minios.ocremote.ui.screens.files.WorkspaceFilesScreen
import dev.minios.ocremote.ui.screens.sessions.CrossServerSessionsScreen
import dev.minios.ocremote.ui.screens.sessions.ObserveCreatedSession
import dev.minios.ocremote.ui.screens.sessions.SessionCreationRequest
import dev.minios.ocremote.ui.screens.sessions.SessionListScreen
import dev.minios.ocremote.ui.screens.sessions.SessionListViewModel
import dev.minios.ocremote.ui.screens.sessions.SessionListWorktrees
import dev.minios.ocremote.ui.screens.webview.WebViewScreen
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

private const val WORKTREE_PAGE_ENTRY = "worktreePageEntry"
private const val SESSION_CREATION_GENERATION = "sessionCreationGeneration"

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
    if (currentDestination?.route == Screen.ChatMcp.routePattern) popBackStack()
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

/** A completion arriving after a tab switch must not pop the newly selected destination. */
internal fun NavHostController.leaveDeletedChat(entry: NavBackStackEntry, serverId: String, sessionId: String) {
    if (currentBackStackEntry?.id != entry.id) return
    do {
        if (!popBackStack()) {
            openServersHome()
            return
        }
        val next = currentBackStackEntry
    } while (next?.destination?.route == Screen.Chat.routePattern &&
        next.arguments?.getString(ServerRouteArgument.SERVER_ID.key) == serverId &&
        next.arguments?.getString(ServerRouteArgument.SESSION_ID.key) == sessionId)
}

internal fun NavHostController.worktreeSessionListEntry(page: NavBackStackEntry): NavBackStackEntry? {
    if (page.destination.route != Screen.Worktrees.routePattern) return null
    val serverId = page.arguments?.getString(ServerRouteArgument.SERVER_ID.key) ?: return null
    val owner = if (currentBackStackEntry?.id == page.id) previousBackStackEntry else {
        // A floating destination can cover the page, including when the activity is recreated.
        try {
            getBackStackEntry(Screen.SessionList.routePattern)
                .takeIf { it.savedStateHandle.get<String>(WORKTREE_PAGE_ENTRY) == page.id }
        } catch (_: IllegalArgumentException) {
            null
        }
    }
    return owner?.takeIf {
        it.destination.route == Screen.SessionList.routePattern &&
            it.arguments?.getString(ServerRouteArgument.SERVER_ID.key) == serverId
    }
}

private val NavBackStackEntry.sessionCreationGeneration
    get() = savedStateHandle.get<Long>(SESSION_CREATION_GENERATION) ?: 0L

private fun NavBackStackEntry.creationRequest(serverId: String, shares: SharedDraftNavigation) =
    SessionCreationRequest(id, sessionCreationGeneration, shares.creationDeliveryId(serverId, id))

private fun NavBackStackEntry.accepts(request: SessionCreationRequest?) =
    request == null || request.ownerEntryId == id && request.generation == sessionCreationGeneration

/** A new external share cannot reuse an owner with a prior create already in flight. */
internal fun NavHostController.openSharedSessionCreation(serverId: String, shares: SharedDraftNavigation) {
    currentBackStackEntry?.let { current ->
        (worktreeSessionListEntry(current) ?: current)
            .takeIf { it.destination.route == Screen.SessionList.routePattern }
            ?.let { it.savedStateHandle[SESSION_CREATION_GENERATION] = it.sessionCreationGeneration + 1L }
    }
    navigate(Screen.SessionList.createRoute(serverId))
    currentBackStackEntry?.let { shares.select(serverId, creationEntryId = it.id) }
}

/** Session lists, their Worktrees page, and chat routes share the caller's stack. */
internal fun NavGraphBuilder.sessionDestinations(
    nav: NavHostController,
    savedServers: Flow<SavedServerRegistry>,
    recovery: SavedServerRecovery,
    isConnected: (String) -> Boolean,
    isConnecting: (String) -> Boolean,
    connect: (NavBackStackEntry, ServerConfig) -> Unit,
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
    sessionListViewModel: @Composable () -> SessionListViewModel = { serverViewModel(SessionListViewModel.Factory::create) },
) {
    val back: () -> Unit = { nav.popBackStack() }
    composable(Screen.CrossServerSessions.route) { entry ->
        CrossServerSessionsScreen(
            onNavigateBack = back,
            onOpenSession = { item ->
                nav.navigate(Screen.Chat.createRoute(item.server.id, item.session.id))
            },
            onConnectServer = { connect(entry, it) },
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
            onConnectServer = { connect(entry, server) },
            initialPath = initialPath,
            onNavigateBack = back,
        )
    }

    serverDestination(Screen.SessionList, savedServers, back, recovery) { entry, server ->
        val serverId = server.id
        val currentEntry by nav.currentBackStackEntryAsState()
        // A compact Worktrees visit replaces the session list; it is not an overlay on that list.
        if (currentEntry?.let { nav.worktreeSessionListEntry(it)?.id } == entry.id) return@serverDestination

        val viewModel = sessionListViewModel()
        val desktop = LocalSettingsDesktopLayout.current
        val active = currentEntry?.id == entry.id
        val pageEntryId by remember(entry) {
            entry.savedStateHandle.getStateFlow<String?>(WORKTREE_PAGE_ENTRY, null)
        }.collectAsState()
        val worktreeState by viewModel.worktrees.state.collectAsState()
        val managementVisible = worktreeState.visible && worktreeState.movingSession == null
        LaunchedEffect(viewModel, active, desktop, managementVisible) {
            if (nav.currentBackStackEntry?.id != entry.id) return@LaunchedEffect
            if (entry.savedStateHandle.get<String>(WORKTREE_PAGE_ENTRY) != null) {
                // A Back/pop that did not request a presentation handoff ends the visit.
                viewModel.closeWorktrees()
                entry.savedStateHandle[WORKTREE_PAGE_ENTRY] = null
            } else if (!desktop && viewModel.worktrees.state.value.let { it.visible && it.movingSession == null }) {
                nav.navigate(Screen.Worktrees.createRoute(serverId))
                val page = checkNotNull(nav.currentBackStackEntry)
                entry.savedStateHandle[WORKTREE_PAGE_ENTRY] = page.id
            }
        }
        SessionListScreen(
            viewModel = viewModel,
            active = active,
            worktreePageOwnsPresentation = pageEntryId != null,
            isCurrentEntry = { nav.currentBackStackEntry?.id == entry.id },
            isServerConnected = isConnected(serverId),
            isServerConnecting = isConnecting(serverId),
            onConnectServer = { connect(entry, server) },
            onOpenServerSettings = {
                if (nav.currentBackStackEntry?.id == entry.id) {
                    nav.navigate(Screen.ServerSettings.createRoute(serverId)) { launchSingleTop = true }
                }
            },
            onNavigateToChat = { sessionId, openTerminal ->
                nav.navigate(Screen.Chat.createRoute(serverId, sessionId, openTerminal))
            },
            creationRequest = { entry.creationRequest(serverId, shares) },
            onSessionCreated = { result ->
                if (entry.accepts(result.request)) {
                    if (viewModel.worktrees.state.value.movingSession == null) viewModel.closeWorktrees()
                    shares.sessionCreated(serverId, result.sessionId, entry.id, result.request?.shareDeliveryId)
                    nav.navigate(Screen.Chat.createRoute(serverId, result.sessionId))
                }
            },
            onNavigateBack = back,
        )
    }

    composable(
        route = Screen.Worktrees.routePattern,
        arguments = Screen.Worktrees.arguments,
        enterTransition = { EnterTransition.None },
        exitTransition = { ExitTransition.None },
        popEnterTransition = { EnterTransition.None },
        popExitTransition = { ExitTransition.None },
    ) { entry ->
        val origin = remember(entry) { nav.worktreeSessionListEntry(entry) }
        val popPage: () -> Unit = { if (nav.currentBackStackEntry?.id == entry.id) nav.popBackStack() }
        if (origin == null) {
            NavigationUnavailable(R.string.session_link_unavailable, popPage)
            return@composable
        }
        SideEffect {
            if (nav.currentBackStackEntry?.id == entry.id &&
                origin.savedStateHandle.get<String>(WORKTREE_PAGE_ENTRY) != entry.id
            ) origin.savedStateHandle[WORKTREE_PAGE_ENTRY] = entry.id
        }

        SavedServerDestination(entry, savedServers, popPage, recovery, bindingEntry = origin) { server ->
            val viewModel = sessionListViewModel()
            val currentEntry by nav.currentBackStackEntryAsState()
            val active = currentEntry?.id == entry.id
            val desktop = LocalSettingsDesktopLayout.current
            val state by viewModel.worktrees.state.collectAsState()
            LaunchedEffect(viewModel, active, desktop) {
                if (nav.currentBackStackEntry?.id != entry.id) return@LaunchedEffect
                if (!viewModel.worktrees.state.value.visible) viewModel.worktrees.open()
                if (desktop) {
                    // The session list hosts the bounded desktop modal for the same visit and form.
                    origin.savedStateHandle[WORKTREE_PAGE_ENTRY] = null
                    nav.popBackStack()
                }
            }

            if (active) {
                ObserveCreatedSession(viewModel) { result ->
                    if (nav.currentBackStackEntry?.id != entry.id) false else {
                        if (origin.accepts(result.request)) {
                            viewModel.closeWorktrees()
                            shares.sessionCreated(server.id, result.sessionId, origin.id, result.request?.shareDeliveryId)
                            nav.popBackStack()
                            nav.navigate(Screen.Chat.createRoute(server.id, result.sessionId))
                        }
                        true
                    }
                }
            }
            SessionListWorktrees(
                viewModel = viewModel,
                state = state,
                connected = isConnected(server.id),
                connecting = isConnecting(server.id),
                asPage = true,
                active = active,
                creationRequest = { origin.creationRequest(server.id, shares) },
                onConnect = { connect(entry, server) },
                onDismiss = {
                    if (nav.currentBackStackEntry?.id == entry.id) {
                        viewModel.closeWorktrees()
                        nav.popBackStack()
                    }
                },
            )
        }
    }

    serverDestination(Screen.Chat, savedServers, back, recovery, destinationFrame = { entry, content ->
        val sessionId = entry.arguments?.getString(ServerRouteArgument.SESSION_ID.key).orEmpty()
        Box(Modifier.fillMaxSize().testTag("chat-route-$sessionId")) { content() }
    }) { entry, server ->
        val serverId = server.id
        val sessionId = entry.arguments?.getString(ServerRouteArgument.SESSION_ID.key)
        if (sessionId.isNullOrBlank() || sessionId.any(Char::isISOControl)) {
            NavigationUnavailable(R.string.session_link_unavailable, back)
            return@serverDestination
        }
        val openTerminal = entry.arguments?.getBoolean(ServerRouteArgument.OPEN_TERMINAL.key) ?: false

        val activeVoiceCall = remember(voiceCallRuntime) {
            voiceCallRuntime?.state?.map { it != null && it.status.phase != VoiceCallPhase.STOPPING }
                ?.distinctUntilChanged()
        }?.collectAsState(initial = false)?.value == true
        val voiceConfigured = voiceAssistantConfigured?.collectAsState(initial = false)?.value == true
        val readSession = sessions().singleOrNull {
            it.serverId == serverId && it.id == sessionId && it.parentId == null &&
                !it.isArchived && !it.isVoiceReasoning
        }
        val key = "$serverId:$sessionId"
        val currentEntry by nav.currentBackStackEntryAsState()
        // A transition can compose multiple entries for the same route at once.
        val shareDelivery = if (currentEntry?.id == entry.id) shares.forSession(serverId, sessionId) else null
        ChatRoute(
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
            isActiveEntry = currentEntry?.id == entry.id,
            isCurrentEntry = { nav.currentBackStackEntry?.id == entry.id },
            onSessionDeleted = { nav.leaveDeletedChat(entry, serverId, sessionId) },
            onNavigateToSession = { newSessionId ->
                if (nav.currentBackStackEntry?.id != entry.id || newSessionId.isBlank()) return@ChatRoute
                nav.leaveChildSessions()
                nav.popBackStack()
                nav.navigate(Screen.Chat.createRoute(serverId, newSessionId))
            },
            onOpenFork = { newSessionId -> nav.openForkSession(entry, newSessionId) },
            onNavigateToChildSession = { childSessionId ->
                if (nav.currentBackStackEntry?.id != entry.id ||
                    childSessionId.isBlank() || childSessionId == sessionId
                ) return@ChatRoute
                nav.navigate(
                    Screen.Chat.createRoute(
                        serverId = serverId,
                        sessionId = childSessionId,
                        ownerTabKey = ownerTabKey(entry),
                    ),
                )
            },
            onOpenInWebView = { sessionPath ->
                if (nav.currentBackStackEntry?.id != entry.id) return@ChatRoute
                val route = sessionWebNavigationPath(sessionPath)?.let { Screen.WebView.createRoute(serverId, it) }
                if (route != null) nav.navigate(route) else onWebOpeningFailed()
            },
            onOpenWorkspace = { directory, workspaceId ->
                if (nav.currentBackStackEntry?.id != entry.id) return@ChatRoute
                nav.navigate(
                    Screen.WorkspaceFiles.createRoute(
                        serverId = serverId,
                        directory = directory,
                        workspaceId = workspaceId,
                    ),
                ) { launchSingleTop = true }
            },
            onOpenMcp = { directory, locationRevision ->
                val route = Screen.ChatMcp.createRoute(
                    serverId, sessionId, directory, server.localConnectionRevision, locationRevision,
                )
                if (route == null || nav.currentBackStackEntry?.id != entry.id) false else {
                    nav.navigate(route)
                    true
                }
            },
            onOpenServerFile = { directory, href, workspaceId ->
                nav.openWorkspaceLink(entry, directory, href, workspaceId)
            },
            onManageModels = { nav.navigate(Screen.ServerModelFilter.createRoute(serverId)) },
            share = shareDelivery?.let { delivery ->
                ChatSharedAttachmentDelivery(
                    id = delivery.id,
                    uris = delivery.uris,
                    onHandled = { uri -> shares.handled(delivery.id, uri) },
                    onConsumed = { shares.clear(delivery.id) },
                    text = delivery.text,
                    onTextHandled = { shares.handledText(delivery.id) },
                    isCurrent = {
                        nav.currentBackStackEntry?.id == entry.id &&
                            shares.forSession(serverId, sessionId)?.id == delivery.id
                    },
                )
            },
            readTracking = readSession?.let {
                ChatReadTracking(
                    session = it,
                    isForeground = isForeground,
                    currentEntryId = currentEntryId,
                    isCurrentEntry = { nav.currentBackStackEntry?.id == entry.id },
                    markRead = { session ->
                        settings.markSessionRead(serverId, sessionId, session.time.created, session.time.updated)
                    },
                )
            },
            startInTerminalMode = openTerminal,
            isServerConnected = isConnected(serverId),
            isServerConnecting = isConnecting(serverId),
            onConnectServer = { connect(entry, server) },
        )
    }

    serverDestination(Screen.WorkspaceFiles, savedServers, back, recovery) { entry, server ->
        WorkspaceFilesScreen(
            isServerConnected = isConnected(server.id),
            isServerConnecting = isConnecting(server.id),
            onConnectServer = { connect(entry, server) },
            onNavigateBack = back,
        )
    }
}
