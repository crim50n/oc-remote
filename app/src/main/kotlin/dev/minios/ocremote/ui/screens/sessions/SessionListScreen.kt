package dev.minios.ocremote.ui.screens.sessions
import dev.minios.ocremote.ui.components.readableContentWidth
import dev.minios.ocremote.ui.components.AppDropdownMenu as DropdownMenu
import dev.minios.ocremote.ui.components.AppDropdownMenuItem as DropdownMenuItem

import com.composables.icons.lucide.*
import dev.minios.ocremote.ui.components.backIcon
import dev.minios.ocremote.ui.components.forwardChevronIcon
import dev.minios.ocremote.ui.components.mirrorForRtl

import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.activity.compose.BackHandler
import dev.minios.ocremote.ui.navigation.serverViewModel
import dev.minios.ocremote.R
import dev.minios.ocremote.data.api.FileNode
import dev.minios.ocremote.domain.model.Project
import dev.minios.ocremote.domain.model.SessionStatus
import dev.minios.ocremote.domain.model.SessionCategory
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.*
import androidx.compose.animation.core.*
import androidx.compose.ui.graphics.graphicsLayer
import dev.minios.ocremote.ui.components.AppDialog
import dev.minios.ocremote.ui.components.AppPrimaryButton
import dev.minios.ocremote.ui.components.AppSecondaryButton
import dev.minios.ocremote.ui.components.AppDialogShape
import dev.minios.ocremote.ui.components.SessionCardContent
import dev.minios.ocremote.ui.components.AppCardShape
import dev.minios.ocremote.ui.components.appAmoledBorder
import dev.minios.ocremote.ui.components.appDialogContainerColor
import dev.minios.ocremote.ui.components.appDialogElevation
import dev.minios.ocremote.ui.components.appPopupBorder
import dev.minios.ocremote.ui.components.isAmoledTheme
import dev.minios.ocremote.ui.components.AppLoadingEdge
import dev.minios.ocremote.ui.components.LocalSettingsDesktopLayout
import dev.minios.ocremote.ui.components.ResizeFloatingDialogForIme
import dev.minios.ocremote.ui.components.ServerConnectionBanner
import dev.minios.ocremote.ui.components.SettingsModalClose
import dev.minios.ocremote.ui.components.sessionCategoryColor
import dev.minios.ocremote.ui.components.sessionCategoryIcon
import dev.minios.ocremote.ui.screens.server.ServerSettingSearch
import dev.minios.ocremote.ui.screens.settings.SessionCategoriesDialog
import com.google.accompanist.swiperefresh.SwipeRefresh
import com.google.accompanist.swiperefresh.SwipeRefreshState
import com.google.accompanist.swiperefresh.rememberSwipeRefreshState

internal fun shouldRevealPromotedSession(
    previousTopSessionId: String?,
    currentTopSessionId: String?,
    firstVisibleItemIndex: Int,
    searchActive: Boolean,
): Boolean = previousTopSessionId != null &&
    currentTopSessionId != null &&
    previousTopSessionId != currentTopSessionId &&
    firstVisibleItemIndex <= 2 &&
    !searchActive

internal fun canCreateSession(connected: Boolean, showingArchived: Boolean, selectionMode: Boolean): Boolean =
    connected && !showingArchived && !selectionMode

internal data class RecentSessionDirectory(
    val directory: String,
    val name: String,
    val count: Int,
    val lastUsed: Long,
)

internal fun recentSessionDirectories(
    sessions: List<SessionItem>,
    limit: Int = 20,
): List<RecentSessionDirectory> = sessions
    .groupBy { it.session.directory.trimEnd('/') }
    .map { (directory, items) ->
        RecentSessionDirectory(
            directory = items.first().session.directory,
            name = directory.substringAfterLast('/').ifEmpty { directory },
            count = items.size,
            lastUsed = items.maxOf { it.session.time.updated },
        )
    }
    .sortedByDescending(RecentSessionDirectory::lastUsed)
    .take(limit)

/** Pulsing dots loading indicator — 3 dots that scale up/down in sequence. */
@Composable
private fun PulsingDotsIndicator(
    modifier: Modifier = Modifier,
    dotSize: androidx.compose.ui.unit.Dp = 10.dp,
    dotSpacing: androidx.compose.ui.unit.Dp = 8.dp,
    color: Color = MaterialTheme.colorScheme.primary
) {
    Box(modifier.size(dotSize * 3 + dotSpacing * 2, dotSize * 2), contentAlignment = Alignment.Center) {
        dev.minios.ocremote.ui.components.LoadingIndicator(Modifier.size(dotSize * 2), color = color)
    }
}

@Composable
private fun ServerRefreshEdge(
    state: SwipeRefreshState,
    refreshTriggerDistance: androidx.compose.ui.unit.Dp,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val triggerPx = with(density) { refreshTriggerDistance.toPx() }.coerceAtLeast(1f)
    val progress = (state.indicatorOffset / triggerPx).coerceIn(0f, 1f)
    AppLoadingEdge(active = state.isRefreshing, progress = progress, modifier = modifier)
}

