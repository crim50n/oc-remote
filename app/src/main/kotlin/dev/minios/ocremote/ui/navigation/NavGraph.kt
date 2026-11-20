package dev.minios.ocremote.ui.navigation

import com.composables.icons.lucide.*
import dev.minios.ocremote.ui.components.mirrorForRtl

import android.net.Uri
import android.content.Intent
import dev.minios.ocremote.logging.AppLogger as Log
import dev.minios.ocremote.BuildConfig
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
import androidx.compose.ui.input.key.*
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
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.compose.currentBackStackEntryAsState
import dev.minios.ocremote.data.repository.SessionWorkspaceRepository
import dev.minios.ocremote.data.repository.SessionTab
import dev.minios.ocremote.data.repository.WorkspaceTab
import dev.minios.ocremote.data.repository.PageTab
import androidx.navigation.navArgument
import dev.minios.ocremote.SessionDeepLink
import dev.minios.ocremote.data.repository.ServerEventStore
import dev.minios.ocremote.data.repository.ServerRepository
import dev.minios.ocremote.data.repository.normalizeServerUrl
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.SessionCategory
import dev.minios.ocremote.ui.screens.chat.ChatScreen
import dev.minios.ocremote.ui.screens.files.WorkspaceFilesScreen
import dev.minios.ocremote.ui.screens.home.HomeScreen
import dev.minios.ocremote.ui.screens.about.AboutScreen
import dev.minios.ocremote.ui.screens.sessions.SessionListScreen
import dev.minios.ocremote.ui.screens.sessions.CrossServerSessionsScreen
import dev.minios.ocremote.ui.screens.settings.SettingsScreen
import dev.minios.ocremote.ui.components.isAmoledTheme
import dev.minios.ocremote.ui.components.AppPrimaryButton
import dev.minios.ocremote.ui.components.AppPickerItemShape
import dev.minios.ocremote.ui.components.sessionCategoryColor
import dev.minios.ocremote.ui.components.sessionCategoryIcon
import dev.minios.ocremote.ui.screens.settings.DiagnosticsScreen
import dev.minios.ocremote.ui.screens.server.ServerModelFilterScreen
import dev.minios.ocremote.ui.screens.server.ServerMcpScreen
import dev.minios.ocremote.ui.screens.server.ServerProvidersScreen
import dev.minios.ocremote.ui.screens.server.ServerSettingsScreen
import dev.minios.ocremote.ui.screens.webview.WebViewScreen
import dev.minios.ocremote.service.OpenCodeConnectionService
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import java.text.SimpleDateFormat
import java.util.*

private const val TAG = "NavGraph"

private data class NotificationWebNavigation(
    val link: SessionWebLink,
    val username: String,
    val password: String,
)

