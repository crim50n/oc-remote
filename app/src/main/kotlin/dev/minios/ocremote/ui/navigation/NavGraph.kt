package dev.minios.ocremote.ui.navigation

import com.composables.icons.lucide.*
import dev.minios.ocremote.ui.components.mirrorForRtl

import dev.minios.ocremote.logging.AppLogger as Log
import androidx.compose.foundation.clickable
import androidx.compose.foundation.border
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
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
import dev.minios.ocremote.ui.screens.home.HomeScreen
import dev.minios.ocremote.ui.screens.home.HomeServerForm
import dev.minios.ocremote.ui.screens.home.HomeViewModel
import dev.minios.ocremote.ui.screens.home.usesManagedLocalConnect
import dev.minios.ocremote.ui.components.isAmoledTheme
import dev.minios.ocremote.ui.components.AppPrimaryButton
import dev.minios.ocremote.ui.components.AppPickerItemShape
import dev.minios.ocremote.ui.components.sessionCategoryColor
import dev.minios.ocremote.ui.components.sessionCategoryIcon
import dev.minios.ocremote.ui.screens.server.VoiceInAppOverlay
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
    hasPendingAttachments: Boolean,
    targetSessionId: String?,
    hasConnectedServers: Boolean,
): Boolean = waitingForConnection && !pickerVisible && hasPendingAttachments &&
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
    fun openVoice(launch: dev.minios.ocremote.ui.screens.server.VoiceSessionLaunch? = null) {
        val active = voiceCallRuntime?.state?.value?.takeIf { voiceCallRuntime.isCurrent(it.id) }
        val idle = voiceOwners?.idlePresentation?.value?.takeIf { voiceOwners.isCurrent(it) }
        navController.navigate(voiceRouteForRequest(active, launch, idle)) { launchSingleTop = true }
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
    val pendingShareUris = shares.delivery?.uris.orEmpty()
    val pendingShareSessionId = shares.delivery?.sessionId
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

    fun chatTabKey(entry: androidx.navigation.NavBackStackEntry?): String? {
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

    // Listen for shared attachments
    LaunchedEffect(sharedAttachmentsFlow) {
        sharedAttachmentsFlow.collect { event ->
            sharedAttachmentsFlow.resetReplayCache()
            if (shares.delivery?.id == event.deliveryId) {
                onExternalIntentHandled(event.deliveryId)
                return@collect
            }
            shares.receive(event.uris, event.deliveryId)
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
                    exactNavigationServer(sharePickerServers, currentServerId) != null) {
                    shares.select(currentServerId, currentSessionId)
                    return@collect
                }
            }

            // Otherwise, show the session picker. Its server/session data stays reactive.
            showSharePicker = true
        }
    }

    // Keep a shared attachment pending while the user connects a server from Home.
    LaunchedEffect(
        reopenSharePickerAfterConnect,
        showSharePicker,
        pendingShareUris,
        pendingShareSessionId,
        connectedServerIds,
    ) {
        if (shouldReopenSharePicker(
                waitingForConnection = reopenSharePickerAfterConnect,
                pickerVisible = showSharePicker,
                hasPendingAttachments = pendingShareUris.isNotEmpty(),
                targetSessionId = pendingShareSessionId,
                hasConnectedServers = connectedServerIds.isNotEmpty(),
            )
        ) {
            reopenSharePickerAfterConnect = false
            showSharePicker = true
        }
    }

    // Share Target Picker Dialog
    if (showSharePicker && pendingShareUris.isNotEmpty()) {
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
            attachmentCount = pendingShareUris.size,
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
                val route = Screen.SessionList.createRoute(server.id)
                Log.i(TAG, "Share → navigating to session list on ${server.displayName}")
                navController.navigate(route) { launchSingleTop = true }
                navController.currentBackStackEntry?.let { shares.select(server.id, creationEntryId = it.id) }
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
            }
        )
    }

    val shareCreationEntry = shares.delivery?.creationEntryId
    LaunchedEffect(shareCreationEntry, currentEntry?.id) {
        val current = navController.currentBackStackEntry ?: return@LaunchedEffect
        if (shareCreationEntry != null && current.id != shareCreationEntry) {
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
    ) { target, requiresExplicitLocalConnect ->
        // Notification taps always open native chat. The web preference belongs to the chat menu.
        // Avoid an offline SSE retry loop hiding the explicit managed-runtime Connect action.
        if (!requiresExplicitLocalConnect) connectionCommands.connect(target.serverId)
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

    LaunchedEffect(voiceCallFlow) {
        voiceCallFlow?.collect { id ->
            voiceCallFlow.resetReplayCache()
            val active = voiceCallRuntime?.state?.value?.takeIf {
                it.id == id && voiceCallRuntime.isCurrent(id)
            }
            // A valid application/server call has no original session. A stale ID has no snapshot.
            val route = if (active != null) Screen.Voice.createRoute(active.launch)
                else if (voiceCallRuntime == null) resolveVoiceCall(id)?.let(Screen.Voice::createRoute)
                else null
            route?.let { navController.navigate(it) { launchSingleTop = true } }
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
            onOpen = { call -> openVoice(call.launch) },
            onOpenIdle = { idle -> openVoice(idle.launch) },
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
                NavHost(
                    modifier = hostModifier,
                    navController = navController,
                    startDestination = Screen.Home.route,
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
                            onNavigateBack = { navController.popBackStack() },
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
 * Dialog shown when attachments are shared into the app via ACTION_SEND.
 * Lists recent sessions from servers that have SSE data loaded,
 * grouped by server. User taps a session to open it with the shared attachment(s).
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
) {
    val dateFormat = remember { SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()) }
    val isAmoled = isAmoledTheme()
    var query by rememberSaveable { mutableStateOf("") }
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
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 24.dp, end = 12.dp, top = 20.dp, bottom = 14.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.share_send_attachments_to),
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = if (attachmentCount == 1)
                                stringResource(R.string.attachment_count_single)
                            else
                                stringResource(R.string.attachment_count_multiple, attachmentCount),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Lucide.X, contentDescription = stringResource(R.string.close))
                    }
                }

                when {
                    activeServers.isEmpty() -> {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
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
                            Text(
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
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp).height(48.dp),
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
                                    onValueChange = { query = it },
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
                                if (query.isNotEmpty()) IconButton(onClick = { query = "" }) {
                                    Icon(Lucide.X, stringResource(R.string.cancel), Modifier.size(18.dp))
                                }
                            }
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))

                        if (items.isEmpty()) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 24.dp, vertical = 28.dp),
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
                                    text = stringResource(if (query.isBlank()) R.string.share_no_sessions else R.string.sessions_no_search_results),
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                if (query.isBlank()) Text(
                                    text = stringResource(R.string.share_create_session_body),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                )
                            }
                        } else {
                            LazyColumn(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .weight(1f, fill = false)
                                    .heightIn(max = 440.dp),
                                contentPadding = PaddingValues(12.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                items(items, key = { "${it.server.id}/${it.session.id}" }) { item ->
                                    val projectName = item.session.directory
                                        .trimEnd('/')
                                        .substringAfterLast('/')
                                        .ifEmpty { null }
                                    val subtitle = buildString {
                                        if (projectName != null) append(projectName)
                                        if (activeServers.size > 1) {
                                            if (isNotEmpty()) append(" · ")
                                            append(item.server.displayName)
                                        }
                                    }

                                    Surface(
                                        onClick = { onSelectSession(item.server, item.session) },
                                        modifier = Modifier
                                            .fillMaxWidth(),
                                        shape = RoundedCornerShape(16.dp),
                                        color = if (isAmoled) Color.Black else Color.Transparent,
                                        border = BorderStroke(
                                            1.dp,
                                            MaterialTheme.colorScheme.outlineVariant.copy(
                                                alpha = if (isAmoled) 1f else 0.55f,
                                            ),
                                        ),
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
                                                    BorderStroke(
                                                        1.dp,
                                                        MaterialTheme.colorScheme.primary.copy(alpha = 0.72f),
                                                    )
                                                } else null,
                                            ) {
                                                Box(contentAlignment = Alignment.Center) {
                                                    Icon(
                                                        Lucide.MessageCircle,
                                                        contentDescription = null,
                                                        modifier = Modifier.size(20.dp).mirrorForRtl(),
                                                        tint = if (isAmoled) {
                                                            MaterialTheme.colorScheme.primary
                                                        } else {
                                                            MaterialTheme.colorScheme.onPrimaryContainer
                                                        },
                                                    )
                                                }
                                            }
                                            Column(modifier = Modifier.weight(1f)) {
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
                                                        text = item.session.title
                                                            ?: stringResource(R.string.session_untitled),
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
                            }
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
                        Column(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            for (server in activeServers) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(14.dp))
                                        .clickable { onNewSession(server) }
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    Icon(
                                        Lucide.Plus,
                                        contentDescription = null,
                                        modifier = Modifier.size(20.dp),
                                        tint = MaterialTheme.colorScheme.primary,
                                    )
                                    Text(
                                        text = if (activeServers.size > 1)
                                            stringResource(R.string.sessions_new_on_server, server.displayName)
                                        else
                                            stringResource(R.string.sessions_new_short),
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Medium,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