/**
 * Session List Screen - shows all sessions for a connected server,
 * grouped by project. Tapping a session navigates to the chat screen.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SessionListScreen(
    onNavigateToChat: (sessionId: String, openTerminal: Boolean) -> Unit,
    onNavigateBack: () -> Unit,
    onOpenServerSettings: () -> Unit,
    isServerConnected: Boolean = true,
    isServerConnecting: Boolean = false,
    onConnectServer: () -> Unit = {},
    viewModel: SessionListViewModel = serverViewModel(SessionListViewModel.Factory::create),
    onSessionCreated: (SessionCreationResult) -> Unit = { onNavigateToChat(it.sessionId, false) },
    active: Boolean = true,
    worktreePageOwnsPresentation: Boolean = false,
    isCurrentEntry: () -> Boolean = { true },
    creationRequest: () -> SessionCreationRequest? = { null },
) {
    val uiState by viewModel.uiState.collectAsState()
    val groupByProject by viewModel.groupSessionsByProject.collectAsState()
    val sort by viewModel.sessionSort.collectAsState()
    val unread = dev.minios.ocremote.ui.components.LocalUnreadSessions.current[viewModel.serverId].orEmpty()
    var filter by rememberSaveable(uiState.showingArchived) { mutableStateOf(SessionFilter.ALL) }
    val recentDirectoryCount by viewModel.recentDirectoryCount.collectAsState()
    val isAmoled = isAmoledTheme()
    val newSessionEnabled = canCreateSession(isServerConnected, uiState.showingArchived, uiState.isSelectionMode)
    if (active) {
        ObserveCreatedSession(viewModel) { result ->
            if (!isCurrentEntry()) false else {
                onSessionCreated(result)
                true
            }
        }
    }

    // Rename dialog state
    var renameCandidate by remember { mutableStateOf<dev.minios.ocremote.domain.model.Session?>(null) }
    var archiveCandidate by remember { mutableStateOf<dev.minios.ocremote.domain.model.Session?>(null) }
    val worktreeState by viewModel.worktrees.state.collectAsState()
    val importState by viewModel.sessionImport.state.collectAsState()
    val additionalApiFeatures by viewModel.additionalApiFeatures.collectAsState()
    val legacyWorkspaceState by viewModel.legacyWorkspaces.state.collectAsState()
    if (legacyWorkspaceState.visible) {
        LegacyWorkspaceDialog(legacyWorkspaceState, isServerConnected, viewModel.legacyWorkspaces) { workspace ->
            viewModel.createWorkspaceSession(workspace, creationRequest())
        }
    }
    if (importState.visible) SessionImportDialog(importState, isServerConnected, viewModel.sessionImport)
    var serverActions by remember { mutableStateOf(false) }
    fun changeArchive(session: dev.minios.ocremote.domain.model.Session) {
        if (!session.isArchived && !uiState.canRestoreArchived) archiveCandidate = session
        else viewModel.setArchived(session, !session.isArchived)
    }

    // Delete confirmation dialog state
    var showDeleteDialog by remember { mutableStateOf(false) }
    var deleteSessionId by remember { mutableStateOf("") }
    var deleteSessionTitle by remember { mutableStateOf("") }
    var showDeleteSelectedDialog by remember { mutableStateOf(false) }
    LaunchedEffect(uiState.isSelectionMode) {
        if (!uiState.isSelectionMode) showDeleteSelectedDialog = false
    }

    // Project picker dialog state
    var showOpenProject by remember { mutableStateOf(false) }
    var showQuickNewSession by remember { mutableStateOf(false) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var collapsedProjects by rememberSaveable { mutableStateOf(emptySet<String>()) }
    val filtering = searchQuery.isNotBlank() || filter != SessionFilter.ALL
    var collapsedResults by rememberSaveable(filter, searchQuery) { mutableStateOf(emptySet<String>()) }
    val sessionListState = rememberLazyListState()
    val visibleGroups = remember(uiState.sessionGroups, searchQuery, sort, filter, unread, groupByProject) {
        visibleSessionGroups(uiState.sessionGroups, searchQuery, sort, filter, unread, groupByProject)
    }
    LaunchedEffect(visibleGroups, uiState.isSelectionMode) {
        if (uiState.isSelectionMode && filtering) viewModel.retainSelection(visibleGroups)
    }
    val recentSessions = remember(visibleGroups, groupByProject, sort, unread) {
        if (groupByProject) emptyList() else visibleGroups
            .flatMap { group -> group.sessions.map { group to it } }
            .sortedWith(compareBy(sessionOrder(sort, unread)) { it.second })
    }
    val topSessionId = if (groupByProject) visibleGroups.firstOrNull()?.sessions?.firstOrNull()?.session?.id
        else recentSessions.firstOrNull()?.second?.session?.id
    var previousTopSessionId by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(topSessionId, searchQuery.isNotBlank()) {
        if (shouldRevealPromotedSession(
                previousTopSessionId = previousTopSessionId,
                currentTopSessionId = topSessionId,
                firstVisibleItemIndex = sessionListState.firstVisibleItemIndex,
                searchActive = searchQuery.isNotBlank(),
            )
        ) {
            sessionListState.animateScrollToItem(0)
        }
        previousTopSessionId = topSessionId
    }

    BackHandler(enabled = uiState.isSelectionMode) {
        viewModel.clearSelection()
    }

    val allSessions = remember(uiState.sessionGroups) { uiState.sessionGroups.flatMap { it.sessions } }
    val favoriteCount = remember(allSessions) { allSessions.count { it.isFavorite } }
    val refreshTriggerDistance = 80.dp
    val swipeRefreshState = rememberSwipeRefreshState(uiState.isLoading && allSessions.isNotEmpty())

    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            Box {
                if (uiState.isSelectionMode) {
                TopAppBar(
                    title = {
                        Text(
                            text = stringResource(R.string.sessions_selected_count, uiState.selectedIds.size),
                            style = MaterialTheme.typography.titleMedium
                        )
                    },
                    navigationIcon = {
                        IconButton(onClick = { viewModel.clearSelection() }) {
                            Icon(Lucide.X, contentDescription = stringResource(R.string.close))
                        }
                    },
                    actions = {
                        TextButton(onClick = { viewModel.selectAll(visibleGroups) }) {
                            Text(stringResource(R.string.sessions_select_all))
                        }
                        IconButton(
                            onClick = { showDeleteSelectedDialog = true },
                            enabled = isServerConnected,
                        ) {
                            Icon(
                                Lucide.Trash2,
                                contentDescription = stringResource(R.string.sessions_delete_selected),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surface
                    )
                )
                } else {
                TopAppBar(
                    title = {
                        Column {
                            Text(
                                text = dev.minios.ocremote.ui.navigation.LocalNavigationServer.current?.displayName
                                    ?: uiState.serverName.ifEmpty { stringResource(R.string.sessions_title) },
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (uiState.showingArchived) Text(stringResource(R.string.sessions_archive),
                                style = MaterialTheme.typography.bodySmall)
                        }
                    },
                    navigationIcon = {
                        IconButton(onClick = onNavigateBack) {
                            Icon(backIcon(), contentDescription = stringResource(R.string.back))
                        }
                    },
                    actions = {
                        IconButton(
                            onClick = { viewModel.worktrees.open() },
                            enabled = !worktreeState.working || worktreeState.movingSession == null,
                        ) {
                            Icon(Lucide.GitBranch, stringResource(R.string.worktrees_title))
                        }
                        IconButton(onClick = { viewModel.showArchived(!uiState.showingArchived) }) {
                            Icon(if (uiState.showingArchived) Lucide.List else Lucide.Archive,
                                stringResource(if (uiState.showingArchived) R.string.sessions_active else R.string.sessions_archive))
                        }
                         Box {
                             IconButton(onClick = { serverActions = true }) { Icon(Lucide.EllipsisVertical, stringResource(R.string.session_import_more)) }
                             DropdownMenu(serverActions, { serverActions = false }) {
                                 DropdownMenuItem(
                                     text = { Text(stringResource(R.string.server_settings_title)) },
                                     leadingIcon = { Icon(Lucide.Settings, null) },
                                     onClick = { serverActions = false; onOpenServerSettings() },
                                 )
                                 DropdownMenuItem(
                                     text = { Text(stringResource(if (groupByProject) R.string.sessions_view_single_list else R.string.sessions_view_projects)) },
                                     leadingIcon = { Icon(if (groupByProject) Lucide.List else Lucide.Folder, null) },
                                     onClick = { serverActions = false; viewModel.setGroupSessionsByProject(!groupByProject) })
                                 if (additionalApiFeatures && viewModel.supportsSessionImport) DropdownMenuItem(
                                     leadingIcon = { Icon(Lucide.FileInput, null) },
                                     text = { Text(stringResource(R.string.session_import_title)) }, enabled = isServerConnected,
                                     onClick = { serverActions = false; viewModel.sessionImport.open(uiState.projects.firstOrNull()?.worktree.orEmpty()) })
                                 if (viewModel.supportsLegacyWorkspaces) DropdownMenuItem(
                                     leadingIcon = { Icon(Lucide.Folders, null) },
                                     text = { Text(stringResource(R.string.legacy_workspaces_title)) }, enabled = isServerConnected,
                                     onClick = { serverActions = false; viewModel.legacyWorkspaces.open() })
                             }
                         }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surface
                    )
                    )
                }
                ServerRefreshEdge(
                    state = swipeRefreshState,
                    refreshTriggerDistance = refreshTriggerDistance,
                    modifier = Modifier.align(Alignment.BottomCenter),
                )
            }
        },
        floatingActionButton = {
            if (newSessionEnabled) {
                FloatingActionButton(
                    onClick = {
                        // If there are known projects, show the quick dialog first;
                        // otherwise go straight to the full directory browser.
                        if (uiState.sessionGroups.isNotEmpty()) {
                            showQuickNewSession = true
                        } else {
                            showOpenProject = true
                        }
                    },
                    containerColor = if (isAmoled) Color.Black else MaterialTheme.colorScheme.primaryContainer,
                    contentColor = if (isAmoled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onPrimaryContainer,
                    elevation = if (isAmoled) {
                        FloatingActionButtonDefaults.elevation(
                            defaultElevation = 0.dp,
                            pressedElevation = 0.dp,
                            focusedElevation = 0.dp,
                            hoveredElevation = 0.dp
                        )
                    } else {
                        FloatingActionButtonDefaults.elevation()
                    },
                    modifier = if (isAmoled) {
                        Modifier.border(
                            width = 1.dp,
                            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.7f),
                            shape = FloatingActionButtonDefaults.shape
                        )
                    } else {
                        Modifier
                    }
                ) {
                    Icon(Lucide.Plus, contentDescription = stringResource(R.string.sessions_new))
                }
            }
        }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding).readableContentWidth()) {
        if (uiState.showingArchived && !uiState.canRestoreArchived && !uiState.isLoading) {
            Text(stringResource(R.string.session_archive_v1_limit), Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (!isServerConnected) {
            ServerConnectionBanner(
                connecting = isServerConnecting,
                onConnect = onConnectServer,
            )
        }
        SwipeRefresh(
            state = swipeRefreshState,
            onRefresh = viewModel::loadSessions,
            swipeEnabled = isServerConnected && !uiState.isSelectionMode && !uiState.isLoading,
            refreshTriggerDistance = refreshTriggerDistance,
            modifier = Modifier.fillMaxWidth().weight(1f),
            indicator = { _, _ -> },
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.surface)
                    .graphicsLayer { translationY = swipeRefreshState.indicatorOffset * 0.45f },
            ) {
                when {
                uiState.isLoading && allSessions.isEmpty() -> {
                    PulsingDotsIndicator(
                        modifier = Modifier.align(Alignment.Center),
                        dotSize = 12.dp,
                        dotSpacing = 8.dp
                    )
                }
                uiState.error != null && allSessions.isEmpty() -> {
                    Column(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        Icon(
                            imageVector = Lucide.TriangleAlert,
                            contentDescription = null,
                            modifier = Modifier.size(48.dp),
                            tint = MaterialTheme.colorScheme.error
                        )
                        Text(
                            text = uiState.error ?: stringResource(R.string.session_unknown_error),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.error
                        )
                        AppPrimaryButton(
                            onClick = { viewModel.loadSessions() },
                            enabled = isServerConnected,
                        ) {
                            Text(stringResource(R.string.retry))
                        }
                    }
                }
                allSessions.isEmpty() -> {
                    Column(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        Icon(
                            imageVector = Lucide.MessageCircle,
                            contentDescription = null,
                            modifier = Modifier.size(64.dp).mirrorForRtl(),
                            tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)
                        )
                        Text(
                            text = stringResource(if (uiState.showingArchived) R.string.sessions_archive_empty else R.string.sessions_empty),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                        )
                        if (newSessionEnabled) {
                            Text(
                                text = stringResource(R.string.sessions_tap_plus),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f),
                            )
                        }
                    }
                }
                else -> {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        state = sessionListState,
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        item(key = "session-search") {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                ServerSettingSearch(
                                    query = searchQuery,
                                    onQueryChange = { searchQuery = it },
                                    label = stringResource(R.string.search_sessions),
                                    modifier = Modifier.weight(1f),
                                    enabled = !uiState.isSelectionMode,
                                )
                                if (!uiState.isSelectionMode) SessionOptions(
                                    sort, filter, allSessions.count { it.session.id in unread },
                                    onSort = { sessionListState.requestScrollToItem(0); viewModel.setSessionSort(it) },
                                    onFilter = { sessionListState.requestScrollToItem(0); filter = it },
                                )
                            }
                        }
                        if (filter != SessionFilter.ALL) item(key = "active-filter") {
                            InputChip(
                                selected = true, onClick = { filter = SessionFilter.ALL },
                                enabled = !uiState.isSelectionMode,
                                label = { Text(stringResource(filter.label)) },
                                trailingIcon = { Icon(Lucide.X, stringResource(R.string.close), Modifier.size(16.dp)) },
                            )
                        }
                        if (visibleGroups.isEmpty()) {
                            item(key = "no-search-results") {
                                Text(
                                    text = stringResource(when {
                                        searchQuery.isNotBlank() -> R.string.sessions_no_search_results
                                        filter == SessionFilter.UNREAD -> R.string.sessions_no_unread
                                        else -> R.string.sessions_none_running
                                    }),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 40.dp),
                                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        if (!groupByProject) {
                            items(recentSessions, key = { (_, item) -> item.session.id }) { (group, item) ->
                                val untitledLabel = stringResource(R.string.session_untitled)
                                SessionRow(
                                    item = item,
                                    unread = item.session.id in unread,
                                    projectName = group.sessionDirLabels[item.session.id] ?: group.directory,
                                    isSelectionMode = uiState.isSelectionMode,
                                    isSelected = item.session.id in uiState.selectedIds,
                                    favoriteCount = favoriteCount,
                                    categories = uiState.categories,
                                    onClick = {
                                        if (uiState.isSelectionMode) viewModel.toggleSelection(item.session.id)
                                        else onNavigateToChat(item.session.id, false)
                                    },
                                    onLongClick = { viewModel.toggleSelection(item.session.id) },
                                    onToggleFavorite = { viewModel.toggleFavorite(item.session.id) },
                                    onMoveFavorite = { offset -> viewModel.moveFavorite(item.session.id, offset) },
                                    onSetCategory = { categoryId ->
                                        viewModel.setSessionCategory(item.session.id, categoryId)
                                    },
                                    onSaveCategory = viewModel::saveSessionCategory,
                                    onDeleteCategory = viewModel::deleteSessionCategory,
                                    onRename = { renameCandidate = item.session },
                                    onDelete = {
                                        deleteSessionId = item.session.id
                                        deleteSessionTitle = item.session.title ?: untitledLabel
                                        showDeleteDialog = true
                                    },
                                    networkActionsEnabled = isServerConnected,
                                    onArchive = { changeArchive(item.session) },
                                    onMove = if (uiState.canMoveSessions && !item.session.isArchived) { { viewModel.worktrees.open(item.session) } } else null,
                                    onTerminal = { onNavigateToChat(item.session.id, true) },
                                    onWorkspace = if (viewModel.supportsLegacyWorkspaces) { { viewModel.legacyWorkspaces.open(item.session) } } else null,
                                    archiveEnabled = isServerConnected && item.session.id !in uiState.archiveChanges &&
                                        (!item.session.isArchived || uiState.canRestoreArchived),
                                )
                            }
                        } else {
                            for (group in visibleGroups) {
                                val collapsed = if (filtering) collapsedResults else collapsedProjects
                                val expanded = group.projectId !in collapsed
                                item(key = "project-${group.projectId}") {
                                ProjectHeader(
                                    name = group.projectName,
                                    directory = group.directory,
                                    branch = group.branch,
                                    sessionCount = group.sessions.size,
                                    unreadCount = group.sessions.count { it.session.id in unread },
                                    expanded = expanded,
                                    onToggle = {
                                        val updated = if (expanded) collapsed + group.projectId else collapsed - group.projectId
                                        if (filtering) collapsedResults = updated else collapsedProjects = updated
                                    },
                                     onNewSession = { viewModel.createNewSession(group.directory, creationRequest()) },
                                     newSessionEnabled = newSessionEnabled,
                                )
                            }
                                if (expanded) items(group.sessions, key = { it.session.id }) { item ->
                                val untitledLabel = stringResource(R.string.session_untitled)
                                val dirLabel = group.sessionDirLabels[item.session.id]
                                    ?.takeIf { item.session.directory.trimEnd('/') != group.directory.trimEnd('/') }
                                SessionRow(
                                    item = item,
                                    unread = item.session.id in unread,
                                    projectName = dirLabel,
                                    isSelectionMode = uiState.isSelectionMode,
                                    isSelected = item.session.id in uiState.selectedIds,
                                    favoriteCount = favoriteCount,
                                    categories = uiState.categories,
                                    onClick = {
                                        if (uiState.isSelectionMode) {
                                            viewModel.toggleSelection(item.session.id)
                                        } else {
                                            onNavigateToChat(item.session.id, false)
                                        }
                                    },
                                    onLongClick = { viewModel.toggleSelection(item.session.id) },
                                    onToggleFavorite = { viewModel.toggleFavorite(item.session.id) },
                                    onMoveFavorite = { offset -> viewModel.moveFavorite(item.session.id, offset) },
                                    onSetCategory = { categoryId ->
                                        viewModel.setSessionCategory(item.session.id, categoryId)
                                    },
                                    onSaveCategory = viewModel::saveSessionCategory,
                                    onDeleteCategory = viewModel::deleteSessionCategory,
                                    onRename = { renameCandidate = item.session },
                                    onDelete = {
                                        deleteSessionId = item.session.id
                                        deleteSessionTitle = item.session.title ?: untitledLabel
                                        showDeleteDialog = true
                                    },
                                    networkActionsEnabled = isServerConnected,
                                    onArchive = { changeArchive(item.session) },
                                    onMove = if (uiState.canMoveSessions && !item.session.isArchived) { { viewModel.worktrees.open(item.session) } } else null,
                                    onTerminal = { onNavigateToChat(item.session.id, true) },
                                    onWorkspace = if (viewModel.supportsLegacyWorkspaces) { { viewModel.legacyWorkspaces.open(item.session) } } else null,
                                    archiveEnabled = isServerConnected && item.session.id !in uiState.archiveChanges &&
                                        (!item.session.isArchived || uiState.canRestoreArchived),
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
    }

    // Quick new session dialog (recent projects)
    if (showQuickNewSession) {
        val allSessions = uiState.sessionGroups.flatMap { it.sessions }
        NewSessionQuickDialog(
            sessions = allSessions,
            limit = recentDirectoryCount,
            onSelectDirectory = { directory ->
                showQuickNewSession = false
                 viewModel.createNewSession(directory, creationRequest())
            },
            onBrowse = {
                showQuickNewSession = false
                showOpenProject = true
            },
            onDismiss = { showQuickNewSession = false }
        )
    }

    // Open Project directory browser dialog
    if (showOpenProject) {
        OpenProjectDialog(
            viewModel = viewModel,
            projects = uiState.projects,
            onSelect = { directory ->
                showOpenProject = false
                 viewModel.createNewSession(directory, creationRequest())
            },
            onDismiss = { showOpenProject = false }
        )
    }

    if (showDeleteSelectedDialog) {
        AppDialog(onDismissRequest = { showDeleteSelectedDialog = false }, modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Text(
                        text = stringResource(R.string.sessions_delete_selected),
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(stringResource(R.string.sessions_delete_selected_confirm, uiState.selectedIds.size))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        AppSecondaryButton(onClick = { showDeleteSelectedDialog = false }) {
                            Text(stringResource(R.string.cancel))
                        }
                        AppPrimaryButton(
                            onClick = {
                                viewModel.deleteSelected()
                                showDeleteSelectedDialog = false
                            },
                            destructive = true,
                        ) {
                            Text(stringResource(R.string.delete))
                        }
                    }
                }
        }
    }

    if (active && !worktreePageOwnsPresentation && worktreeState.visible &&
        (worktreeState.movingSession != null || LocalSettingsDesktopLayout.current)
    ) {
        SessionListWorktrees(
            viewModel, worktreeState, isServerConnected, isServerConnecting,
            asPage = false, onConnect = onConnectServer, onDismiss = viewModel::closeWorktrees,
            creationRequest = creationRequest,
        )
    }

    archiveCandidate?.let { session ->
        AppDialog(onDismissRequest = { archiveCandidate = null }, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(stringResource(R.string.session_archive), style = MaterialTheme.typography.titleLarge)
                Text(stringResource(R.string.session_archive_v1_limit))
                dev.minios.ocremote.ui.components.AppDialogActions(
                    dismissText = stringResource(R.string.cancel), confirmText = stringResource(R.string.session_archive),
                    onDismiss = { archiveCandidate = null },
                    onConfirm = { viewModel.setArchived(session, true); archiveCandidate = null }, confirmEnabled = isServerConnected,
                )
            }
        }
    }

    renameCandidate?.let { session ->
        key(session.id) {
            SessionRenameDialog(session.title.orEmpty(), enabled = isServerConnected, onDismiss = { renameCandidate = null }) { title ->
                if (isServerConnected && renameCandidate?.id == session.id) {
                    renameCandidate = null
                    viewModel.renameSession(session.id, title)
                }
            }
        }
    }

    // Delete confirmation dialog
    if (showDeleteDialog) {
        SessionDeleteDialog(
            title = deleteSessionTitle,
            onDismiss = { showDeleteDialog = false },
            onConfirm = {
                viewModel.deleteSession(deleteSessionId)
                showDeleteDialog = false
            },
            enabled = isServerConnected,
        )
    }
}

@Composable
private fun ProjectHeader(
    name: String,
    directory: String,
    branch: String?,
    sessionCount: Int,
    unreadCount: Int,
    expanded: Boolean,
    onToggle: () -> Unit,
    onNewSession: () -> Unit,
    newSessionEnabled: Boolean,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onToggle)
            .padding(top = 12.dp, bottom = 8.dp, start = 8.dp, end = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Icon(
            Lucide.Folder,
            contentDescription = null,
            modifier = Modifier.size(16.dp),
            tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.7f)
        )
        Column(modifier = Modifier.weight(1f)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = name,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!branch.isNullOrBlank()) {
                    Surface(
                        shape = RoundedCornerShape(5.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                    ) {
                        Text(
                            text = branch,
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                        )
                    }
                }
            }
            Text(
                text = stringResource(R.string.sessions_project_summary, directory, sessionCount),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (!expanded) UnreadSessionCount(unreadCount)
        IconButton(onClick = onNewSession, enabled = newSessionEnabled) {
            Icon(Lucide.Plus, contentDescription = stringResource(R.string.sessions_new_in_project))
        }
        Icon(
            imageVector = if (expanded) Lucide.ChevronUp else Lucide.ChevronDown,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * Directory browser dialog for opening a project.
 * Shows: known projects at top, then browsable server filesystem.
 * Supports search and tap-to-navigate into subdirectories.
 */
