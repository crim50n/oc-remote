package dev.minios.ocremote.ui.navigation

import com.composables.icons.lucide.*
import dev.minios.ocremote.ui.components.mirrorForRtl

import dev.minios.ocremote.logging.AppLogger as Log
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.clickable
import androidx.compose.foundation.border
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import kotlinx.coroutines.launch
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.LayoutDirection
import dev.minios.ocremote.R
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.compose.currentBackStackEntryAsState
import dev.minios.ocremote.data.repository.SessionWorkspaceRepository
import dev.minios.ocremote.data.repository.SessionTab
import dev.minios.ocremote.data.repository.WorkspaceTab
import dev.minios.ocremote.data.repository.PageTab
import dev.minios.ocremote.data.repository.SavedServerRegistry
import dev.minios.ocremote.data.repository.ServerConnectionCommands
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.data.repository.savedProfileRevision
import dev.minios.ocremote.data.repository.ServerEventStore
import dev.minios.ocremote.data.repository.ServerRepository
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.distribution.DistributionPolicy
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.SessionCategory
import dev.minios.ocremote.service.isPushTarget
import dev.minios.ocremote.ui.screens.home.HomeScreen
import dev.minios.ocremote.ui.screens.home.HomeServerForm
import dev.minios.ocremote.ui.screens.home.HomeViewModel
import dev.minios.ocremote.ui.screens.home.usesManagedLocalConnect
import dev.minios.ocremote.ui.components.isAmoledTheme
import dev.minios.ocremote.ui.components.AppPrimaryButton
import dev.minios.ocremote.ui.components.AppPickerItemShape
import dev.minios.ocremote.ui.components.LocalSettingsDesktopLayout
import dev.minios.ocremote.ui.components.ResizeFloatingDialogForIme
import dev.minios.ocremote.ui.components.SettingsModalClose
import dev.minios.ocremote.ui.components.sessionCategoryColor
import dev.minios.ocremote.ui.components.sessionCategoryIcon
import dev.minios.ocremote.ui.screens.server.VoiceInAppOverlay
import dev.minios.ocremote.ui.screens.server.VoiceOrbEntrance
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import java.text.SimpleDateFormat
import java.util.*

private const val TAG = "NavGraph"

// Older graph state contains credential arguments as well as incompatible destination IDs.
private const val ID_ONLY_GRAPH_STATE_VERSION = "server-references-v1"

internal fun connectedShareServers(
    servers: List<ServerConfig>,
    connectedServerIds: Set<String>,
): List<ServerConfig> = servers.filter { it.id in connectedServerIds }

internal data class SharePickerItem(
    val server: ServerConfig,
    val session: Session,
    val isFavorite: Boolean,
    val favoriteIndex: Int?,
    val category: SessionCategory?,
)

internal data class SharePickerServerPreferences(
    val favoriteIds: List<String>,
    val categoryAssignments: Map<String, String>,
)

internal fun shouldReopenSharePicker(
    waitingForConnection: Boolean,
    pickerVisible: Boolean,
    hasPendingShare: Boolean,
    targetSessionId: String?,
    hasConnectedServers: Boolean,
): Boolean = waitingForConnection && !pickerVisible && hasPendingShare &&
    targetSessionId == null && hasConnectedServers

internal fun buildSharePickerItems(
    servers: List<ServerConfig>,
    sessions: List<Session>,
    serverSessions: Map<String, Set<String>>,
    connectedServerIds: Set<String>,
    preferencesByServer: Map<String, SharePickerServerPreferences>,
    favoriteOrder: List<String>,
    categories: List<SessionCategory>,
    query: String = "",
): List<SharePickerItem> {
    val search = query.trim()
    val storedIndices = favoriteOrder.withIndex().associate { it.value to it.index }
    val categoriesById = categories.associateBy(SessionCategory::id)
    return servers.asSequence()
        .filter { it.id in connectedServerIds }
        .flatMapIndexed { serverIndex, server ->
            val sessionIds = serverSessions[server.id].orEmpty()
            val preferences = preferencesByServer[server.id]
                ?: SharePickerServerPreferences(emptyList(), emptyMap())
            val favoriteIndices = preferences.favoriteIds.withIndex().associate { it.value to it.index }
            val candidates = sessions.filter { session ->
                session.id in sessionIds && (session.serverId == null || session.serverId == server.id) &&
                    !session.isArchived && session.parentId == null && !session.isVoiceReasoning
            }.filter { session ->
                search.isEmpty() || listOf(
                    session.title.orEmpty(), session.id, session.directory, server.displayName,
                    preferences.categoryAssignments[session.id]?.let(categoriesById::get)?.name.orEmpty(),
                ).any { it.contains(search, ignoreCase = true) }
            }
            candidates
                .sortedWith(
                    compareByDescending<Session> { it.id in favoriteIndices }
                        .thenBy { favoriteIndices[it.id] ?: Int.MAX_VALUE }
                        .thenByDescending { it.time.updated },
                )
                .take(if (search.isNotEmpty()) Int.MAX_VALUE else maxOf(15, candidates.count { it.id in favoriteIndices }))
                .map { session ->
                    val key = "${server.id}:${session.id}"
                    val localIndex = favoriteIndices[session.id]
                    SharePickerItem(
                        server = server,
                        session = session,
                        isFavorite = localIndex != null,
                        favoriteIndex = localIndex?.let {
                            storedIndices[key] ?: favoriteOrder.size + serverIndex * 10_000 + it
                        },
                        category = preferences.categoryAssignments[session.id]?.let(categoriesById::get),
                    )
                }
        }
        .sortedWith(
            compareByDescending<SharePickerItem>(SharePickerItem::isFavorite)
                .thenBy { it.favoriteIndex ?: Int.MAX_VALUE }
                .thenByDescending { it.session.time.updated },
        )
        .toList()
}