/** The desktop Servers menu and fixed Home button share the same single-instance action. */
internal fun androidx.navigation.NavHostController.openServersHome() {
    navigate(Screen.Home.route) { popUpTo(Screen.Home.route); launchSingleTop = true }
}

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
fun NavGraph(
    deepLinkFlow: MutableSharedFlow<SessionDeepLink>,
    syncSettingsFlow: MutableSharedFlow<Unit>,
    sharedAttachmentsFlow: SharedFlow<List<Uri>>,
    settingsRepository: SettingsRepository,
    serverRepository: ServerRepository,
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
) {
    val navController = rememberNavController()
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
    fun connectServer(serverId: String, serverName: String, serverUrl: String, username: String, password: String) {
        val intent = Intent(context, OpenCodeConnectionService::class.java).apply {
            putExtra("server_id", serverId)
            putExtra("server_name", serverName)
            putExtra("server_url", serverUrl)
            putExtra("server_username", username)
            putExtra("server_password", password)
        }
        ContextCompat.startForegroundService(context, intent)
    }
    
    // Use native UI by default (WebView is legacy)
    val useNativeUi = true
    
    // Flow to tell the *existing* WebView to navigate to a new URL
    // (used when deep-link arrives while WebView is already on screen)
    val webViewNavigateFlow = remember { MutableSharedFlow<NotificationWebNavigation>(extraBufferCapacity = 1) }

    // ============ Share Target Picker state ============
    var showSharePicker by remember { mutableStateOf(false) }
    var pendingShareUris by remember { mutableStateOf<List<Uri>>(emptyList()) }
    // Target session that should receive the shared attachments (null = not yet chosen)
    var pendingShareSessionId by remember { mutableStateOf<String?>(null) }
    var pendingShareServerId by remember { mutableStateOf<String?>(null) }
    var reopenSharePickerAfterConnect by remember { mutableStateOf(false) }
    var addServerRequest by remember { mutableIntStateOf(0) }
    val sharePickerServers by serverRepository.servers.collectAsState(initial = emptyList())
    val sharePickerSessions by eventReducer.sessions.collectAsState()
    // Navigation changes the viewed session but must never mutate the current coding target or
    // recreate the admitted foreground voice call. Do not include connection secrets in this view.
    val voicePage = when (currentEntry?.destination?.route) {
        Screen.Home.route -> dev.minios.ocremote.data.voice.VoiceAppPage.HOME
        Screen.Voice.routePattern -> dev.minios.ocremote.data.voice.VoiceAppPage.VOICE
        Screen.Chat.routePattern -> dev.minios.ocremote.data.voice.VoiceAppPage.CHAT
        else -> dev.minios.ocremote.data.voice.VoiceAppPage.OTHER
    }
    val activeServerId = currentEntry?.arguments?.getString("serverId").orEmpty()
    val activeSessionId = currentEntry?.arguments?.getString("sessionId").orEmpty()
    val observedSession = if (voicePage == dev.minios.ocremote.data.voice.VoiceAppPage.CHAT)
        sharePickerSessions.firstOrNull { it.id == activeSessionId &&
            (it.serverId == null || it.serverId == activeServerId) } else null
    val viewed = if (voicePage == dev.minios.ocremote.data.voice.VoiceAppPage.CHAT &&
        activeServerId.isNotBlank() && activeSessionId.isNotBlank())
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

    val currentPage = pageTabForEntry(currentEntry, sharePickerServers, context)

    fun chatTabKey(entry: androidx.navigation.NavBackStackEntry?): String? {
        if (entry?.destination?.route?.startsWith("chat?") != true) return null
        val args = entry.arguments ?: return null
        return args.getString("ownerTabKey")?.takeIf { it.isNotBlank() }
            ?: "${args.getString("serverId")}:${args.getString("sessionId")}"
    }

    fun currentChildEntry(): androidx.navigation.NavBackStackEntry? = try {
        navController.getBackStackEntry(Screen.Chat.routePattern)
            .takeIf { !it.arguments?.getString("ownerTabKey").isNullOrBlank() }
    } catch (_: IllegalArgumentException) {
        null // No chat destination on the stack.
    }

    fun leaveChildSessions() {
        // A file/settings page can cover a child chat. Browser-level switching discards
        // that excursion too, while ordinary Back still walks the actual origin chain.
        val child = currentChildEntry()
        while (child != null && navController.currentBackStackEntry?.id != child.id) {
            if (!navController.popBackStack()) break
        }
        while (!navController.currentBackStackEntry?.arguments?.getString("ownerTabKey").isNullOrBlank()) {
            if (!navController.popBackStack()) break
        }
    }

    fun activateTab(tab: WorkspaceTab) {
        leaveChildSessions()
        if (tab is PageTab) {
            val route = workspacePageRoute(tab, sharePickerServers) ?: return
            val server = sharePickerServers.firstOrNull { it.id == tab.serverId }
            if (server != null && server.id !in connectedServerIds && server.id !in connectingServerIds) {
                connectServer(server.id, server.displayName, server.url, server.username, server.password.orEmpty())
            }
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
        val server = sharePickerServers.firstOrNull { it.id == tab.serverId } ?: return
        if (server.id !in connectedServerIds && server.id !in connectingServerIds) {
            connectServer(server.id, server.displayName, server.url, server.username, server.password.orEmpty())
        }
        val route = Screen.Chat.createRoute(server.url, server.username, server.password.orEmpty(),
            server.displayName, server.id, tab.sessionId)
        val entry = navController.currentBackStackEntry
        if (entry?.destination?.route?.startsWith("chat?") == true) {
            if (entry.arguments?.getString("serverId") == tab.serverId &&
                entry.arguments?.getString("sessionId") == tab.sessionId) {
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
        val ownerClosed = currentChildEntry()?.arguments?.getString("ownerTabKey") in keys
        if (ownerClosed) leaveChildSessions()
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
                    entry?.destination?.route?.startsWith("chat?") == true) {
                    displayedSessionMenuKey(tab.key, entry.arguments?.getString("serverId"),
                        entry.arguments?.getString("sessionId"), entry.arguments?.getString("ownerTabKey"))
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

    LaunchedEffect(currentEntry, sessionFeatures.tabs) {
        if (currentEntry?.destination?.route?.startsWith("chat?") != true) terminalModeActive = false
        if (!sessionFeatures.tabs) {
            showTabs = false
            return@LaunchedEffect
        }
        val entry = currentEntry ?: return@LaunchedEffect
        if (!entry.arguments?.getString("ownerTabKey").isNullOrBlank()) return@LaunchedEffect
        if (entry.destination.route?.startsWith("chat?") == true) {
            val serverId = entry.arguments?.getString("serverId").orEmpty()
            val sessionId = entry.arguments?.getString("sessionId").orEmpty()
            if (serverId.isNotBlank() && sessionId.isNotBlank()) {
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

    @Composable
    fun TabsOverlay() {
    androidx.compose.animation.AnimatedVisibility(
        visibleState = tabsVisibility,
        modifier = Modifier.fillMaxSize(),
        enter = androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(220)) +
            androidx.compose.animation.scaleIn(androidx.compose.animation.core.tween(220), initialScale = 0.97f),
        exit = androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(180)) +
            androidx.compose.animation.scaleOut(androidx.compose.animation.core.tween(180), targetScale = 0.98f),
    ) {
        SessionTabsSheet(
            tabs = openTabs.filterIsInstance<SessionTab>(),
            servers = sharePickerServers,
            sessions = sharePickerSessions,
            statuses = sessionStatuses,
            attentionSessionIds = attentionSessionKeys,
            connectedServerIds = connectedServerIds,
            activeKey = currentPage?.key ?: chatTabKey(currentEntry),
            canUndo = workspace.closed.any { it.tab is SessionTab },
            onSelect = { tab ->
                insertionAnchor?.let { sessionWorkspace.openAfter(tab, it) }
                insertionAnchor = null
                activateTab(tab)
            },
            onClose = { tab -> closeTabs(setOf(tab.key), keepSwitcher = true, notify = false) },
            onUndo = { restoreClosedTab(sessionsOnly = true) },
            onMove = { tab, delta -> sessionWorkspace.moveSession(tab.key, delta) },
            onAdd = {
                showTabs = false
                navController.navigate(Screen.Home.route) { popUpTo(Screen.Home.route); launchSingleTop = true }
            },
            onDismiss = { showTabs = false; insertionAnchor = null },
            onOrder = sessionWorkspace::reorderSessions,
            serverSessions = sharePickerServerSessions,
            openSessionPicker = openSessionPicker,
            onSessionPickerOpened = { openSessionPicker = false },
            onPickerDismissed = { insertionAnchor = null },
            onTabAction = ::tabAction,
            onHistory = { showClosedTabs = true },
        )
    }
    }

    // Listen for shared attachments
    LaunchedEffect(Unit) {
        sharedAttachmentsFlow.collect { uris ->
            if (uris.isEmpty()) return@collect
            Log.i(TAG, "Shared attachments received: ${uris.size} URIs")

            // Store pending URIs (will be consumed by the target ChatScreen)
            pendingShareUris = uris
            pendingShareSessionId = null
            pendingShareServerId = null
            reopenSharePickerAfterConnect = false

            // If we're already in a ChatScreen, target the current session directly
            val currentRoute = navController.currentDestination?.route
            if (currentRoute?.startsWith("chat") == true) {
                val currentSessionId = navController.currentBackStackEntry
                    ?.arguments?.getString("sessionId")
                val currentServerId = navController.currentBackStackEntry
                    ?.arguments?.getString("serverId")
                if (currentSessionId != null && currentServerId in currentConnectedServerIds) {
                    Log.i(TAG, "Already in ChatScreen for session $currentSessionId, targeting it directly")
                    pendingShareSessionId = currentSessionId
                    pendingShareServerId = currentServerId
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
                pendingShareSessionId = session.id
                pendingShareServerId = server.id
                val route = Screen.Chat.createRoute(
                    serverUrl = server.url,
                    username = server.username,
                    password = server.password ?: "",
                    serverName = server.displayName,
                    serverId = server.id,
                    sessionId = session.id
                )
                Log.i(TAG, "Share → navigating to session ${session.id} on ${server.displayName}")
                leaveChildSessions()
                if (navController.currentDestination?.route?.startsWith("chat?") == true) navController.popBackStack()
                navController.navigate(route) { launchSingleTop = true }
            },
            onNewSession = { server ->
                showSharePicker = false
                reopenSharePickerAfterConnect = false
                // Navigate to session list — user can create a new session there.
                // Attachments remain pending and will be consumed when ChatScreen opens.
                val route = Screen.SessionList.createRoute(
                    serverUrl = server.url,
                    username = server.username,
                    password = server.password ?: "",
                    serverName = server.displayName,
                    serverId = server.id
                )
                Log.i(TAG, "Share → navigating to session list on ${server.displayName}")
                navController.navigate(route) { launchSingleTop = true }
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
                pendingShareUris = emptyList()
            }
        )
    }

    // Listen for deep-link events from notification taps
    LaunchedEffect(Unit) {
        deepLinkFlow.collect { deepLink ->
            // Consume the event so it's not replayed on recomposition
            deepLinkFlow.resetReplayCache()
            val currentRoute = navController.currentDestination?.route
            val conn = dev.minios.ocremote.data.api.ServerConnection.from(
                deepLink.serverUrl, deepLink.username, deepLink.password.ifEmpty { null })
            val destination = notificationSessionDestination(useNativeUi, deepLink.serverUrl,
                dev.minios.ocremote.data.api.ServerProtocolRegistry.knownProtocol(conn),
                deepLink.sessionId, deepLink.sessionPath) ?: return@collect
            // Notification taps keep their in-app destination, independent of the menu preference.
            if (destination is NotificationSessionDestination.Native) {
                // ---- Native UI path ----
                val sessionId = destination.sessionId

                leaveChildSessions()
                // Navigate directly into the chat for this session
                val route = Screen.Chat.createRoute(
                    serverUrl = deepLink.serverUrl,
                    username = deepLink.username,
                    password = deepLink.password,
                    serverName = deepLink.serverName,
                    serverId = deepLink.serverId,
                    sessionId = sessionId
                )
                val currentChatEntry = navController.currentBackStackEntry
                val currentSessionId = currentChatEntry?.arguments?.getString("sessionId")

                Log.i(
                    TAG,
                    "Deep-link → native Chat: targetSession=$sessionId currentSession=$currentSessionId"
                )

                if (currentChatEntry?.destination?.route?.startsWith("chat") == true && (currentSessionId != sessionId ||
                        currentChatEntry.arguments?.getString("serverId") != deepLink.serverId ||
                        currentChatEntry.arguments?.getString("serverUrl") != deepLink.serverUrl ||
                        currentChatEntry.arguments?.getString("username") != deepLink.username ||
                        currentChatEntry.arguments?.getString("password") != deepLink.password)) {
                    // Replace current chat screen when switching sessions from notification.
                    // launchSingleTop alone can keep the same top chat destination and skip
                    // visible transition to a different session.
                    navController.popBackStack()
                    navController.navigate(route)
                } else {
                    navController.navigate(route) { launchSingleTop = true }
                }
            } else {
                // ---- In-app WebView path ----
                val webLink = (destination as NotificationSessionDestination.Web).link
                val baseUrl = webLink.baseUrl
                val initialPath = webLink.path
                val isWebViewOnScreen = currentRoute?.startsWith("webview") == true
                val currentArguments = navController.currentBackStackEntry?.arguments
                if (isWebViewOnScreen && initialPath.isNotBlank() && notificationCanReuseWebView(
                        currentArguments?.getString("serverUrl").orEmpty(),
                        currentArguments?.getString("username").orEmpty(),
                        currentArguments?.getString("password").orEmpty(),
                        baseUrl, deepLink.username, deepLink.password)) {
                    webViewNavigateFlow.tryEmit(NotificationWebNavigation(webLink, deepLink.username, deepLink.password))
                } else {
                    val route = Screen.WebView.createRoute(
                        serverUrl = baseUrl,
                        username = deepLink.username,
                        password = deepLink.password,
                        serverName = deepLink.serverName,
                        initialPath = initialPath
                    )
                    // A different connection needs a fresh WebView/auth context, not top-entry reuse.
                    navController.navigate(route)
                }
            }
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
                val server = serverRepository.servers.first().singleOrNull { it.id == command.serverId }
                val session = eventReducer.sessions.value.singleOrNull {
                    it.serverId == command.serverId && it.id == command.sessionId &&
                        !it.isArchived && !it.isVoiceReasoning && it.parentId == null
                }
                if (server != null && (session != null || command.verifiedRemoteRoot) &&
                    voiceAppNavigation.isPending(command.id)) {
                    val route = Screen.Chat.createRoute(server.url, server.username,
                        server.password.orEmpty(), server.displayName, server.id, command.sessionId)
                    leaveChildSessions()
                    navController.navigate(route)
                    val destination = navController.currentBackStackEntry
                    opened = destination?.destination?.route == Screen.Chat.routePattern &&
                        destination.arguments?.getString("serverId") == server.id &&
                        destination.arguments?.getString("sessionId") == command.sessionId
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
    
    BoxWithConstraints(Modifier.fillMaxSize()) {
    // Keep the desktop strip stable when the search field opens the soft keyboard.
    val desktopTabs = maxWidth >= 840.dp
    LaunchedEffect(currentPage, desktopTabs, sessionFeatures.tabs) {
        if (desktopTabs && sessionFeatures.tabs && currentPage != null) sessionWorkspace.openPage(currentPage)
    }
    val sessionActive = currentEntry?.destination?.route?.startsWith("chat?") == true
    val activeTabKey = currentPage?.key ?: chatTabKey(currentEntry)
    Row(Modifier.fillMaxSize().onPreviewKeyEvent { event ->
        if (!desktopTabs || !sessionFeatures.tabs || terminalModeActive || !event.isCtrlPressed || event.type != KeyEventType.KeyDown) false
        else when (event.key) {
            Key.Tab -> {
                val available = openTabs.filter { workspaceTabAvailable(it, sharePickerServers) }
                adjacentSessionTab(available, activeTabKey, event.isShiftPressed)?.let(::activateTab)
                true
            }
            Key.W -> {
                if (event.nativeKeyEvent.repeatCount == 0) openTabs.firstOrNull { it.key == activeTabKey }?.let { closeTabs(setOf(it.key)) }
                true
            }
            Key.T -> if (event.isShiftPressed) { restoreClosedTab(); true } else false
            else -> false
        }
    }) {
    Column(Modifier.weight(1f).fillMaxHeight().then(if (desktopTabs) Modifier.statusBarsPadding() else Modifier)) {
    if (desktopTabs) DesktopSessionTabs(
        tabs = if (sessionFeatures.tabs) openTabs else emptyList(), servers = sharePickerServers, statuses = sessionStatuses,
        attention = attentionSessionKeys, connected = connectedServerIds,
        activeKey = activeTabKey, onSelect = ::activateTab, onClose = { closeTabs(setOf(it.key)) },
        onOrder = sessionWorkspace::reorder,
        onAdd = { insertionAnchor = null; openSessionPicker = true; showTabs = true },
        onHistory = { showClosedTabs = true },
        onMenu = { openTabs.firstOrNull { it.key == activeTabKey }?.let { tabAction(it, SessionTabAction.OPEN_MENU) } },
        onTabAction = ::tabAction, canRestore = workspace.closed.isNotEmpty(), sessions = sharePickerSessions,
        tabsEnabled = sessionFeatures.tabs, sessionActive = sessionActive,
        homeActive = currentEntry?.destination?.route == Screen.Home.route,
        onSettings = { navController.navigate(Screen.Settings.route) { launchSingleTop = true } },
        onAbout = { navController.navigate(Screen.About.route) { launchSingleTop = true } },
        onServers = { navController.openServersHome() },
        onAddServer = {
            addServerRequest++
            navController.openServersHome()
        },
    )
    NavHost(
        modifier = Modifier.weight(1f).fillMaxWidth(),
        navController = navController,
        startDestination = Screen.Home.route
    ) {
        // ============ Home Screen ============
        composable(Screen.UpdateDetails.route) {
            dev.minios.ocremote.ui.screens.update.UpdateDetailsScreen(onNavigateBack = { navController.popBackStack() },
                showTopBar = !desktopTabs || !sessionFeatures.tabs)
        }
        composable(Screen.Home.route) {
            HomeScreen(
                desktopMode = desktopTabs,
                onOpenUpdateDetails = { navController.navigate(Screen.UpdateDetails.route) { launchSingleTop = true } },
                openTabCount = openTabs.count { it is SessionTab },
                onOpenTabs = { openSessionPicker = false; showTabs = true },
                addServerRequest = addServerRequest,
                onAddServerRequestHandled = { addServerRequest = 0 },
                onNavigateToSessions = { serverUrl, username, password, serverName, serverId ->
                    navController.navigate(
                        Screen.SessionList.createRoute(serverUrl, username, password, serverName, serverId)
                    )
                },
                onNavigateToCrossServerSessions = {
                    navController.navigate(Screen.CrossServerSessions.route)
                },
                onNavigateToServerSettings = { serverUrl, username, password, serverName, serverId ->
                    navController.navigate(
                        Screen.ServerSettings.createRoute(serverUrl, username, password, serverName, serverId)
                    )
                },
                onNavigateToSettings = {
                    navController.navigate(Screen.Settings.route)
                },
                onNavigateToAbout = {
                    navController.navigate(Screen.About.route)
                }
            )
        }

        composable(Screen.CrossServerSessions.route) {
            CrossServerSessionsScreen(
                onNavigateBack = { navController.popBackStack() },
                onOpenSession = { item ->
                    navController.navigate(
                        Screen.Chat.createRoute(
                            serverUrl = item.server.url,
                            username = item.server.username,
                            password = item.server.password.orEmpty(),
                            serverName = item.server.displayName,
                            serverId = item.server.id,
                            sessionId = item.session.id,
                        ),
                    )
                },
                onConnectServer = { server ->
                    val intent = Intent(context, OpenCodeConnectionService::class.java).apply {
                        putExtra("server_id", server.id)
                        putExtra("server_name", server.name)
                        putExtra("server_url", server.url)
                        putExtra("server_username", server.username)
                        putExtra("server_password", server.password)
                    }
                    ContextCompat.startForegroundService(context, intent)
                },
            )
        }
        
        // ============ Settings Screen ============
        composable(Screen.Settings.route) {
            SettingsScreen(
                showTopBar = !desktopTabs || !sessionFeatures.tabs,
                onNavigateBack = {
                    navController.popBackStack()
                },
                onNavigateToDiagnostics = { navController.navigate(Screen.Diagnostics.route) },
                onNavigateToSync = { navController.navigate(Screen.SyncSettings.route) },
                onNavigateToVoice = { navController.navigate(Screen.Voice.createRoute()) },
            )
        }

        composable(Screen.SyncSettings.route) {
            dev.minios.ocremote.ui.screens.settings.SyncSettingsScreen(
                showTopBar = !desktopTabs || !sessionFeatures.tabs,
                onNavigateBack = { navController.popBackStack() },
            )
        }

        composable(Screen.Diagnostics.route) {
            DiagnosticsScreen(onNavigateBack = { navController.popBackStack() })
        }

        composable(
            Screen.Voice.routePattern,
            arguments = listOf(
                navArgument("serverId") { type = NavType.StringType; defaultValue = "" },
                navArgument("sessionId") { type = NavType.StringType; defaultValue = "" },
                navArgument("directory") { type = NavType.StringType; defaultValue = "" },
                navArgument("workspaceId") { type = NavType.StringType; defaultValue = "" },
                navArgument("configurationRevision") { type = NavType.LongType; defaultValue = -1L },
                navArgument("locationRevision") { type = NavType.LongType; defaultValue = -1L },
                navArgument("launchProcess") { type = NavType.StringType; defaultValue = "" },
                navArgument("sessionCreatedAt") { type = NavType.LongType; defaultValue = -1L },
                navArgument("sessionProjectId") { type = NavType.StringType; defaultValue = "" },
            ),
        ) {
            dev.minios.ocremote.ui.screens.server.VoiceScreen(
                onNavigateBack = { navController.popBackStack() },
                onOpenSession = { launch ->
                    val previous = navController.previousBackStackEntry
                    val matchingChat = previous?.destination?.route == Screen.Chat.routePattern &&
                        previous.arguments?.getString("serverId") == launch.serverId &&
                        previous.arguments?.getString("sessionId") == launch.sessionId
                    // VoiceScreen supplies only its retained guard's still-valid original launch.
                    when (val destination = voiceCodingNavigation(launch,
                        sharePickerServers.singleOrNull { it.id == launch.serverId },
                        eventReducer.forServer(launch.serverId).sessions.value.map { it.copy(serverId = launch.serverId) },
                        previousMatches = matchingChat, targetCurrent = true)) {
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

        composable(
            route = "server_settings?serverUrl={serverUrl}&username={username}&password={password}&serverName={serverName}&serverId={serverId}",
            arguments = listOf(
                navArgument("serverUrl") { type = NavType.StringType },
                navArgument("username") { type = NavType.StringType },
                navArgument("password") { type = NavType.StringType },
                navArgument("serverName") { type = NavType.StringType },
                navArgument("serverId") { type = NavType.StringType; defaultValue = "" },
            )
        ) {
            val serverUrl = it.arguments?.getString("serverUrl").orEmpty()
            val username = it.arguments?.getString("username").orEmpty()
            val password = it.arguments?.getString("password").orEmpty()
            val serverName = it.arguments?.getString("serverName").orEmpty()
            val serverId = it.arguments?.getString("serverId").orEmpty()
            ServerSettingsScreen(
                onOpenVoice = { navController.navigate(Screen.Voice.createRoute()) },
                isServerConnected = serverId in connectedServerIds,
                isServerConnecting = serverId in connectingServerIds,
                onConnectServer = {
                    connectServer(serverId, serverName, serverUrl, username, password)
                },
                onNavigateBack = { navController.popBackStack() },
                onOpenProviders = {
                    navController.navigate(
                        Screen.ServerProviders.createRoute(
                            serverUrl = serverUrl,
                            username = username,
                            password = password,
                            serverName = serverName,
                            serverId = serverId
                        )
                    )
                },
                onOpenModels = {
                    navController.navigate(
                        Screen.ServerModelFilter.createRoute(
                            serverUrl = serverUrl,
                            username = username,
                            password = password,
                            serverName = serverName,
                            serverId = serverId
                        )
                    )
                },
                onOpenMcp = {
                    navController.navigate(
                        Screen.ServerMcp.createRoute(
                            serverUrl = serverUrl,
                            username = username,
                            password = password,
                            serverName = serverName,
                            serverId = serverId,
                        )
                    )
                }
            )
        }

        composable(
            route = "server_providers?serverUrl={serverUrl}&username={username}&password={password}&serverName={serverName}&serverId={serverId}",
            arguments = listOf(
                navArgument("serverUrl") { type = NavType.StringType },
                navArgument("username") { type = NavType.StringType },
                navArgument("password") { type = NavType.StringType },
                navArgument("serverName") { type = NavType.StringType },
                navArgument("serverId") { type = NavType.StringType; defaultValue = "" },
            )
        ) { backStackEntry ->
            val serverUrl = backStackEntry.arguments?.getString("serverUrl").orEmpty()
            val username = backStackEntry.arguments?.getString("username").orEmpty()
            val password = backStackEntry.arguments?.getString("password").orEmpty()
            val serverName = backStackEntry.arguments?.getString("serverName").orEmpty()
            val serverId = backStackEntry.arguments?.getString("serverId").orEmpty()
            ServerProvidersScreen(
                isServerConnected = serverId in connectedServerIds,
                isServerConnecting = serverId in connectingServerIds,
                onConnectServer = {
                    connectServer(serverId, serverName, serverUrl, username, password)
                },
                onNavigateBack = { navController.popBackStack() }
            )
        }

        composable(
            route = "server_model_filter?serverUrl={serverUrl}&username={username}&password={password}&serverName={serverName}&serverId={serverId}",
            arguments = listOf(
                navArgument("serverUrl") { type = NavType.StringType },
                navArgument("username") { type = NavType.StringType },
                navArgument("password") { type = NavType.StringType },
                navArgument("serverName") { type = NavType.StringType },
                navArgument("serverId") { type = NavType.StringType },
            )
        ) { backStackEntry ->
            val serverUrl = backStackEntry.arguments?.getString("serverUrl").orEmpty()
            val username = backStackEntry.arguments?.getString("username").orEmpty()
            val password = backStackEntry.arguments?.getString("password").orEmpty()
            val serverName = backStackEntry.arguments?.getString("serverName").orEmpty()
            val serverId = backStackEntry.arguments?.getString("serverId").orEmpty()
            ServerModelFilterScreen(
                isServerConnected = serverId in connectedServerIds,
                isServerConnecting = serverId in connectingServerIds,
                onConnectServer = {
                    connectServer(serverId, serverName, serverUrl, username, password)
                },
                onNavigateBack = { navController.popBackStack() }
            )
        }

        composable(
            route = "server_mcp?serverUrl={serverUrl}&username={username}&password={password}&serverName={serverName}&serverId={serverId}",
            arguments = listOf(
                navArgument("serverUrl") { type = NavType.StringType },
                navArgument("username") { type = NavType.StringType },
                navArgument("password") { type = NavType.StringType },
                navArgument("serverName") { type = NavType.StringType },
                navArgument("serverId") { type = NavType.StringType },
            )
        ) { backStackEntry ->
            val serverUrl = backStackEntry.arguments?.getString("serverUrl").orEmpty()
            val username = backStackEntry.arguments?.getString("username").orEmpty()
            val password = backStackEntry.arguments?.getString("password").orEmpty()
            val serverName = backStackEntry.arguments?.getString("serverName").orEmpty()
            val serverId = backStackEntry.arguments?.getString("serverId").orEmpty()
            ServerMcpScreen(
                isServerConnected = serverId in connectedServerIds,
                isServerConnecting = serverId in connectingServerIds,
                onConnectServer = {
                    connectServer(serverId, serverName, serverUrl, username, password)
                },
                onNavigateBack = { navController.popBackStack() },
            )
        }

        // ============ About Screen ============
        composable(Screen.About.route) {
            AboutScreen(
                showTopBar = !desktopTabs || !sessionFeatures.tabs,
                onOpenUpdateDetails = { navController.navigate(Screen.UpdateDetails.route) { launchSingleTop = true } },
                onNavigateBack = {
                    navController.popBackStack()
                }
            )
        }
        
        // ============ WebView Screen (legacy) ============
        composable(
            route = "webview?serverUrl={serverUrl}&username={username}&password={password}&serverName={serverName}&initialPath={initialPath}",
            arguments = listOf(
                navArgument("serverUrl") { 
                    type = NavType.StringType
                    nullable = false
                },
                navArgument("username") { 
                    type = NavType.StringType
                    nullable = false
                },
                navArgument("password") { 
                    type = NavType.StringType
                    nullable = false
                },
                navArgument("serverName") { 
                    type = NavType.StringType
                    nullable = false
                },
                navArgument("initialPath") {
                    type = NavType.StringType
                    defaultValue = ""
                }
            )
        ) { backStackEntry ->
            val serverUrl = backStackEntry.arguments?.getString("serverUrl").orEmpty()
            val username = backStackEntry.arguments?.getString("username").orEmpty()
            val password = backStackEntry.arguments?.getString("password").orEmpty()
            val serverName = backStackEntry.arguments?.getString("serverName").orEmpty()
            val initialPath = backStackEntry.arguments?.getString("initialPath").orEmpty()
            val resolvedServer = sharePickerServers.firstOrNull {
                notificationCanReuseWebView(it.url, it.username, it.password.orEmpty(), serverUrl, username, password)
            }
            val effectiveServerId = resolvedServer?.id.orEmpty()
            // Covered/transitioning WebViews may still collect; each receives only its own context.
            val navigation = remember(serverUrl, username, password) {
                webViewNavigateFlow.filter {
                    notificationCanReuseWebView(serverUrl, username, password,
                        it.link.baseUrl, it.username, it.password)
                }.map { it.link.url }
            }
            
            WebViewScreen(
                serverUrl = serverUrl,
                username = username,
                password = password,
                serverName = serverName,
                isServerConnected = effectiveServerId in connectedServerIds,
                isServerConnecting = effectiveServerId in connectingServerIds,
                canConnectServer = resolvedServer?.id?.isNotBlank() == true,
                onConnectServer = {
                    resolvedServer?.takeIf { it.id.isNotBlank() }?.let { server ->
                        connectServer(server.id, server.displayName, server.url, server.username, server.password.orEmpty())
                    }
                },
                initialPath = initialPath,
                navigateUrlFlow = navigation,
                onNavigateBack = {
                    navController.popBackStack()
                }
            )
        }
        
        // ============ Session List Screen (native) ============
        composable(
            route = "sessions?serverUrl={serverUrl}&username={username}&password={password}&serverName={serverName}&serverId={serverId}",
            arguments = listOf(
                navArgument("serverUrl") { type = NavType.StringType },
                navArgument("username") { type = NavType.StringType },
                navArgument("password") { type = NavType.StringType },
                navArgument("serverName") { type = NavType.StringType },
                navArgument("serverId") { type = NavType.StringType }
            )
        ) { backStackEntry ->
            val serverUrl = backStackEntry.arguments?.getString("serverUrl").orEmpty()
            val username = backStackEntry.arguments?.getString("username").orEmpty()
            val password = backStackEntry.arguments?.getString("password").orEmpty()
            val serverName = backStackEntry.arguments?.getString("serverName").orEmpty()
            val serverId = backStackEntry.arguments?.getString("serverId").orEmpty()

            SessionListScreen(
                isServerConnected = serverId in connectedServerIds,
                isServerConnecting = serverId in connectingServerIds,
                onConnectServer = {
                    connectServer(serverId, serverName, serverUrl, username, password)
                },
                onNavigateToChat = { sessionId, openTerminal ->
                    navController.navigate(
                        Screen.Chat.createRoute(
                            serverUrl = serverUrl,
                            username = username,
                            password = password,
                            serverName = serverName,
                            serverId = serverId,
                            sessionId = sessionId,
                            openTerminal = openTerminal
                        )
                    )
                },
                onNavigateBack = {
                    navController.popBackStack()
                }
            )
        }
        
        // ============ Chat Screen (native) ============
        composable(
            route = Screen.Chat.routePattern,
            arguments = listOf(
                navArgument("serverUrl") { type = NavType.StringType },
                navArgument("username") { type = NavType.StringType },
                navArgument("password") { type = NavType.StringType },
                navArgument("serverName") { type = NavType.StringType },
                navArgument("serverId") { type = NavType.StringType },
                navArgument("sessionId") { type = NavType.StringType },
                navArgument("openTerminal") { type = NavType.BoolType; defaultValue = false },
                navArgument("ownerTabKey") { type = NavType.StringType; defaultValue = "" },
            )
        ) { backStackEntry ->
            val serverUrl = backStackEntry.arguments?.getString("serverUrl").orEmpty()
            val username = backStackEntry.arguments?.getString("username").orEmpty()
            val password = backStackEntry.arguments?.getString("password").orEmpty()
            val serverName = backStackEntry.arguments?.getString("serverName").orEmpty()
            val serverId = backStackEntry.arguments?.getString("serverId").orEmpty()
            val sessionId = backStackEntry.arguments?.getString("sessionId").orEmpty()
            val openTerminal = backStackEntry.arguments?.getBoolean("openTerminal") ?: false

            // Only pass shared attachments to the targeted session, then clear them
            val attachmentsForThisSession = if (pendingShareSessionId == sessionId && pendingShareServerId == serverId && pendingShareUris.isNotEmpty()) {
                pendingShareUris
            } else {
                emptyList()
            }
            
            val chatViewModel: dev.minios.ocremote.ui.screens.chat.ChatViewModel =
                androidx.hilt.navigation.compose.hiltViewModel(backStackEntry)
            val readUiState by chatViewModel.uiState.collectAsState()
            val readHistoryLoaded by chatViewModel.historyLoaded.collectAsState()
            val readSession = sharePickerSessions.singleOrNull {
                it.serverId == serverId && it.id == sessionId && it.parentId == null &&
                    !it.isArchived && !it.isVoiceReasoning
            }
            LaunchedEffect(navigationForeground, currentEntry?.id, readHistoryLoaded,
                readUiState.sessionLoaded, readUiState.isLoading, readUiState.error, readSession?.time,
                serverId in connectedServerIds) {
                if (navigationForeground && navController.currentBackStackEntry?.id == backStackEntry.id &&
                    serverId in connectedServerIds && readHistoryLoaded && readUiState.sessionLoaded &&
                    !readUiState.isLoading && readUiState.error == null && readSession != null) {
                    withFrameNanos { }
                    if (navigationForeground && navController.currentBackStackEntry?.id == backStackEntry.id)
                        settingsRepository.markSessionRead(serverId, sessionId,
                            readSession.time.created, readSession.time.updated)
                }
            }

            ChatScreen(
                viewModel = chatViewModel,
                requestedTabAction = pendingTabAction?.takeIf { it.first == "$serverId:$sessionId" }?.second,
                onTabActionHandled = { if (pendingTabAction?.first == "$serverId:$sessionId") pendingTabAction = null },
                onOpenAppSettings = { navController.navigate(Screen.Settings.route) { launchSingleTop = true } },
                onVoiceControl = { target ->
                    if (navController.currentBackStackEntry?.id == backStackEntry.id)
                        navController.navigate(Screen.Voice.createRoute(target))
                },
                onOpenServers = { navController.navigate(Screen.Home.route) { popUpTo(Screen.Home.route); launchSingleTop = true } },
                onOpenAbout = { navController.navigate(Screen.About.route) { launchSingleTop = true } },
                onAddServer = {
                    addServerRequest++
                    navController.navigate(Screen.Home.route) { popUpTo(Screen.Home.route); launchSingleTop = true }
                },
                desktopTabsVisible = desktopTabs,
                onTerminalFocusChange = {
                    if (navController.currentBackStackEntry?.id == backStackEntry.id) terminalModeActive = it
                },
                tabsOverlayVisible = tabsVisibility.currentState || tabsVisibility.targetState,
                openTabCount = openTabs.count { it is SessionTab },
                onOpenTabs = { openSessionPicker = false; showTabs = true },
                onNavigateBack = {
                    navController.popBackStack()
                },
                onNavigateToSession = { newSessionId ->
                    leaveChildSessions()
                    val route = Screen.Chat.createRoute(
                        serverUrl = serverUrl,
                        username = username,
                        password = password,
                        serverName = serverName,
                        serverId = serverId,
                        sessionId = newSessionId
                    )
                    navController.popBackStack()
                    navController.navigate(route)
                },
                onOpenFork = { newSessionId ->
                    navController.openForkSession(backStackEntry, newSessionId)
                },
                onNavigateToChildSession = { childSessionId ->
                    if (navController.currentBackStackEntry?.id != backStackEntry.id || childSessionId == sessionId) return@ChatScreen
                    navController.navigate(
                        Screen.Chat.createRoute(
                            serverUrl = serverUrl,
                            username = username,
                            password = password,
                            serverName = serverName,
                            serverId = serverId,
                            sessionId = childSessionId,
                            ownerTabKey = chatTabKey(backStackEntry),
                        ),
                    )
                },
                onOpenInWebView = { webBaseUrl, sessionPath ->
                    val route = Screen.WebView.createRoute(
                        serverUrl = webBaseUrl,
                        username = username,
                        password = password,
                        serverName = serverName,
                        initialPath = sessionPath
                    )
                    navController.navigate(route) { launchSingleTop = true }
                },
                onOpenWorkspace = { directory, workspaceId ->
                    navController.navigate(
                        Screen.WorkspaceFiles.createRoute(
                            serverUrl = serverUrl,
                            username = username,
                            password = password,
                            directory = directory,
                            serverId = serverId,
                            workspaceId = workspaceId,
                        ),
                    ) { launchSingleTop = true }
                },
                onOpenServerFile = { directory, href, workspaceId ->
                    navController.openWorkspaceLink(backStackEntry, directory, href, workspaceId)
                },
                onManageModels = {
                    navController.navigate(
                        Screen.ServerModelFilter.createRoute(
                            serverUrl = serverUrl,
                            username = username,
                            password = password,
                            serverName = serverName,
                            serverId = serverId,
                        ),
                    )
                },
                initialSharedAttachments = attachmentsForThisSession,
                onSharedAttachmentsConsumed = {
                    pendingShareUris = emptyList()
                    pendingShareSessionId = null
                    pendingShareServerId = null
                },
                startInTerminalMode = openTerminal,
                isServerConnected = serverId in connectedServerIds,
                isServerConnecting = serverId in connectingServerIds,
                onConnectServer = {
                    connectServer(serverId, serverName, serverUrl, username, password)
                },
            )
        }

        composable(
            route = Screen.WorkspaceFiles.routePattern,
            arguments = listOf(
                navArgument("serverUrl") { type = NavType.StringType },
                navArgument("username") { type = NavType.StringType },
                navArgument("password") { type = NavType.StringType },
                navArgument("directory") { type = NavType.StringType },
                navArgument("filePath") { type = NavType.StringType; defaultValue = "" },
                navArgument("serverId") { type = NavType.StringType; defaultValue = "" },
                navArgument("workspaceId") { type = NavType.StringType; defaultValue = "" },
            ),
        ) { backStackEntry ->
            val serverUrl = backStackEntry.arguments?.getString("serverUrl").orEmpty()
            val username = backStackEntry.arguments?.getString("username").orEmpty()
            val password = backStackEntry.arguments?.getString("password").orEmpty()
            val binding = dev.minios.ocremote.ui.screens.files.workspaceFileServerBinding(
                sharePickerServers,
                backStackEntry.arguments?.getString("serverId").orEmpty(),
                dev.minios.ocremote.data.api.ServerConnection.from(serverUrl, username.ifBlank { "opencode" }, password.ifEmpty { null }),
                connectedServerIds, connectingServerIds,
            )
            WorkspaceFilesScreen(
                isServerConnected = binding.connected,
                isServerConnecting = binding.connecting,
                onConnectServer = {
                    binding.server?.let { server ->
                        connectServer(server.id, server.displayName, server.url, server.username, server.password.orEmpty())
                    }
                },
                onNavigateBack = { navController.popBackStack() },
            )
        }
    }
    }
    }
    TabsOverlay()
    // A microphone-FGS-owned call remains visible while browsing chats, files and settings.
    val approval by voiceUserApproval?.pending?.collectAsState()
        ?: remember { mutableStateOf(null) }
    // This surface has no media or tool ownership: opening it reattaches the existing call.
    val ongoingCall = voiceCallRuntime?.state?.collectAsState()?.value
    if (voiceOwners != null && currentEntry?.destination?.route != Screen.Voice.routePattern) {
        val lastViewed = voiceAppLocation?.state?.collectAsState()?.value?.lastViewedSession
        val presented = viewed ?: lastViewed
        val currentTitle = presented?.title?.takeIf { it.isNotBlank() }
            ?: presented?.sessionId
        dev.minios.ocremote.ui.screens.server.VoiceInAppOverlay(
            snapshot = ongoingCall,
            owners = voiceOwners,
            onOpen = { call ->
                navController.navigate(Screen.Voice.createRoute(call.launch)) { launchSingleTop = true }
            },
            currentSessionTitle = currentTitle,
            confirmationPending = approval != null,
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
    if (showClosedTabs) ClosedTabsDialog(if (desktopTabs) workspace.closed else workspace.closed.filter { it.tab is SessionTab }, sharePickerServers,
        onRestore = { showClosedTabs = false; restoreClosedTab(it) }, onDismiss = { showClosedTabs = false })
    dev.minios.ocremote.ui.components.AppSnackbarHost(desktopSnackbar,
        Modifier.align(Alignment.BottomCenter).navigationBarsPadding().widthIn(max = 560.dp))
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