@Composable
private fun OpenProjectDialog(
    viewModel: SessionListViewModel,
    projects: List<Project>,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val desktop = LocalSettingsDesktopLayout.current
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    var searchQuery by remember { mutableStateOf("") }
    var currentDir by remember { mutableStateOf<String?>(null) }
    var homeDir by remember { mutableStateOf<String?>(null) }
    var directories by remember { mutableStateOf<List<FileNode>>(emptyList()) }
    var searchResults by remember { mutableStateOf<List<String>>(emptyList()) }
    var isLoading by remember { mutableStateOf(true) }
    var showCreateFolderDialog by remember { mutableStateOf(false) }
    var newFolderName by remember { mutableStateOf("") }
    var isCreatingFolder by remember { mutableStateOf(false) }
    var createFolderError by remember { mutableStateOf<String?>(null) }
    val focusRequester = remember { FocusRequester() }
    val listState = rememberLazyListState()

    val isSearching = searchQuery.isNotBlank()

    // Load home directory and initial listing
    LaunchedEffect(Unit) {
        val home = viewModel.getHomeDirectory()
        homeDir = home
        currentDir = home
        isLoading = true
        directories = viewModel.listDirectories(home)
        isLoading = false
    }

    // Re-list when currentDir changes
    LaunchedEffect(currentDir) {
        val dir = currentDir ?: return@LaunchedEffect
        listState.requestScrollToItem(0)
        if (searchQuery.isBlank()) {
            isLoading = true
            directories = viewModel.listDirectories(dir)
            isLoading = false
        }
    }

    // Search debounce
    LaunchedEffect(searchQuery) {
        if (searchQuery.isBlank()) {
            listState.requestScrollToItem(0)
            searchResults = emptyList()
            // Re-list current dir
            currentDir?.let {
                isLoading = true
                directories = viewModel.listDirectories(it)
                isLoading = false
            }
            return@LaunchedEffect
        }
        kotlinx.coroutines.delay(300)
        isLoading = true
        val baseDir = homeDir ?: "/"
        searchResults = viewModel.searchDirectories(searchQuery, baseDir)
        isLoading = false
    }

    // Focus the search field
    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(200)
        try { focusRequester.requestFocus() } catch (_: Exception) {}
    }

    /** Shorten an absolute path by replacing home prefix with ~ */
    fun tildeReplace(path: String): String {
        val home = homeDir ?: return path
        return if (path.startsWith(home)) "~" + path.removePrefix(home) else path
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        if (!desktop) ResizeFloatingDialogForIme()
        Surface(
            modifier = Modifier
                .widthIn(max = 840.dp).fillMaxWidth(0.92f)
                .then(if (desktop) Modifier.fillMaxHeight(0.75f) else Modifier.heightIn(max = 720.dp).fillMaxHeight()),
            shape = AppDialogShape,
            color = appDialogContainerColor(),
            border = appAmoledBorder(),
            tonalElevation = appDialogElevation(),
        ) {
            OpenProjectPickerLayout(
                modifier = Modifier.fillMaxSize(),
                listState = listState,
                onDismiss = onDismiss,
                onCreateFolder = {
                    showCreateFolderDialog = true
                    createFolderError = null
                    if (newFolderName.isBlank()) newFolderName = ""
                },
                search = {
                    ServerSettingSearch(
                        query = searchQuery,
                        onQueryChange = { searchQuery = it },
                        label = stringResource(R.string.sessions_search_folders),
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        fieldModifier = Modifier.focusRequester(focusRequester),
                    )
                },
                breadcrumb = {
                    currentDir?.takeUnless { isSearching }?.let { directory ->
                        val parent = if (directory != "/" && directory != homeDir) {
                            { currentDir = directory.trimEnd('/').substringBeforeLast('/').ifEmpty { "/" } }
                        } else {
                            null
                        }
                        OpenProjectBreadcrumb(tildeReplace(directory), onParent = parent)
                    }
                },
            ) {
                val noEntries = if (isSearching) searchResults.isEmpty()
                    else directories.isEmpty() && !(currentDir == homeDir && projects.isNotEmpty())
                when {
                    isLoading || noEntries -> item {
                        val statusModifier = if (desktop) Modifier.fillParentMaxSize() else Modifier.fillMaxWidth().padding(16.dp)
                        Box(statusModifier, contentAlignment = Alignment.Center) {
                            if (isLoading) {
                                PulsingDotsIndicator(dotSize = 10.dp, dotSpacing = 6.dp)
                            } else {
                                Text(
                                    stringResource(if (isSearching) R.string.sessions_no_folders else R.string.sessions_empty_directory),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                                )
                            }
                        }
                    }
                    isSearching -> items(searchResults) { path ->
                        val absolutePath = path.trimEnd('/').ifEmpty { "/" }
                        DirectoryRow(
                            displayPath = tildeReplace(absolutePath) + "/",
                            onClick = { onSelect(absolutePath) },
                            onNavigate = {
                                searchQuery = ""
                                currentDir = absolutePath
                            },
                        )
                    }
                    else -> items(directories, key = { it.name }) { node ->
                        val absolutePath = node.absolute ?: "${currentDir?.trimEnd('/')}/${node.name}"
                        DirectoryRow(
                            displayPath = tildeReplace(absolutePath) + "/",
                            onClick = { onSelect(absolutePath) },
                            onNavigate = { currentDir = absolutePath },
                        )
                    }
                }
            }
        }
    }

    if (showCreateFolderDialog) {
        val createFolder = {
            if (showCreateFolderDialog && !isCreatingFolder) {
                val parent = currentDir ?: homeDir ?: "/"
                val name = newFolderName.trim()
                if (name.isBlank()) {
                    createFolderError = context.getString(R.string.sessions_create_folder_invalid_name)
                } else {
                    isCreatingFolder = true
                    scope.launch {
                        try {
                            val result = viewModel.createDirectory(parent, name)
                            result.onSuccess { createdPath ->
                                showCreateFolderDialog = false
                                newFolderName = ""
                                createFolderError = null
                                searchQuery = ""
                                currentDir = parent
                                directories = viewModel.listDirectories(parent)
                                Toast.makeText(context,
                                    context.getString(R.string.sessions_create_folder_success, tildeReplace(createdPath)),
                                    Toast.LENGTH_SHORT).show()
                            }.onFailure { error ->
                                createFolderError = context.getString(when (error) {
                                    is IllegalArgumentException -> R.string.sessions_create_folder_invalid_name
                                    is java.nio.file.FileAlreadyExistsException -> R.string.sessions_create_folder_conflict
                                    else -> R.string.sessions_create_folder_failed
                                })
                            }
                        } finally {
                            isCreatingFolder = false
                        }
                    }
                }
            }
        }
        AppDialog(
            onDismissRequest = {
                if (!isCreatingFolder) showCreateFolderDialog = false
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(
                    text = stringResource(R.string.sessions_create_folder_title),
                    style = MaterialTheme.typography.titleMedium,
                )
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    dev.minios.ocremote.ui.components.HardwareSubmitTextField(
                        value = newFolderName,
                        onValueChange = {
                            newFolderName = it
                            createFolderError = null
                        },
                        onSubmit = createFolder,
                        enabled = !isCreatingFolder,
                        label = { Text(stringResource(R.string.sessions_create_folder_name_label)) },
                        placeholder = { Text(stringResource(R.string.sessions_create_folder_name_placeholder)) },
                        isError = createFolderError != null,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (createFolderError != null) {
                        Text(
                            text = createFolderError ?: "",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    AppSecondaryButton(
                        onClick = { showCreateFolderDialog = false },
                        enabled = !isCreatingFolder,
                    ) {
                        Text(stringResource(R.string.cancel))
                    }
                    AppPrimaryButton(
                        onClick = createFolder,
                        enabled = !isCreatingFolder,
                    ) {
                        if (isCreatingFolder) {
                            dev.minios.ocremote.ui.components.LoadingIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        } else {
                            Text(stringResource(R.string.sessions_create_folder_create))
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun OpenProjectPickerLayout(
    listState: LazyListState,
    onDismiss: () -> Unit,
    onCreateFolder: () -> Unit,
    search: @Composable () -> Unit,
    breadcrumb: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    entries: LazyListScope.() -> Unit,
) {
    val desktop = LocalSettingsDesktopLayout.current
    val amoled = isAmoledTheme()
    val heading: @Composable () -> Unit = {
        Row(
            Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 16.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(R.string.sessions_open_project),
                Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium,
            )
            if (desktop) SettingsModalClose(onClose = onDismiss)
        }
    }
    val divider: @Composable () -> Unit = {
        HorizontalDivider(Modifier.padding(vertical = 4.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
    }
    Column(modifier) {
        if (desktop) {
            heading()
            search()
            breadcrumb()
            divider()
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(
                Modifier.fillMaxSize().testTag("openProjectResults"),
                state = listState,
                contentPadding = PaddingValues(vertical = 4.dp),
            ) {
                // When the keyboard leaves only a short viewport, the controls must not take
                // all of it. The result list owns the scroll, and the action row never overlays it.
                if (!desktop) {
                    item { heading() }
                    item { search() }
                    item { Column { breadcrumb(); divider() } }
                }
                entries()
            }
            if (desktop) {
                FloatingActionButton(
                    onClick = onCreateFolder,
                    modifier = Modifier.align(Alignment.BottomEnd).navigationBarsPadding().imePadding().padding(16.dp)
                        .then(if (amoled) Modifier.appPopupBorder(FloatingActionButtonDefaults.shape) else Modifier),
                    containerColor = if (amoled) Color.Black else MaterialTheme.colorScheme.primaryContainer,
                    contentColor = if (amoled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onPrimaryContainer,
                    elevation = if (amoled) FloatingActionButtonDefaults.elevation(0.dp, 0.dp, 0.dp, 0.dp)
                        else FloatingActionButtonDefaults.elevation(),
                ) {
                    Icon(Lucide.FolderPlus, stringResource(R.string.sessions_create_folder))
                }
            }
        }
        if (!desktop) {
            HorizontalDivider()
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.End) {
                IconButton(onClick = onCreateFolder) {
                    Icon(Lucide.FolderPlus, stringResource(R.string.sessions_create_folder))
                }
                SettingsModalClose(onClose = onDismiss)
            }
        }
    }
}

@Composable
private fun OpenProjectBreadcrumb(path: String, onParent: (() -> Unit)?) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 20.dp, vertical = 4.dp)
            .then(if (onParent != null) Modifier.clip(RoundedCornerShape(4.dp)).clickable(onClick = onParent) else Modifier),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (onParent != null) {
            Icon(backIcon(), stringResource(R.string.back), Modifier.size(14.dp),
                tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.7f))
        }
        Text(
            path,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * A single directory row in the browser.
 * Tap to select. Has a chevron to navigate into the directory.
 */
@Composable
private fun DirectoryRow(
    displayPath: String,
    onClick: () -> Unit,
    onNavigate: (() -> Unit)? = null
) {
    // Split into parent + leaf for styling
    val trimmed = displayPath.trimEnd('/')
    val lastSlash = trimmed.lastIndexOf('/')
    val parent = if (lastSlash > 0) trimmed.substring(0, lastSlash + 1) else ""
    val leaf = if (lastSlash >= 0) trimmed.substring(lastSlash + 1) else trimmed
    val trailing = if (displayPath.endsWith("/")) "/" else ""

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .heightIn(min = 48.dp)
            .padding(horizontal = 20.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Icon(
            Lucide.Folder,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
        )
        Text(
            text = buildAnnotatedString {
                if (parent.isNotEmpty()) {
                    withStyle(SpanStyle(color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f))) {
                        append(parent)
                    }
                }
                withStyle(SpanStyle(
                    color = MaterialTheme.colorScheme.onSurface,
                    fontWeight = FontWeight.Medium
                )) {
                    append(leaf)
                }
                withStyle(SpanStyle(color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f))) {
                    append(trailing)
                }
            },
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
            if (onNavigate != null) {
                IconButton(
                    onClick = onNavigate,
                ) {
                    Icon(
                        forwardChevronIcon(),
                        contentDescription = stringResource(R.string.open),
                        modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                    )
                }
            }
    }
}

/**
 * Quick-start dialog for creating a new session.
 * Groups sessions by their directory to show unique project folders,
 * sorted by most recently used. One tap creates a session in that folder.
 * A "Browse..." row at the bottom opens the full directory picker.
 */
@Composable
private fun NewSessionQuickDialog(
    sessions: List<SessionItem>,
    limit: Int,
    onSelectDirectory: (String) -> Unit,
    onBrowse: () -> Unit,
    onDismiss: () -> Unit
) {
    val dirEntries = remember(sessions, limit) {
        recentSessionDirectories(sessions, limit)
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .widthIn(max = 840.dp).fillMaxWidth(0.88f)
                .wrapContentHeight(),
            shape = AppDialogShape,
            color = appDialogContainerColor(),
            border = appAmoledBorder(),
            tonalElevation = appDialogElevation(),
        ) {
            Column(modifier = Modifier.padding(vertical = 16.dp)) {
                // Header
                Text(
                    text = stringResource(R.string.sessions_new_dialog_title),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(start = 20.dp, end = 20.dp, bottom = 12.dp)
                )

                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp)
                ) {
                    items(dirEntries, key = { it.directory }) { entry ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSelectDirectory(entry.directory) }
                                .padding(horizontal = 20.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Icon(
                                Lucide.Folder,
                                contentDescription = null,
                                modifier = Modifier.size(20.dp),
                                tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.8f)
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = entry.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = entry.directory.trimEnd('/'),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Text(
                                text = "${entry.count}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                            )
                        }
                    }
                }

                // Divider
                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 4.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f)
                )

                // "Open other project..." row
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onBrowse() }
                        .padding(horizontal = 20.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(
                        Lucide.FolderOpen,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                    )
                    Text(
                        text = stringResource(R.string.sessions_open_other_project),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
private fun SessionRow(
    item: SessionItem,
    unread: Boolean,
    projectName: String? = null,
    isSelectionMode: Boolean,
    isSelected: Boolean,
    favoriteCount: Int,
    categories: List<SessionCategory>,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onToggleFavorite: () -> Unit,
    onMoveFavorite: (Int) -> Unit,
    onSetCategory: (String?) -> Unit,
    onSaveCategory: (String?, String, String, String) -> Unit,
    onDeleteCategory: (String) -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    networkActionsEnabled: Boolean,
    onArchive: () -> Unit,
    archiveEnabled: Boolean,
    onMove: (() -> Unit)?,
    onTerminal: () -> Unit,
    onWorkspace: (() -> Unit)?,
) {
    val isAmoled = isAmoledTheme()
    val clipboardManager = androidx.compose.ui.platform.LocalClipboardManager.current
    val context = LocalContext.current
    var showActions by remember { mutableStateOf(false) }
    var showCategoryPicker by remember { mutableStateOf(false) }

    val cardContent: @Composable () -> Unit = {
        val containerColor = if (isSelected) {
            if (isAmoled) {
                Color.Black
            } else {
                MaterialTheme.colorScheme.primary.copy(alpha = 0.08f)
            }
        } else {
            if (isAmoled) Color.Black else MaterialTheme.colorScheme.surfaceContainerLow
        }

        val cardColors = CardDefaults.cardColors(containerColor = containerColor)

        val cardBorder = when {
            isSelected -> BorderStroke(
                1.5.dp,
                MaterialTheme.colorScheme.primary.copy(alpha = if (isAmoled) 0.75f else 0.5f)
            )
            isAmoled -> BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f))
            else -> null
        }

        Card(
            modifier = Modifier
                .fillMaxWidth()
                .combinedClickable(
                    onClick = onClick,
                    onLongClick = onLongClick,
                ),
            colors = cardColors,
            border = cardBorder,
            shape = AppCardShape,
        ) {
            Column {
                SessionCardContent(
                    session = item.session,
                    unread = unread,
                    status = item.status,
                    isFavorite = item.isFavorite,
                    category = item.category,
                    contextLabel = projectName.orEmpty(),
                    leadingContent = {
                        AnimatedVisibility(
                            visible = isSelectionMode,
                            enter = expandHorizontally(expandFrom = Alignment.Start) + fadeIn(),
                            exit = shrinkHorizontally(shrinkTowards = Alignment.Start) + fadeOut(),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(
                                    checked = isSelected,
                                    onCheckedChange = { onClick() },
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                            }
                        }
                    },
                    trailingContent = {
                        if (!isSelectionMode) {
                            Box {
                        IconButton(onClick = { showActions = true }) {
                            Icon(Lucide.EllipsisVertical, contentDescription = stringResource(R.string.more_options))
                        }
                        DropdownMenu(
                            expanded = showActions,
                            onDismissRequest = { showActions = false },
                        ) {
                            if (dev.minios.ocremote.ui.components.LocalSessionFeatures.current.favorites) DropdownMenuItem(
                                text = {
                                    Text(stringResource(if (item.isFavorite) R.string.session_favorite_remove else R.string.session_favorite_add))
                                },
                                leadingIcon = {
                                    Icon(
                                        if (item.isFavorite) Lucide.StarOff else Lucide.Star,
                                        contentDescription = null,
                                    )
                                },
                                onClick = {
                                    showActions = false
                                    onToggleFavorite()
                                },
                            )
                            if (dev.minios.ocremote.ui.components.LocalSessionFeatures.current.categories) DropdownMenuItem(
                                text = { Text(stringResource(R.string.session_category)) },
                                leadingIcon = {
                                    Icon(
                                        imageVector = item.category?.let { sessionCategoryIcon(it.icon) }
                                            ?: Lucide.Tag,
                                        contentDescription = null,
                                        tint = item.category?.let { sessionCategoryColor(it.color) }
                                            ?: LocalContentColor.current,
                                    )
                                },
                                onClick = {
                                    showActions = false
                                    showCategoryPicker = true
                                },
                            )
                            if (item.isFavorite) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.session_favorite_move_up)) },
                                    leadingIcon = { Icon(Lucide.ArrowUp, contentDescription = null) },
                                    enabled = (item.favoriteIndex ?: 0) > 0,
                                    onClick = {
                                        showActions = false
                                        onMoveFavorite(-1)
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.session_favorite_move_down)) },
                                    leadingIcon = { Icon(Lucide.ArrowDown, contentDescription = null) },
                                    enabled = (item.favoriteIndex ?: Int.MAX_VALUE) < favoriteCount - 1,
                                    onClick = {
                                        showActions = false
                                        onMoveFavorite(1)
                                    },
                                )
                            }
                            HorizontalDivider(
                                modifier = Modifier.padding(vertical = 4.dp),
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f),
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.session_copy_id)) },
                                leadingIcon = { Icon(Lucide.Copy, contentDescription = null) },
                                onClick = {
                                    showActions = false
                                    clipboardManager.setText(androidx.compose.ui.text.AnnotatedString(item.session.id))
                                    Toast.makeText(
                                        context,
                                        context.getString(R.string.chat_copied_clipboard),
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.session_rename)) },
                                leadingIcon = { Icon(Lucide.Pencil, contentDescription = null) },
                                enabled = networkActionsEnabled,
                                onClick = {
                                    showActions = false
                                    onRename()
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(if (item.session.isArchived) R.string.session_restore else R.string.session_archive)) },
                                leadingIcon = { Icon(if (item.session.isArchived) Lucide.ArchiveRestore else Lucide.Archive, null) },
                                enabled = archiveEnabled,
                                onClick = { showActions = false; onArchive() },
                            )
                            if (onMove != null) DropdownMenuItem(
                                text = { Text(stringResource(R.string.session_move)) },
                                leadingIcon = { Icon(Lucide.FolderInput, null) },
                                enabled = networkActionsEnabled,
                                onClick = { showActions = false; onMove() },
                            )
                             DropdownMenuItem(
                                text = { Text(stringResource(R.string.tool_terminal)) },
                                leadingIcon = { Icon(Lucide.Terminal, null) }, enabled = networkActionsEnabled,
                                 onClick = { showActions = false; onTerminal() },
                             )
                             if (onWorkspace != null) DropdownMenuItem(text = { Text(stringResource(R.string.legacy_workspaces_title)) },
                                 leadingIcon = { Icon(Lucide.Boxes, null) }, enabled = networkActionsEnabled,
                                 onClick = { showActions = false; onWorkspace() })
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error) },
                                leadingIcon = {
                                    Icon(
                                        Lucide.Trash2,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.error,
                                    )
                                },
                                enabled = networkActionsEnabled,
                                onClick = {
                                    showActions = false
                                    onDelete()
                                },
                            )
                        }
                            }
                        }
                    },
                )
            }
        }
    }

    cardContent()

    if (showCategoryPicker && dev.minios.ocremote.ui.components.LocalSessionFeatures.current.categories) {
        SessionCategoryPickerDialog(
            categories = categories,
            selectedCategoryId = item.category?.id,
            onSelect = { categoryId ->
                onSetCategory(categoryId)
                showCategoryPicker = false
            },
            onSaveCategory = onSaveCategory,
            onDeleteCategory = onDeleteCategory,
            onDismiss = { showCategoryPicker = false },
        )
    }
}