/**
 * Main navigation graph for the app
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, ExperimentalMaterial3Api::class)
private fun isNestedChatNavigation(
    from: androidx.navigation.NavBackStackEntry,
    to: androidx.navigation.NavBackStackEntry,
): Boolean {
    if (from.destination.route != Screen.Chat.routePattern || to.destination.route != Screen.Chat.routePattern) return false
    val server = from.arguments?.getString(ServerRouteArgument.SERVER_ID.key) ?: return false
    if (to.arguments?.getString(ServerRouteArgument.SERVER_ID.key) != server) return false
    val sourceId = from.arguments?.getString(ServerRouteArgument.SESSION_ID.key) ?: return false
    val targetId = to.arguments?.getString(ServerRouteArgument.SESSION_ID.key) ?: return false
    val owner = from.arguments?.getString(ServerRouteArgument.OWNER_TAB_KEY.key)?.takeIf(String::isNotBlank)
        ?: "$server:$sourceId"
    return sourceId != targetId && to.arguments?.getString(ServerRouteArgument.OWNER_TAB_KEY.key) == owner
}

@Composable
internal fun NavGraph(
    sessionNotifications: SessionNotificationDelivery,
    syncSettingsFlow: MutableSharedFlow<Unit>,
    sharedAttachmentsFlow: MutableSharedFlow<dev.minios.ocremote.SharedAttachmentIntent>,
    settingsRepository: SettingsRepository,
    serverRepository: ServerRepository,
    connectionState: ServerConnectionStateRepository,
    connectionCommands: ServerConnectionCommands,
    sessionWorkspace: SessionWorkspaceRepository,
    eventReducer: ServerEventStore,
    connectedServerIds: Set<String>,
    connectingServerIds: Set<String>,
    voiceCallFlow: MutableSharedFlow<String>? = null,
    resolveVoiceCall: (String) -> dev.minios.ocremote.ui.screens.server.VoiceSessionLaunch? = { null },
    voiceCallRuntime: dev.minios.ocremote.data.voice.VoiceCallRuntime? = null,
    voiceOwners: dev.minios.ocremote.ui.screens.server.VoiceSessionOwners? = null,
    voiceAppLocation: dev.minios.ocremote.data.voice.VoiceAppLocationHub? = null,
    voiceAppNavigation: dev.minios.ocremote.data.voice.VoiceAppNavigation? = null,
    voiceUserApproval: dev.minios.ocremote.data.voice.VoiceUserApproval? = null,
    voiceAssistantConfigured: Flow<Boolean>? = null,
    onExternalIntentHandled: (String) -> Unit = {},
) {
    val navController = key(ID_ONLY_GRAPH_STATE_VERSION) { rememberNavController() }
    val sessionFeatures = dev.minios.ocremote.ui.components.LocalSessionFeatures.current
    val context = LocalContext.current
    val navigationLifecycleOwner = androidx.compose.ui.platform.LocalLifecycleOwner.current
    var navigationForeground by remember(navigationLifecycleOwner) {
        mutableStateOf(navigationLifecycleOwner.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED))
    }
    DisposableEffect(navigationLifecycleOwner, voiceAppNavigation) {
        val lifecycle = navigationLifecycleOwner.lifecycle
        val observer = androidx.lifecycle.LifecycleEventObserver { _, _ ->
            navigationForeground = lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
            voiceAppNavigation?.setForeground(navigationForeground)
        }
        lifecycle.addObserver(observer)
        voiceAppNavigation?.setForeground(navigationForeground)
        onDispose { lifecycle.removeObserver(observer); voiceAppNavigation?.setForeground(false) }
    }
    val workspace by sessionWorkspace.state.collectAsState()
    val openTabs = workspace.tabs
    val currentEntry by navController.currentBackStackEntryAsState()
    val voiceOpening = remember(navController) { VoiceDialogOpening() }
    fun openVoice(
        launch: dev.minios.ocremote.ui.screens.server.VoiceSessionLaunch? = null,
        entrance: VoiceOrbEntrance? = null,
    ) {
        val active = voiceCallRuntime?.state?.value?.takeIf { voiceCallRuntime.isCurrent(it.id) }
        val idle = voiceOwners?.idlePresentation?.value?.takeIf { voiceOwners.isCurrent(it) }
        voiceOpening.navigate(navController, voiceRouteForRequest(active, launch, idle), entrance)
    }
    var showTabs by remember { mutableStateOf(false) }
    var openSessionPicker by remember { mutableStateOf(false) }
    var insertionAnchor by remember { mutableStateOf<String?>(null) }
    var terminalModeActive by remember { mutableStateOf(false) }
    val desktopSnackbar = remember { SnackbarHostState() }
    val navigationScope = rememberCoroutineScope()
    var desktopUndoJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    val tabsVisibility = remember { androidx.compose.animation.core.MutableTransitionState(false) }
    tabsVisibility.targetState = showTabs && sessionFeatures.tabs
    var showClosedTabs by remember { mutableStateOf(false) }
    var pendingTabAction by remember { mutableStateOf<Pair<String, SessionTabAction>?>(null) }
    val homeViewModel: HomeViewModel = hiltViewModel()
    val connectExplicit by rememberUpdatedState(
        savedServerConnect(navController, homeViewModel, connectionCommands, desktopSnackbar),
    )
    val localConnect by homeViewModel.savedLocalConnect.collectAsState()
    val recovery = remember(serverRepository, connectionState, homeViewModel) {
        SavedServerRecovery(
            retryRead = serverRepository::retrySavedServerRead,
            authenticationRequired = connectionState.authenticationRequired,
            edit = homeViewModel::showEditServerDialog,
            reconnect = { entry, server -> connectExplicit(entry, server) },
        )
    }

    // ============ Share Target Picker state ============
    var showSharePicker by rememberSaveable { mutableStateOf(false) }
    val shares = SharedDraftNavigation.remember()
    val pendingShare = shares.delivery
    var reopenSharePickerAfterConnect by rememberSaveable { mutableStateOf(false) }
    var addServerRequest by remember { mutableIntStateOf(0) }
    fun requestAddServer() {
        addServerRequest++
        navController.openServersHome()
    }
    fun openTabsOverlay() {
        openSessionPicker = false
        showTabs = true
    }
    val registry by homeViewModel.savedServerRegistry.collectAsState()
    val sharePickerServers = (registry as? SavedServerRegistry.Available)?.profiles.orEmpty()
    val sharePickerSessions by eventReducer.sessions.collectAsState()
    // Navigation changes the viewed session but must never mutate the current coding target or
    // recreate the admitted foreground voice call. Do not include connection secrets in this view.
    val voicePage = when (currentEntry?.destination?.route) {
        Screen.Home.route -> dev.minios.ocremote.data.voice.VoiceAppPage.HOME
        Screen.Voice.routePattern -> dev.minios.ocremote.data.voice.VoiceAppPage.VOICE
        Screen.Chat.routePattern -> dev.minios.ocremote.data.voice.VoiceAppPage.CHAT
        else -> dev.minios.ocremote.data.voice.VoiceAppPage.OTHER
    }
    val activeServerId = currentEntry?.arguments?.getString(ServerRouteArgument.SERVER_ID.key).orEmpty()
    val activeSessionId = currentEntry?.arguments?.getString(ServerRouteArgument.SESSION_ID.key).orEmpty()
    val activeServer = exactNavigationServer(sharePickerServers, activeServerId)
    val observedSession = if (voicePage == dev.minios.ocremote.data.voice.VoiceAppPage.CHAT)
        sharePickerSessions.firstOrNull { it.id == activeSessionId &&
            (it.serverId == null || it.serverId == activeServerId) } else null
    val viewed = if (voicePage == dev.minios.ocremote.data.voice.VoiceAppPage.CHAT &&
        activeServer != null && activeSessionId.isNotBlank())
        dev.minios.ocremote.data.voice.VoiceViewedSession(
            activeServerId, activeSessionId,
            observedSession?.directory.orEmpty().filterNot(Char::isISOControl).take(4096),
            observedSession?.title?.filterNot(Char::isISOControl)?.take(1024),
        ) else null
    LaunchedEffect(voiceAppLocation, voicePage, viewed) {
        // Empty/malformed navigation arguments never create model-controlled session targets.
        if (voiceAppLocation != null) {
            if (voicePage == dev.minios.ocremote.data.voice.VoiceAppPage.CHAT && viewed == null)
                voiceAppLocation.publish(dev.minios.ocremote.data.voice.VoiceAppPage.OTHER)
            else voiceAppLocation.publish(voicePage, viewed)
        }
    }
    val sessionStatuses by eventReducer.sessionStatuses.collectAsState()
    val attentionSessionKeys by eventReducer.attentionKeys.collectAsState()
    val sharePickerServerSessions by eventReducer.serverSessions.collectAsState()
    val sharePickerFavoriteOrder by settingsRepository.crossServerFavoriteOrder.collectAsState(initial = emptyList())
    val sharePickerCategories by settingsRepository.sessionCategories.collectAsState(initial = emptyList())
    val sharePickerPreferences by produceState<Map<String, SharePickerServerPreferences>>(
        initialValue = emptyMap(),
        key1 = sharePickerServers,
    ) {
        if (sharePickerServers.isEmpty()) {
            value = emptyMap()
        } else {
            combine(
                sharePickerServers.map { server ->
                    combine(
                        settingsRepository.favoriteSessionIds(server.id),
                        settingsRepository.sessionCategoryAssignments(server.id),
                    ) { favoriteIds, assignments ->
                        server.id to SharePickerServerPreferences(favoriteIds, assignments)
                    }
                },
            ) { values -> values.toMap() }.collect { value = it }
        }
    }
    val currentConnectedServerIds by rememberUpdatedState(connectedServerIds)
    val localConnectingId = localConnect?.takeIf { attempt ->
        exactNavigationServer(sharePickerServers, attempt.id)?.savedProfileRevision() == attempt
    }?.id
    // Service retries alone must not hide Connect for a runtime that might have stopped in Termux.
    val managedLocalIds = sharePickerServers.filter { usesManagedLocalConnect(it, DistributionPolicy.LOCAL_RUNTIME) }
        .mapTo(mutableSetOf(), ServerConfig::id)
    val currentConnectingServerIds by rememberUpdatedState(
        connectingServerIds - managedLocalIds + listOfNotNull(localConnectingId),
    )

    val currentPage = pageTabForEntry(currentEntry, sharePickerServers, context)

    fun chatTabKey(destination: androidx.navigation.NavBackStackEntry?): String? {
        val entry = if (destination?.destination?.route == Screen.ChatMcp.routePattern &&
            destination.id == navController.currentBackStackEntry?.id
        ) navController.previousBackStackEntry else destination
        if (entry?.destination?.route != Screen.Chat.routePattern) return null
        val args = entry.arguments ?: return null
        val serverId = args.getString(ServerRouteArgument.SERVER_ID.key) ?: return null
        val sessionId = args.getString(ServerRouteArgument.SESSION_ID.key) ?: return null
        if (exactNavigationServer(sharePickerServers, serverId) == null || sessionId.isBlank()) return null
        return args.getString(ServerRouteArgument.OWNER_TAB_KEY.key)?.takeIf { it.isNotBlank() }
            ?: "$serverId:$sessionId"
    }

    fun activateTab(tab: WorkspaceTab) {
        // Changing the viewed tab is navigation only. Offline destinations offer explicit Connect.
        if (tab is PageTab) {
            val route = workspacePageRoute(tab, sharePickerServers) ?: return
            navController.leaveChildSessions()
            if (pageTabForEntry(navController.currentBackStackEntry, sharePickerServers, context)?.key != tab.key) {
                // Different page keys can share a route definition (e.g. two project folders).
                // They need separate SavedStateHandles/ViewModels, not singleTop argument replacement.
                if (!navController.popBackStack(route, false)) navController.navigate(route)
            }
            sessionWorkspace.openPage(tab)
            showTabs = false
            return
        }
        tab as SessionTab
        val serverId = exactNavigationServer(sharePickerServers, tab.serverId)?.id ?: return
        navController.leaveChildSessions()
        val route = Screen.Chat.createRoute(serverId, tab.sessionId)
        val entry = navController.currentBackStackEntry
        if (entry?.destination?.route == Screen.Chat.routePattern) {
            if (entry.arguments?.getString(ServerRouteArgument.SERVER_ID.key) == serverId &&
                entry.arguments?.getString(ServerRouteArgument.SESSION_ID.key) == tab.sessionId) {
                showTabs = false
                return
            }
            navController.popBackStack()
        }
        navController.navigate(route) { launchSingleTop = true }
        showTabs = false
    }

    fun restoreClosedTab(key: String? = null, sessionsOnly: Boolean = false) {
        val entry = sessionWorkspace.state.value.closed.lastOrNull { entry ->
            (key == null || entry.tab.key == key) && (!sessionsOnly || entry.tab is SessionTab) && workspaceTabAvailable(entry.tab, sharePickerServers)
        } ?: return
        sessionWorkspace.restoreClosed(entry.tab.key)?.let(::activateTab)
    }

    fun closeTabs(keys: Set<String>, keepSwitcher: Boolean = false, notify: Boolean = true) {
        if (keys.isEmpty()) return
        val ownerClosed = navController.currentChildEntry()?.arguments?.getString(ServerRouteArgument.OWNER_TAB_KEY.key) in keys
        if (ownerClosed) navController.leaveChildSessions()
        val entry = navController.currentBackStackEntry
        val activeKey = pageTabForEntry(entry, sharePickerServers, context)?.key
            ?: chatTabKey(entry)
        val nextKey = sessionWorkspace.closeTabs(keys, activeKey, sessionsOnly = keepSwitcher)
        if (activeKey != nextKey) {
            val available = sessionWorkspace.tabs.filter { (!keepSwitcher || it is SessionTab) && workspaceTabAvailable(it, sharePickerServers) }
            val next = available.firstOrNull { it.key == nextKey } ?: available.firstOrNull()
            if (next != null) activateTab(next) else navController.popBackStack(Screen.Home.route, false)
        }
        if (keepSwitcher) showTabs = true
        if (!notify) return
        desktopUndoJob?.cancel()
        desktopSnackbar.currentSnackbarData?.dismiss()
        desktopUndoJob = navigationScope.launch {
            val message = if (keys.size == 1) R.string.session_tab_closed else R.string.tabs_closed
            if (desktopSnackbar.showSnackbar(context.getString(message), context.getString(R.string.chat_restore),
                    duration = SnackbarDuration.Short) == SnackbarResult.ActionPerformed) {
                keys.forEach { sessionWorkspace.restoreClosed(it) }
                sessionWorkspace.tabs.firstOrNull { it.key == activeKey }?.let(::activateTab)
            }
        }
    }

    fun tabAction(tab: WorkspaceTab, action: SessionTabAction) {
        val kind = when (action) {
            SessionTabAction.CLOSE -> dev.minios.ocremote.data.repository.TabCloseKind.SINGLE
            SessionTabAction.CLOSE_OTHERS -> dev.minios.ocremote.data.repository.TabCloseKind.OTHERS
            SessionTabAction.CLOSE_RIGHT -> dev.minios.ocremote.data.repository.TabCloseKind.RIGHT
            else -> null
        }
        if (kind != null) { closeTabs(sessionWorkspace.state.value.closeKeys(tab.key, kind, sessionsOnly = showTabs), showTabs); return }
        when (action) {
            SessionTabAction.OPEN_RIGHT -> { insertionAnchor = tab.key; openSessionPicker = true; showTabs = true }
            SessionTabAction.PIN -> sessionWorkspace.pin(tab.key, !tab.pinned)
            SessionTabAction.REOPEN -> restoreClosedTab(sessionsOnly = showTabs)
            SessionTabAction.HISTORY -> showClosedTabs = true
            else -> {
                val entry = navController.currentBackStackEntry
                val displayedMenuKey = if (action == SessionTabAction.OPEN_MENU &&
                    entry?.destination?.route == Screen.Chat.routePattern) {
                    displayedSessionMenuKey(tab.key, entry.arguments?.getString(ServerRouteArgument.SERVER_ID.key),
                        entry.arguments?.getString(ServerRouteArgument.SESSION_ID.key),
                        entry.arguments?.getString(ServerRouteArgument.OWNER_TAB_KEY.key))
                } else null
                if (displayedMenuKey != null) {
                    // Opening the current chat's menu must not activate its owner and pop children.
                    showTabs = false
                    pendingTabAction = displayedMenuKey to action
                } else {
                    activateTab(tab)
                    pendingTabAction = tab.key to action
                }
            }
        }
    }

    LaunchedEffect(currentEntry, sessionFeatures.tabs, activeServer?.id) {
        if (currentEntry?.destination?.route != Screen.Chat.routePattern || activeServer == null) terminalModeActive = false
        if (!sessionFeatures.tabs) {
            showTabs = false
            return@LaunchedEffect
        }
        val entry = currentEntry ?: return@LaunchedEffect
        if (!entry.arguments?.getString(ServerRouteArgument.OWNER_TAB_KEY.key).isNullOrBlank()) return@LaunchedEffect
        if (entry.destination.route == Screen.Chat.routePattern) {
            val serverId = activeServer?.id ?: return@LaunchedEffect
            val sessionId = entry.arguments?.getString(ServerRouteArgument.SESSION_ID.key).orEmpty()
            if (sessionId.isNotBlank()) {
                sessionWorkspace.open(serverId, sessionId,
                    sharePickerSessions.firstOrNull { it.id == sessionId && it.serverId == serverId }?.title.orEmpty())
                val retained = sessionWorkspace.tabs.filterIsInstance<SessionTab>().sortedByDescending { it.lastActive }
                    .take(3).mapTo(mutableSetOf()) { it.key }
                sessionWorkspace.tabs.filterIsInstance<SessionTab>().filter { it.key !in retained }.forEach { tab ->
                    val busy = sessionStatuses[tab.key]
                    val reducer = eventReducer.forServer(tab.serverId)
                    if (tab.serverId in connectedServerIds &&
                        busy !is dev.minios.ocremote.domain.model.SessionStatus.Busy &&
                        busy !is dev.minios.ocremote.domain.model.SessionStatus.Retry &&
                        reducer.pendingInteractions.value.none { it.sessionId == tab.sessionId } &&
                        reducer.promptDeliveries.value.values.none { it.sessionId == tab.sessionId }) {
                        reducer.clearSessionHistory(tab.sessionId)
                    }
                }
            }
        }
    }

    // The intent collector outlives the first saved-server read.
    val latestShareServers by rememberUpdatedState(sharePickerServers)
    // Receive external content into the same target selection for text and attachments.
    LaunchedEffect(sharedAttachmentsFlow) {
        sharedAttachmentsFlow.collect { event ->
            sharedAttachmentsFlow.resetReplayCache()
            if (shares.delivery?.id == event.deliveryId) {
                onExternalIntentHandled(event.deliveryId)
                return@collect
            }
            shares.receive(event)
            onExternalIntentHandled(event.deliveryId)
            if (shares.delivery?.id != event.deliveryId) return@collect
            showSharePicker = false
            reopenSharePickerAfterConnect = false

            // If we're already in a ChatScreen, target the current session directly
            val currentRoute = navController.currentDestination?.route
            if (currentRoute == Screen.Chat.routePattern) {
                val currentSessionId = navController.currentBackStackEntry
                    ?.arguments?.getString(ServerRouteArgument.SESSION_ID.key)
                val currentServerId = navController.currentBackStackEntry
                    ?.arguments?.getString(ServerRouteArgument.SERVER_ID.key)
                if (!currentSessionId.isNullOrBlank() && currentServerId != null &&
                    currentServerId in currentConnectedServerIds &&
                    exactNavigationServer(latestShareServers, currentServerId) != null) {
                    shares.select(currentServerId, currentSessionId)
                    return@collect
                }
            }

            // Otherwise, show the session picker. Its server/session data stays reactive.
            showSharePicker = true
        }
    }

    // Keep the share pending while the user connects a server from Home.
    LaunchedEffect(
        reopenSharePickerAfterConnect,
        showSharePicker,
        pendingShare,
        connectedServerIds,
    ) {
        if (shouldReopenSharePicker(
                waitingForConnection = reopenSharePickerAfterConnect,
                pickerVisible = showSharePicker,
                hasPendingShare = pendingShare?.hasContent == true,
                targetSessionId = pendingShare?.sessionId,
                hasConnectedServers = connectedServerIds.isNotEmpty(),
            )
        ) {
            reopenSharePickerAfterConnect = false
            showSharePicker = true
        }
    }

    val shareCreationEntry = shares.delivery?.creationEntryId
    LaunchedEffect(shareCreationEntry, currentEntry?.id) {
        val current = navController.currentBackStackEntry ?: return@LaunchedEffect
        val creationOwnerId = navController.worktreeSessionListEntry(current)?.id ?: current.id
        if (shareCreationEntry != null && creationOwnerId != shareCreationEntry) {
            shares.delivery?.takeIf { it.creationEntryId == shareCreationEntry }?.let { shares.clear(it.id) }
        }
    }

    SessionNotificationIngress(
        deliveries = sessionNotifications,
        foreground = navigationForeground,
        isForegroundNow = {
            navigationLifecycleOwner.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
        },
        read = { serverRepository.servers.first() },
        retrySavedServerRead = serverRepository::retrySavedServerRead,
        isPushTarget = { serverId, revision -> isPushTarget(context, serverId, revision) },
    ) { target, requiresExplicitLocalConnect ->
        // Notification taps always open native chat. The web preference belongs to the chat menu.
        // Avoid an offline SSE retry loop hiding the explicit managed-runtime Connect action.
        // A selected push profile resumes through the normal foreground lifecycle. A pending
        // tap must not issue an explicit Connect that can override a disconnect during admission.
        if (target.profileRevision == null && !requiresExplicitLocalConnect) connectionCommands.connect(target.serverId)
        navController.leaveChildSessions()
        val route = Screen.Chat.createRoute(target.serverId, target.sessionId)
        val entry = navController.currentBackStackEntry
        if (entry?.destination?.route == Screen.Chat.routePattern) {
            if (entry.arguments?.getString(ServerRouteArgument.SERVER_ID.key) == target.serverId &&
                entry.arguments?.getString(ServerRouteArgument.SESSION_ID.key) == target.sessionId
            ) return@SessionNotificationIngress
            // Different targets must not share a Chat ViewModel/SavedStateHandle.
            navController.popBackStack()
            navController.navigate(route)
        } else {
            navController.navigate(route) { launchSingleTop = true }
        }
    }

    LaunchedEffect(Unit) {
        syncSettingsFlow.collect {
            syncSettingsFlow.resetReplayCache()
            navController.navigate(Screen.SyncSettings.route) { launchSingleTop = true }
        }
    }

    val latestResolveVoiceCall by rememberUpdatedState(resolveVoiceCall)
    val latestVoiceCallRuntime by rememberUpdatedState(voiceCallRuntime)
    LaunchedEffect(voiceCallFlow, voiceOpening) {
        voiceCallFlow?.collect { id ->
            voiceCallFlow.resetReplayCache()
            voiceOpening.openFromNotification(navController) {
                voiceRouteForNotification(id, latestVoiceCallRuntime, latestResolveVoiceCall)
            }
        }
    }
    // A voice navigation action is a request to the existing UI, never a coding prompt.
    // Known sessions use reducer state; uncached roots require fresh authenticated verification
    // in VoiceAppTools before its private one-shot navigation command is created.
    LaunchedEffect(voiceAppNavigation) {
        voiceAppNavigation?.commands?.collect { command ->
            if (!voiceAppNavigation.isPending(command.id)) return@collect
            var opened = false
            try {
                val server = exactNavigationServer(serverRepository.servers.first(), command.serverId)
                val session = eventReducer.sessions.value.singleOrNull {
                    it.serverId == command.serverId && it.id == command.sessionId &&
                        !it.isArchived && !it.isVoiceReasoning && it.parentId == null
                }
                if (server != null && (session != null || command.verifiedRemoteRoot) &&
                    voiceAppNavigation.isPending(command.id)) {
                    val route = Screen.Chat.createRoute(server.id, command.sessionId)
                    navController.leaveChildSessions()
                    navController.navigate(route)
                    val destination = navController.currentBackStackEntry
                    opened = destination?.destination?.route == Screen.Chat.routePattern &&
                        destination.arguments?.getString(ServerRouteArgument.SERVER_ID.key) == server.id &&
                        destination.arguments?.getString(ServerRouteArgument.SESSION_ID.key) == command.sessionId
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                voiceAppNavigation.acknowledge(command.id, false)
                throw cancel
            } catch (error: Exception) {
                Log.w(TAG, "Voice navigation failed: " + error.javaClass.simpleName)
            }
            voiceAppNavigation.acknowledge(command.id, opened)
        }
    }

    NavigationWindow { desktopTabs ->
        if (showSharePicker && pendingShare?.hasContent == true) {
            ShareTargetPickerDialog(
                servers = sharePickerServers,
                sessions = sharePickerSessions,
                serverSessions = sharePickerServerSessions,
                connectedServerIds = connectedServerIds,
                preferencesByServer = sharePickerPreferences.mapValues { (_, preferences) ->
                    preferences.copy(
                        favoriteIds = if (sessionFeatures.favorites) preferences.favoriteIds else emptyList(),
                        categoryAssignments = if (sessionFeatures.categories) preferences.categoryAssignments else emptyMap(),
                    )
                },
                favoriteOrder = if (sessionFeatures.favorites) sharePickerFavoriteOrder else emptyList(),
                categories = if (sessionFeatures.categories) sharePickerCategories else emptyList(),
                attachmentCount = pendingShare.uris.size,
                onSelectSession = { server, session ->
                    showSharePicker = false
                    reopenSharePickerAfterConnect = false
                    shares.select(server.id, session.id)
                    val route = Screen.Chat.createRoute(server.id, session.id)
                    Log.i(TAG, "Share → navigating to session ${session.id} on ${server.displayName}")
                    navController.leaveChildSessions()
                    if (navController.currentDestination?.route == Screen.Chat.routePattern) navController.popBackStack()
                    navController.navigate(route) { launchSingleTop = true }
                },
                onNewSession = { server ->
                    showSharePicker = false
                    reopenSharePickerAfterConnect = false
                    Log.i(TAG, "Share → navigating to session list on ${server.displayName}")
                    navController.openSharedSessionCreation(server.id, shares)
                },
                onManageServers = {
                    showSharePicker = false
                    reopenSharePickerAfterConnect = connectedServerIds.isEmpty()
                    navController.navigate(Screen.Home.route) {
                        launchSingleTop = true
                        popUpTo(Screen.Home.route)
                    }
                    if (sharePickerServers.isEmpty()) addServerRequest++
                },
                onDismiss = {
                    showSharePicker = false
                    reopenSharePickerAfterConnect = false
                    shares.clear()
                },
            )
        }
        val hasWorkspaceTabs = desktopTabs && sessionFeatures.tabs
        val latestHasWorkspaceTabs by rememberUpdatedState(hasWorkspaceTabs)
        LaunchedEffect(currentPage, hasWorkspaceTabs) {
            if (hasWorkspaceTabs && currentPage != null) sessionWorkspace.openPage(currentPage)
        }
        val windowTabs = NavigationWindowTabs(
            workspace = workspace,
            servers = sharePickerServers,
            sessions = sharePickerSessions,
            statuses = sessionStatuses,
            attention = attentionSessionKeys,
            connected = connectedServerIds,
            activeKey = currentPage?.key ?: chatTabKey(currentEntry),
        )
        val currentRoute = currentEntry?.destination?.route
        val approval by voiceUserApproval?.pending?.collectAsState()
            ?: remember { mutableStateOf(null) }
        // The retained call owns media. The overlay only records the UI beneath its floating orb.
        val ongoingCall = voiceCallRuntime?.state?.collectAsState()?.value
        VoiceInAppOverlay(
            snapshot = ongoingCall,
            owners = voiceOwners,
            enabled = currentRoute != Screen.Voice.routePattern && currentRoute != Screen.VoiceSettings.route,
            retainSource = voiceOpening.retainsSource(currentEntry),
            returning = voiceOpening.returningToOrbForOverlay(currentEntry),
            onOpen = { call, entrance -> openVoice(call.launch, entrance) },
            onOpenIdle = { idle, entrance -> openVoice(idle.launch, entrance) },
            confirmationPending = approval != null,
        ) {
            NavigationWindowContent(
                nav = navController,
                desktopTabs = desktopTabs,
                tabsEnabled = sessionFeatures.tabs,
                terminalModeActive = terminalModeActive,
                tabs = windowTabs,
                sessionActive = currentRoute == Screen.Chat.routePattern && activeServer != null,
                homeActive = currentRoute == Screen.Home.route,
                onSelect = ::activateTab,
                onClose = { closeTabs(setOf(it.key)) },
                onRestore = { restoreClosedTab() },
                onOrder = sessionWorkspace::reorder,
                onAdd = { insertionAnchor = null; openSessionPicker = true; showTabs = true },
                onHistory = { showClosedTabs = true },
                onTabAction = ::tabAction,
                onOpenVoice = { openVoice() },
                onAddServer = ::requestAddServer,
            ) { hostModifier ->
                val forward = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1 else -1
                NavHost(
                    modifier = hostModifier,
                    navController = navController,
                    startDestination = Screen.Home.route,
                    // Worktrees swaps pages (or hands off to one desktop modal), without crossfading the list underneath.
                    enterTransition = {
                        if (initialState.destination.route == Screen.Worktrees.routePattern ||
                            targetState.destination.route == Screen.Worktrees.routePattern
                        ) EnterTransition.None else if (isNestedChatNavigation(initialState, targetState)) {
                            fadeIn(tween(280)) + slideInHorizontally(tween(280)) { forward * it / 5 }
                        } else fadeIn(tween(700))
                    },
                    exitTransition = {
                        if (initialState.destination.route == Screen.Worktrees.routePattern ||
                            targetState.destination.route == Screen.Worktrees.routePattern
                        ) ExitTransition.None else if (isNestedChatNavigation(initialState, targetState)) {
                            fadeOut(tween(280)) + slideOutHorizontally(tween(280)) { -forward * it / 10 }
                        } else fadeOut(tween(700))
                    },
                    popEnterTransition = {
                        if (initialState.destination.route == Screen.Worktrees.routePattern ||
                            targetState.destination.route == Screen.Worktrees.routePattern
                        ) EnterTransition.None else if (isNestedChatNavigation(targetState, initialState)) {
                            fadeIn(tween(280)) + slideInHorizontally(tween(280)) { -forward * it / 10 }
                        } else fadeIn(tween(700))
                    },
                    popExitTransition = {
                        if (initialState.destination.route == Screen.Worktrees.routePattern ||
                            targetState.destination.route == Screen.Worktrees.routePattern
                        ) ExitTransition.None else if (isNestedChatNavigation(targetState, initialState)) {
                            fadeOut(tween(280)) + slideOutHorizontally(tween(280)) { forward * it / 5 }
                        } else fadeOut(tween(700))
                    },
                ) {
                    val savedServers = serverRepository.savedServerRegistry
                    globalSettingsDestinations(navController, showTopBar = { !latestHasWorkspaceTabs })
                    composable(Screen.Home.route) {
                        if (registry == SavedServerRegistry.Unavailable) {
                            NavigationUnavailable(R.string.saved_servers_read_unavailable, onRetry = recovery.retryRead)
                            return@composable
                        }
                        val rejected by connectionState.authenticationRequired.collectAsState()
                        HomeScreen(
                            desktopMode = desktopTabs,
                            onOpenUpdateDetails = {
                                navController.navigate(Screen.UpdateDetails.route) { launchSingleTop = true }
                            },
                            onOpenVoice = { openVoice() },
                            openTabCount = openTabs.count { it is SessionTab },
                            onOpenTabs = ::openTabsOverlay,
                            addServerRequest = addServerRequest,
                            onAddServerRequestHandled = { addServerRequest = 0 },
                            onNavigateToSessions = { serverId ->
                                navController.navigate(Screen.SessionList.createRoute(serverId))
                            },
                            onNavigateToCrossServerSessions = { navController.navigate(Screen.CrossServerSessions.route) },
                            onNavigateToServerSettings = { serverId ->
                                navController.navigate(Screen.ServerSettings.createRoute(serverId))
                            },
                            onNavigateToSettings = { navController.navigate(Screen.Settings.route) },
                            onNavigateToAbout = { navController.navigate(Screen.About.route) },
                            authenticationRequired = { it.savedProfileRevision()?.let(rejected::contains) == true },
                            hostServerForm = false,
                            viewModel = homeViewModel,
                        )
                    }
                    voiceDialogDestination { entry ->
                        if (entry.arguments?.getBoolean("settingsOnly") == true) {
                            // A restored legacy settings window should become the settings
                            // page without ever attaching a call presentation.
                            LaunchedEffect(entry) {
                                if (navController.currentBackStackEntry == entry) {
                                    navController.navigate(Screen.VoiceSettings.route) { launchSingleTop = true }
                                }
                            }
                            return@voiceDialogDestination
                        }
                        dev.minios.ocremote.ui.screens.server.VoiceScreen(
                            callSnapshot = voiceCallRuntime?.state?.collectAsState()?.value,
                            confirmationPending = voiceUserApproval?.pending?.collectAsState()?.value != null,
                            entrance = voiceOpening.takeFor(entry),
                            returning = voiceOpening.returningToOrb(entry),
                            onMinimize = { placement, onLeaving ->
                                voiceOpening.minimize(navController, entry, placement, onLeaving)
                            },
                            onNavigateBack = {
                                if (navController.currentBackStackEntry?.id == entry.id) navController.popBackStack()
                            },
                            onOpenSession = { launch ->
                                val previous = navController.previousBackStackEntry
                                val matchingChat = previous?.destination?.route == Screen.Chat.routePattern &&
                                    previous.arguments?.getString(ServerRouteArgument.SERVER_ID.key) == launch.serverId &&
                                    previous.arguments?.getString(ServerRouteArgument.SESSION_ID.key) == launch.sessionId
                                // VoiceScreen supplies only its retained guard's still-valid original launch.
                                when (val destination = voiceCodingNavigation(
                                    launch,
                                    exactNavigationServer(sharePickerServers, launch.serverId),
                                    eventReducer.forServer(launch.serverId).sessions.value.map {
                                        it.copy(serverId = launch.serverId)
                                    },
                                    previousMatches = matchingChat,
                                    targetCurrent = true,
                                )) {
                                    VoiceCodingNavigation.Pop -> navController.popBackStack()
                                    is VoiceCodingNavigation.Open -> {
                                        navController.navigate(destination.route) { launchSingleTop = true }
                                        true
                                    }
                                    null -> false
                                }
                            },
                        )
                    }
                    serverSettingsDestinations(
                        navController, savedServers, recovery,
                        events = eventReducer,
                        isConnected = { it in currentConnectedServerIds },
                        isConnecting = { it in currentConnectingServerIds },
                        connect = { entry, server -> connectExplicit(entry, server) },
                        showTopBar = { !latestHasWorkspaceTabs },
                    )
                    sessionDestinations(
                        nav = navController,
                        savedServers = savedServers,
                        recovery = recovery,
                        isConnected = { it in currentConnectedServerIds },
                        isConnecting = { it in currentConnectingServerIds },
                        connect = { entry, server -> connectExplicit(entry, server) },
                        shares = shares,
                        settings = settingsRepository,
                        sessions = { sharePickerSessions },
                        isForeground = { navigationForeground },
                        currentEntryId = { currentEntry?.id },
                        ownerTabKey = ::chatTabKey,
                        voiceCallRuntime = voiceCallRuntime,
                        voiceAssistantConfigured = voiceAssistantConfigured,
                        openVoice = { openVoice(it) },
                        chrome = SessionChatChrome(
                            desktopTabs = desktopTabs,
                            tabsOverlayVisible = { tabsVisibility.currentState || tabsVisibility.targetState },
                            openTabCount = { openTabs.count { it is SessionTab } },
                            requestedTabAction = { key -> pendingTabAction?.takeIf { it.first == key }?.second },
                            onTabActionHandled = { key ->
                                if (pendingTabAction?.first == key) pendingTabAction = null
                            },
                            onTerminalFocusChange = { terminalModeActive = it },
                            onOpenTabs = ::openTabsOverlay,
                            onAddServer = ::requestAddServer,
                        ),
                        onWebOpeningFailed = {
                            navigationScope.launch { desktopSnackbar.showSnackbar(context.getString(R.string.web_opening_failed)) }
                        },
                    )
                }
            }
            CompactTabsOverlay(
                visibleState = tabsVisibility,
                tabs = windowTabs,
                serverSessions = sharePickerServerSessions,
                sessionWorkspace = sessionWorkspace,
                openSessionPicker = openSessionPicker,
                onSelect = { tab ->
                    insertionAnchor?.let { sessionWorkspace.openAfter(tab, it) }
                    insertionAnchor = null
                    activateTab(tab)
                },
                onClose = { tab -> closeTabs(setOf(tab.key), keepSwitcher = true, notify = false) },
                onUndo = { restoreClosedTab(sessionsOnly = true) },
                onAdd = { showTabs = false; navController.openServersHome() },
                onDismiss = { showTabs = false; insertionAnchor = null },
                onSessionPickerOpened = { openSessionPicker = false },
                onPickerDismissed = { insertionAnchor = null },
                onTabAction = ::tabAction,
                onHistory = { showClosedTabs = true },
            )
        }
        val createdMessageNotice = voiceAppNavigation?.createdMessageNotice?.collectAsState()?.value
        LaunchedEffect(createdMessageNotice?.id, navigationForeground) {
            val notice = createdMessageNotice ?: return@LaunchedEffect
            if (!navigationForeground) return@LaunchedEffect
            val message = if (notice.recovery == dev.minios.ocremote.data.voice.VoiceCreatedMessageRecovery.NOT_SUBMITTED)
                R.string.voice_created_message_not_submitted else R.string.voice_created_message_unconfirmed
            val selected = desktopSnackbar.showSnackbar(context.getString(message), context.getString(R.string.open),
                duration = SnackbarDuration.Long)
            voiceAppNavigation?.acknowledgeCreatedMessageNotice(notice.id)
            if (selected == SnackbarResult.ActionPerformed)
                voiceAppNavigation?.open(notice.serverId, notice.sessionId, verifiedRemoteRoot = true)
        }
        val sessionDraft = voiceAppNavigation?.draft?.collectAsState()?.value
        sessionDraft?.let { draft ->
            dev.minios.ocremote.ui.screens.server.VoiceSessionDraftDialog(
                draft = draft,
                serverName = sharePickerServers.singleOrNull { it.id == draft.serverId }?.displayName ?: draft.serverId,
                onShown = { voiceAppNavigation?.draftShown(draft.id) },
                onDismiss = { voiceAppNavigation?.dismissDraft(draft.id) },
                onSubmit = { title, text ->
                    navigationScope.launch { voiceAppNavigation?.submitDraft(draft.id, title, text) }
                })
        }
        // Permission/form replies requested by a voice model are gated by a real visible
        // app confirmation. The model has no path to complete this approval without UI input.
        approval?.let { request ->
            dev.minios.ocremote.ui.screens.server.VoiceApprovalDialog(request) { allowed ->
                voiceUserApproval?.complete(request.id, allowed)
            }
        }
        // Home and authentication recovery use the same editor and its revision-guarded save.
        HomeServerForm(homeViewModel)
        NavigationWindowFeedback(
            desktopTabs = desktopTabs,
            tabs = windowTabs,
            showClosedTabs = showClosedTabs,
            onRestore = { showClosedTabs = false; restoreClosedTab(it) },
            onDismiss = { showClosedTabs = false },
            snackbar = desktopSnackbar,
        )
    }
}

/**
 * Dialog shown when content is shared into the app via ACTION_SEND.
 * Lists recent sessions from servers that have SSE data loaded,
 * grouped by server. User taps a session to add the shared content to its draft.
 */