@Composable
internal fun SessionCategoryPickerDialog(
    categories: List<SessionCategory>,
    selectedCategoryId: String?,
    onSelect: (String?) -> Unit,
    onSaveCategory: (String?, String, String, String) -> Unit,
    onDeleteCategory: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var showManager by remember { mutableStateOf(false) }
    AppDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.session_category),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(bottom = 6.dp),
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState())
                    .selectableGroup(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .selectable(selected = selectedCategoryId == null, role = Role.RadioButton) { onSelect(null) }
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Lucide.BadgeX, contentDescription = null)
                    Text(
                        text = stringResource(R.string.session_category_none),
                        modifier = Modifier.weight(1f).padding(horizontal = 12.dp),
                    )
                    if (selectedCategoryId == null) Icon(Lucide.Check, contentDescription = null)
                }
                categories.forEach { category ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .selectable(selected = selectedCategoryId == category.id, role = Role.RadioButton) {
                                onSelect(category.id)
                            }
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = sessionCategoryIcon(category.icon),
                            contentDescription = null,
                            tint = sessionCategoryColor(category.color),
                        )
                        Text(
                            text = category.name,
                            modifier = Modifier.weight(1f).padding(horizontal = 12.dp),
                        )
                        if (selectedCategoryId == category.id) Icon(Lucide.Check, contentDescription = null)
                    }
                }
            }
            HorizontalDivider(
                modifier = Modifier.padding(vertical = 4.dp),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f),
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .clickable { showManager = true }
                    .padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    Lucide.Pencil,
                    contentDescription = null,
                    modifier = Modifier.size(22.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = stringResource(R.string.settings_session_categories),
                    modifier = Modifier.padding(start = 12.dp),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            AppSecondaryButton(
                onClick = onDismiss,
                modifier = Modifier.align(Alignment.End),
            ) {
                Text(stringResource(R.string.cancel))
            }
        }
    }
    if (showManager) {
        SessionCategoriesDialog(
            categories = categories,
            onSave = onSaveCategory,
            onDelete = onDeleteCategory,
            onDismiss = { showManager = false },
        )
    }
}