@Composable
internal fun ShareTargetPickerDialog(
    servers: List<ServerConfig>,
    sessions: List<Session>,
    serverSessions: Map<String, Set<String>>,
    connectedServerIds: Set<String>,
    preferencesByServer: Map<String, SharePickerServerPreferences>,
    favoriteOrder: List<String>,
    categories: List<SessionCategory>,
    attachmentCount: Int,
    onSelectSession: (server: ServerConfig, session: Session) -> Unit,
    onNewSession: (server: ServerConfig) -> Unit,
    onManageServers: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val dateFormat = remember { SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()) }
    val isAmoled = isAmoledTheme()
    val desktop = LocalSettingsDesktopLayout.current
    var query by rememberSaveable { mutableStateOf("") }
    val listState = rememberLazyListState()
    val updateQuery: (String) -> Unit = { value ->
        if (query != value) {
            query = value
            listState.requestScrollToItem(0)
        }
    }
    val focusManager = LocalFocusManager.current

    val items = remember(
        servers,
        sessions,
        serverSessions,
        connectedServerIds,
        preferencesByServer,
        favoriteOrder,
        categories,
        query,
    ) {
        buildSharePickerItems(
            servers = servers,
            sessions = sessions,
            serverSessions = serverSessions,
            connectedServerIds = connectedServerIds,
            preferencesByServer = preferencesByServer,
            favoriteOrder = favoriteOrder,
            categories = categories,
            query = query,
        )
    }

    // Servers that have sessions loaded (for the "New session" option)
    val activeServers = remember(servers, connectedServerIds) {
        connectedShareServers(servers, connectedServerIds)
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        if (!desktop) ResizeFloatingDialogForIme()
        Surface(
            modifier = Modifier
                .widthIn(max = 840.dp).fillMaxWidth(0.92f)
                .widthIn(max = 560.dp)
                .then(
                    if (isAmoled) {
                        Modifier.border(
                            width = 1.dp,
                            color = MaterialTheme.colorScheme.outlineVariant,
                            shape = RoundedCornerShape(28.dp),
                        )
                    } else {
                        Modifier
                    },
                ),
            shape = RoundedCornerShape(28.dp),
            color = if (isAmoled) Color.Black else MaterialTheme.colorScheme.surfaceContainerLowest,
            tonalElevation = if (isAmoled) 0.dp else 6.dp,
        ) {
            SharePickerColumn(modifier) { short ->
                val compactChrome = short && activeServers.isNotEmpty()
                // With the IME open in a short phone window, share the Close row with the heading.
                val headingInFooter = compactChrome && !desktop
                if (!headingInFooter) {
                    Row(
                        Modifier.fillMaxWidth().padding(
                            start = 24.dp,
                            end = 12.dp,
                            top = if (compactChrome) 4.dp else 20.dp,
                            bottom = if (compactChrome) 4.dp else 14.dp,
                        ),
                        verticalAlignment = Alignment.Top,
                    ) {
                        SharePickerHeading(attachmentCount, Modifier.weight(1f), compact = compactChrome)
                        if (desktop) SettingsModalClose(onClose = onDismiss)
                    }
                }

                when {
                    activeServers.isEmpty() -> {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .then(
                                    if (desktop) Modifier else Modifier.weight(1f, fill = false)
                                        .verticalScroll(rememberScrollState()),
                                )
                                .padding(start = 24.dp, end = 24.dp, bottom = 24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Surface(
                                modifier = Modifier.size(64.dp),
                                shape = RoundedCornerShape(20.dp),
                                color = if (isAmoled) Color.Black else MaterialTheme.colorScheme.secondaryContainer,
                                border = if (isAmoled) {
                                    BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.72f))
                                } else null,
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        Lucide.CloudOff,
                                        contentDescription = null,
                                        modifier = Modifier.size(30.dp),
                                        tint = if (isAmoled) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSecondaryContainer
                                        },
                                    )
                                }
                            }
                            Text(
                                text = stringResource(R.string.share_no_connected_servers),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            if (attachmentCount > 0) Text(
                                text = stringResource(R.string.share_no_servers_body),
                                modifier = Modifier.fillMaxWidth(),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                            )
                            AppPrimaryButton(
                                onClick = onManageServers,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 4.dp),
                            ) {
                                Icon(
                                    imageVector = if (servers.isEmpty()) Lucide.Plus else Lucide.Server,
                                    contentDescription = null,
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    stringResource(
                                        if (servers.isEmpty()) R.string.share_add_server else R.string.share_manage_servers,
                                    ),
                                )
                            }
                        }
                    }
                    else -> {
                        Surface(
                            modifier = Modifier.fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = if (compactChrome) 4.dp else 8.dp)
                                .height(48.dp),
                            shape = AppPickerItemShape,
                            color = if (isAmoled) Color.Black else MaterialTheme.colorScheme.surfaceContainerLow,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        ) {
                            Row(
                                Modifier.padding(start = 12.dp, end = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(Lucide.Search, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                BasicTextField(
                                    value = query,
                                    onValueChange = updateQuery,
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                    textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                    keyboardActions = KeyboardActions(onSearch = { focusManager.clearFocus() }),
                                    decorationBox = { field ->
                                        Box(contentAlignment = Alignment.CenterStart) {
                                            if (query.isEmpty()) Text(
                                                stringResource(R.string.session_tabs_search),
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            field()
                                        }
                                    },
                                )
                                if (query.isNotEmpty()) IconButton(onClick = { updateQuery("") }) {
                                    Icon(Lucide.X, stringResource(R.string.cancel), Modifier.size(18.dp))
                                }
                            }
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))

                        LazyColumn(
                            modifier = Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 440.dp),
                            state = listState,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = if (compactChrome) 4.dp else 12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (items.isEmpty()) item { SharePickerEmptyState(query.isBlank(), attachmentCount > 0) }
                            items(items, key = { "session:${it.server.id}/${it.session.id}" }) { item ->
                                SharePickerResultRow(item, activeServers.size > 1, dateFormat, isAmoled) {
                                    onSelectSession(item.server, item.session)
                                }
                            }
                            item { HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)) }
                            items(activeServers, key = { "new-session:${it.id}" }) { server ->
                                ShareNewSessionRow(server, activeServers.size > 1, onNewSession)
                            }
                        }
                    }
                }
                if (!desktop) {
                    Row(
                        Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp, bottom = 4.dp),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (headingInFooter) SharePickerHeading(attachmentCount, Modifier.weight(1f), compact = true)
                        SettingsModalClose(onClose = onDismiss)
                    }
                }
            }
        }
    }
}

@Composable
private fun SharePickerColumn(modifier: Modifier, content: @Composable ColumnScope.(short: Boolean) -> Unit) {
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val short = maxHeight < 240.dp
        Column(Modifier.fillMaxWidth()) { content(short) }
    }
}

@Composable
private fun SharePickerHeading(attachmentCount: Int, modifier: Modifier, compact: Boolean = false) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(if (compact) 0.dp else 3.dp)) {
        Text(
            text = stringResource(
                if (attachmentCount > 0) R.string.share_send_attachments_to else R.string.voice_choose_session,
            ),
            style = if (compact) MaterialTheme.typography.titleSmall else MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
            maxLines = if (compact) 1 else Int.MAX_VALUE,
            overflow = TextOverflow.Ellipsis,
        )
        if (attachmentCount > 0) Text(
            text = if (attachmentCount == 1) stringResource(R.string.attachment_count_single)
                else stringResource(R.string.attachment_count_multiple, attachmentCount),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = if (compact) 1 else Int.MAX_VALUE,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun SharePickerEmptyState(noQuery: Boolean, hasAttachments: Boolean) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            Lucide.MessageCircle,
            contentDescription = null,
            modifier = Modifier.size(32.dp).mirrorForRtl(),
            tint = MaterialTheme.colorScheme.primary,
        )
        Text(
            text = stringResource(if (noQuery) R.string.share_no_sessions else R.string.sessions_no_search_results),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )
        if (noQuery && hasAttachments) Text(
            text = stringResource(R.string.share_create_session_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
    }
}

@Composable
private fun SharePickerResultRow(
    item: SharePickerItem,
    multipleServers: Boolean,
    dateFormat: SimpleDateFormat,
    isAmoled: Boolean,
    onClick: () -> Unit,
) {
    val projectName = item.session.directory.trimEnd('/').substringAfterLast('/').ifEmpty { null }
    val subtitle = buildString {
        if (projectName != null) append(projectName)
        if (multipleServers) {
            if (isNotEmpty()) append(" · ")
            append(item.server.displayName)
        }
    }
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = if (isAmoled) Color.Black else Color.Transparent,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isAmoled) 1f else 0.55f)),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Surface(
                modifier = Modifier.size(40.dp),
                shape = RoundedCornerShape(12.dp),
                color = if (isAmoled) Color.Black else MaterialTheme.colorScheme.primaryContainer,
                border = if (isAmoled) {
                    BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.72f))
                } else null,
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        Lucide.MessageCircle,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp).mirrorForRtl(),
                        tint = if (isAmoled) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
            }
            Column(Modifier.weight(1f)) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (item.isFavorite) {
                        Icon(
                            Lucide.Star,
                            contentDescription = stringResource(R.string.session_favorite),
                            modifier = Modifier.size(14.dp),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                    Text(
                        text = item.session.title ?: stringResource(R.string.session_untitled),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (item.category != null || subtitle.isNotBlank()) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        item.category?.let { category ->
                            val categoryColor = sessionCategoryColor(category.color)
                            Icon(
                                sessionCategoryIcon(category.icon),
                                contentDescription = category.name,
                                modifier = Modifier.size(13.dp),
                                tint = categoryColor,
                            )
                            Text(
                                text = category.name,
                                style = MaterialTheme.typography.labelSmall,
                                color = categoryColor,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (subtitle.isNotBlank()) {
                            Text(
                                text = subtitle,
                                modifier = Modifier.weight(1f),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
            Text(
                text = dateFormat.format(Date(item.session.time.updated)),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ShareNewSessionRow(server: ServerConfig, multipleServers: Boolean, onNewSession: (ServerConfig) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).clickable { onNewSession(server) }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(Lucide.Plus, contentDescription = null, modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
        Text(
            text = if (multipleServers) stringResource(R.string.sessions_new_on_server, server.displayName)
                else stringResource(R.string.sessions_new_short),
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
        )
    }
}
