package dev.minios.ocremote.ui.screens.sessions

import dev.minios.ocremote.logging.AppLogger as Log
import androidx.lifecycle.SavedStateHandle
import dev.minios.ocremote.BuildConfig
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.minios.ocremote.data.api.FileNode
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.repository.EventReducer
import dev.minios.ocremote.data.repository.DirectoryScope
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.data.repository.observeAdditionalApiFeatures
import dev.minios.ocremote.data.repository.additionalApiFeatureAllowed
import dev.minios.ocremote.data.repository.AdditionalApiFeature
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.domain.model.Project
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.SessionStatus
import dev.minios.ocremote.domain.model.SessionCategory
import dev.minios.ocremote.domain.model.FavoriteSessionSnapshot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private const val TAG = "SessionListViewModel"

/** OpenCode's catch-all project id; not authoritative for grouping. */
private const val GLOBAL_PROJECT_ID = "global"
private const val WORKTREE_DRAFTS = "worktreeDrafts"
internal const val WORKTREE_ACTIVE_VISIT = "worktreeActiveVisit"

internal data class WorktreeSessionCreation(
    val openRevision: Int = -1,
    val inProgress: Boolean = false,
    val failed: Boolean = false,
)

data class SessionListUiState(
    val sessionGroups: List<ProjectSessionGroup> = emptyList(),
    val projects: List<Project> = emptyList(),
    val serverName: String = "",
    val isLoading: Boolean = true,
    val error: String? = null,
    val selectedIds: Set<String> = emptySet(),
    val isSelectionMode: Boolean = false,
    val categories: List<SessionCategory> = emptyList(),
    val showingArchived: Boolean = false,
    val canRestoreArchived: Boolean = false,
    val canMoveSessions: Boolean = false,
    val archiveChanges: Set<String> = emptySet(),
)

/** A group of sessions belonging to a project. */
data class ProjectSessionGroup(
    val projectId: String,
    val projectName: String,
    val directory: String,
    val sessions: List<SessionItem>,
    val branch: String? = null,
    /** Per-session tilde-path labels (sessionId -> tildePath) for flat display. */
    val sessionDirLabels: Map<String, String> = emptyMap()
)

internal fun buildProjectSessionGroups(
    sessions: List<SessionItem>,
    projects: List<Project>,
    homeDir: String?,
    branches: Map<DirectoryScope, String?>,
    serverId: String,
): List<ProjectSessionGroup> {
    fun isWindowsPath(path: String) = path.startsWith("\\\\") ||
        (path.length >= 3 && path[0].isLetter() && path[1] == ':' && path[2] in "/\\")
    fun normalized(path: String): String {
        if (!isWindowsPath(path)) return path.trimEnd('/').ifEmpty { "/" }
        val trimmed = path.trimEnd('/', '\\')
        return if (trimmed.length == 2 && trimmed[1] == ':') trimmed + path[2] else trimmed
    }
    fun pathKey(path: String): String = normalized(path).let {
        if (isWindowsPath(it)) it.replace('\\', '/') else it
    }
    fun within(directory: String, root: String) = directory == root ||
        directory.startsWith(root.trimEnd('/') + "/")
    fun displayPath(path: String): String {
        val dir = normalized(path)
        return if (!homeDir.isNullOrBlank() && within(pathKey(dir), pathKey(homeDir))) {
            "~" + pathKey(dir).removePrefix(pathKey(homeDir).trimEnd('/'))
        } else {
            dir
        }
    }
    fun projectFor(session: Session): Project? {
        // Global is a catch-all ID; its broad worktree must not swallow unrelated directories.
        val isGlobalSession = session.projectId == GLOBAL_PROJECT_ID
        if (!isGlobalSession) {
            projects.firstOrNull { it.id.isNotBlank() && it.id == session.projectId }?.let { return it }
        }
        val directory = pathKey(session.directory)
        return projects
            .filter { !isGlobalSession || it.id != GLOBAL_PROJECT_ID }
            .filter { project ->
                val root = project.worktree.ifBlank { project.path }
                root.isNotBlank() && within(directory, pathKey(root))
            }
            .maxByOrNull { pathKey(it.worktree.ifBlank { it.path }).length }
    }

    return sessions
        .groupBy { item ->
            val project = projectFor(item.session)
            project?.id?.takeIf { it.isNotBlank() }
                ?: "directory:${pathKey(item.session.directory)}"
        }
        .map { (key, items) ->
            val sorted = sortSessionItems(items)
            val project = projectFor(sorted.first().session)
            val directory = normalized(
                project?.worktree?.takeIf { it.isNotBlank() }
                    ?: project?.path?.takeIf { it.isNotBlank() }
                    ?: sorted.first().session.directory,
            )
            val branch = branches.entries.firstOrNull { (scope, _) ->
                scope.serverId == serverId && pathKey(scope.directory) == pathKey(directory)
            }?.value
            ProjectSessionGroup(
                projectId = project?.id ?: key,
                projectName = project?.name?.takeIf { it.isNotEmpty() }
                    ?: pathKey(directory).trimEnd('/').substringAfterLast('/').ifEmpty { "/" },
                directory = directory,
                sessions = sorted,
                branch = branch,
                sessionDirLabels = sorted.associate { it.session.id to displayPath(it.session.directory) },
            )
        }
        .sortedWith(compareByDescending<ProjectSessionGroup> { group ->
            group.sessions.any { it.isFavorite }
        }.thenBy { group ->
            group.sessions.mapNotNull { it.favoriteIndex }.minOrNull() ?: Int.MAX_VALUE
        }.thenByDescending { group ->
            group.sessions.maxOfOrNull { it.session.time.updated } ?: 0
        }.thenBy { it.projectName.lowercase() })
}

data class SessionItem(
    val session: Session,
    val status: SessionStatus = SessionStatus.Idle,
    val favoriteIndex: Int? = null,
    val category: SessionCategory? = null,
) {
    val isFavorite: Boolean get() = favoriteIndex != null
}

internal fun sortSessionItems(items: List<SessionItem>): List<SessionItem> = items.sortedWith(
    compareByDescending<SessionItem> { it.isFavorite }
        .thenBy { it.favoriteIndex ?: Int.MAX_VALUE }
        .thenByDescending { it.session.time.updated }
)

internal data class DirectoryPathQuery(val parent: String, val segment: String)

internal fun parseDirectoryPathQuery(query: String, homeDirectory: String): DirectoryPathQuery? {
    val trimmed = query.trim()
    val expanded = when {
        trimmed == "~" -> homeDirectory
        trimmed.startsWith("~/") -> homeDirectory.trimEnd('/') + trimmed.removePrefix("~")
        trimmed.startsWith('/') -> trimmed
        else -> return null
    }
    if (expanded == "/") return DirectoryPathQuery("/", "")
    if (expanded.endsWith('/')) return DirectoryPathQuery(expanded.trimEnd('/').ifEmpty { "/" }, "")
    val parent = expanded.substringBeforeLast('/', missingDelimiterValue = "")
        .ifEmpty { "/" }
    return DirectoryPathQuery(parent, expanded.substringAfterLast('/'))
}

@HiltViewModel(assistedFactory = SessionListViewModel.Factory::class)
class SessionListViewModel @AssistedInject constructor(
    private val savedStateHandle: SavedStateHandle,
    eventStores: dev.minios.ocremote.data.repository.ServerEventStore,
    private val api: OpenCodeApi,
    private val settingsRepository: SettingsRepository,
    private val connectionStateRepository: ServerConnectionStateRepository,
    @dagger.hilt.android.qualifiers.ApplicationContext private val appContext: android.content.Context,
    private val json: kotlinx.serialization.json.Json,
    @Assisted private val server: ServerConfig,
    private val sessionUnread: dev.minios.ocremote.data.repository.SessionUnreadRepository? = null,
) : ViewModel() {
    @AssistedFactory
    interface Factory {
        fun create(server: ServerConfig): SessionListViewModel
    }

    private val serverName: String = server.displayName
    val serverId: String = server.id
    private val profileRevision = server.localConnectionRevision
    private val eventReducer = eventStores.forServer(serverId)

    private val conn = ServerConnection.from(server.url, server.username, server.password)
    val additionalApiFeatures = settingsRepository.observeAdditionalApiFeatures(viewModelScope)
    private var pendingWorktreeVisit = WorktreeVisitSnapshot.restore(
        savedStateHandle.get<ArrayList<Any>>(WORKTREE_ACTIVE_VISIT), serverId, profileRevision,
    )
    private var restoredWorktreeOpenRevision: Int? = null
    internal val worktreeEditor = WorktreeEditorState(
        initialDrafts = savedStateHandle.get<ArrayList<Any>>(WORKTREE_DRAFTS)?.let {
            // A recreated manager starts a new revision sequence; only the project-scoped drafts carry over.
            WorktreeDraftBook.restore(it).copy(scope = null, openRevision = -1, selectionRevision = -1)
        } ?: WorktreeDraftBook(),
        saveDrafts = { book -> savedStateHandle[WORKTREE_DRAFTS] = ArrayList(book.savedValues()) },
        onVisitChanged = ::worktreeFormChanged,
    )
    private val _worktreeSessionCreation = MutableStateFlow(WorktreeSessionCreation())
    internal val worktreeSessionCreation = _worktreeSessionCreation.asStateFlow()
    private var projectRevision = 0
    val worktrees = WorktreeManager(viewModelScope, api, conn, ::isServerConnected,
        canEditCanonical = { additionalApiFeatureAllowed(additionalApiFeatures.value,
            dev.minios.ocremote.data.api.ServerProtocolRegistry.knownProtocol(conn), AdditionalApiFeature.PROJECT_CANONICAL) },
        onProjectUpdated = { previous, updated ->
            projectRevision++
            _projects.update { current ->
                val projects = current.filterNot { it.id == previous.id && it.id != updated.id }
                if (updated.isArchived) projects.filterNot { it.id == updated.id }
                else if (projects.any { it.id == updated.id }) projects.map { if (it.id == updated.id) updated else it }
                else projects + updated
            }
        },
        onMoved = { session -> eventReducer.upsertSession(serverId, session) })
    val sessionImport = SessionImportManager(viewModelScope, api, conn, ::isServerConnected, json,
        canOpen = { supportsSessionImport },
        openInput = { uri -> appContext.contentResolver.openInputStream(android.net.Uri.parse(uri)) ?: error("Unable to read selected file") },
        onImported = { session -> eventReducer.upsertSession(serverId, session); requestSessionNavigation(session.id) })
    val supportsSessionImport: Boolean get() = additionalApiFeatureAllowed(additionalApiFeatures.value,
        dev.minios.ocremote.data.api.ServerProtocolRegistry.knownProtocol(conn), AdditionalApiFeature.SESSION_IMPORT)
    val supportsLegacyWorkspaces: Boolean get() = dev.minios.ocremote.data.api.ServerProtocolRegistry.knownProtocol(conn) == dev.minios.ocremote.data.api.ServerProtocol.V1
    val legacyWorkspaces = LegacyWorkspaceManager(viewModelScope, api, conn, ::isServerConnected, json,
        eventReducer.workspaceStatuses) { session -> eventReducer.upsertSession(serverId, session) }

    internal fun createWorkspaceSession(
        workspace: dev.minios.ocremote.data.api.WorkspaceInfo,
        request: SessionCreationRequest? = null,
    ) {
        if (!isServerConnected()) return
        val state = legacyWorkspaces.state.value
        if (workspace.projectId != state.projectId) return
        viewModelScope.launch {
            try {
                val session = api.createSession(conn, directory = state.directory, workspaceId = workspace.id)
                eventReducer.upsertSession(serverId, session)
                legacyWorkspaces.close()
                requestSessionNavigation(session.id, request)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { Log.e(TAG, "Unable to create workspace session", e); _error.value = e.message }
        }
    }

    internal val sessionSort = settingsRepository.sessionListSort.map { id ->
        SessionSort.entries.firstOrNull { it.name == id } ?: SessionSort.UPDATED
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), SessionSort.UPDATED)

    internal fun setSessionSort(sort: SessionSort) {
        viewModelScope.launch { settingsRepository.setSessionListSort(sort.name) }
    }

    val groupSessionsByProject: StateFlow<Boolean> = settingsRepository.groupSessionsByProject.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        false,
    )

    val recentDirectoryCount: StateFlow<Int> = settingsRepository.recentDirectoryCount.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        20,
    )

    private val favoriteSessionIds: StateFlow<List<String>> = settingsRepository.favoriteSessionIds(serverId).stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        emptyList(),
    )

    private val sessionCategories: StateFlow<List<SessionCategory>> = settingsRepository.sessionCategories.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        emptyList(),
    )

    private val categoryAssignments: StateFlow<Map<String, String>> =
        settingsRepository.sessionCategoryAssignments(serverId).stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5_000),
            emptyMap(),
        )

    private val _error = MutableStateFlow<String?>(null)
    private val _isLoading = MutableStateFlow(true)
    private val _projects = MutableStateFlow<List<Project>>(emptyList())
    private val _homeDir = MutableStateFlow<String?>(null)
    private val _selectedIds = MutableStateFlow<Set<String>>(emptySet())
    private val showingArchived = savedStateHandle.getStateFlow("showArchived", false)
    private val canRestoreArchived = MutableStateFlow(false)
    private val canMoveSessions = MutableStateFlow(false)
    private val archiveChanges = MutableStateFlow<Set<String>>(emptySet())
    private val _createdSessions = MutableStateFlow<List<SessionCreationResult>>(emptyList())
    internal val createdSessions = _createdSessions.asStateFlow()
    private var sessionCreationJob: Job? = null
    private var sessionLoadJob: Job? = null
    private var homeDirectoryJob: Job? = null

    private fun requestSessionNavigation(sessionId: String, request: SessionCreationRequest? = null) {
        _createdSessions.update { it + SessionCreationResult(sessionId, request) }
    }

    internal fun acknowledgeSessionNavigation(result: SessionCreationResult) {
        _createdSessions.update { if (it.firstOrNull() == result) it.drop(1) else it }
    }

    @Suppress("UNCHECKED_CAST")
    val uiState: StateFlow<SessionListUiState> = combine(
        listOf(
            eventReducer.sessions,
            eventReducer.sessionStatuses,
            eventReducer.serverSessions,
            _isLoading,
            _error,
            _projects,
            _homeDir,
            _selectedIds,
            eventReducer.vcsBranches,
            favoriteSessionIds,
            sessionCategories,
            categoryAssignments,
            settingsRepository.sessionFeatures,
            showingArchived,
            canRestoreArchived,
            archiveChanges,
            canMoveSessions,
        )
    ) { values ->
        val allSessions = values[0] as List<Session>
        val statuses = values[1] as Map<String, SessionStatus>
        val serverSessions = values[2] as Map<String, Set<String>>
        val loading = values[3] as Boolean
        val error = values[4] as String?
        val projects = values[5] as List<Project>
        val homeDir = values[6] as String?
        val selectedIds = values[7] as Set<String>
        val branches = values[8] as Map<DirectoryScope, String?>
        val favoriteIds = values[9] as List<String>
        val categories = values[10] as List<SessionCategory>
        val assignments = values[11] as Map<String, String>
        val features = values[12] as dev.minios.ocremote.domain.model.SessionFeatures
        val archived = values[13] as Boolean
        val favoriteOrder = if (features.favorites) favoriteIds.withIndex().associate { (index, id) -> id to index } else emptyMap()
        val categoriesById = if (features.categories) categories.associateBy { it.id } else emptyMap()

        // Filter sessions belonging to this server
        val serverSessionIds = serverSessions[serverId] ?: emptySet()
        val sessions = visibleRootSessions(allSessions, serverSessionIds, archived)
            .sortedByDescending { it.time.updated }
            .map { session ->
                SessionItem(
                    session = session,
                    status = statuses[session.id] ?: SessionStatus.Idle,
                    favoriteIndex = favoriteOrder[session.id],
                    category = assignments[session.id]?.let(categoriesById::get),
                )
            }

        val groups = buildProjectSessionGroups(sessions, projects, homeDir, branches, serverId)

        val visibleSessionIds = sessions.map { it.session.id }.toSet()
        val validSelectedIds = selectedIds.intersect(visibleSessionIds)
        if (validSelectedIds != selectedIds) {
            _selectedIds.value = validSelectedIds
        }

        SessionListUiState(
            sessionGroups = groups,
            projects = projects,
            serverName = serverName,
            isLoading = loading,
            error = error,
            selectedIds = validSelectedIds,
            isSelectionMode = validSelectedIds.isNotEmpty(),
            categories = if (features.categories) categories else emptyList(),
            showingArchived = archived,
            canRestoreArchived = values[14] as Boolean,
            canMoveSessions = values[16] as Boolean,
            archiveChanges = values[15] as Set<String>,
        )
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        SessionListUiState(serverName = serverName)
    )

    init {
        pendingWorktreeVisit?.let {
            worktrees.restoreManagementVisit(it.project, it.includeArchived)
            restoredWorktreeOpenRevision = worktrees.state.value.openRevision
        }
        viewModelScope.launch {
            worktrees.state.collect { state ->
                worktreeEditor.reconcile(state)
                applyRestoredWorktreeForm(state)
                saveWorktreeVisit(state)
            }
        }
        viewModelScope.launch {
            connectionStateRepository.connectedServerIdsFor(conn)
                .map { serverId in it }
                .distinctUntilChanged()
                .collect { connected ->
                    worktrees.onConnectionChanged(connected)
                    if (connected) {
                        loadHomeDir()
                        loadSessions()
                    } else {
                        sessionLoadJob?.cancel()
                        homeDirectoryJob?.cancel()
                        _isLoading.value = false
                        _error.value = null
                    }
                }
        }
        viewModelScope.launch {
            while (true) {
                delay(5_000)
                if (isServerConnected()) refreshSessionStatuses()
            }
        }
    }

    private fun isServerConnected(): Boolean = serverId in connectionStateRepository.connectedServerIdsFor(conn).value

    internal fun closeWorktrees() {
        worktrees.close()
        pendingWorktreeVisit = null
        saveWorktreeVisit(worktrees.state.value)
    }

    private fun applyRestoredWorktreeForm(state: WorktreeUiState) {
        val pending = pendingWorktreeVisit ?: return
        if (!state.visible || state.movingSession != null || state.openRevision != restoredWorktreeOpenRevision ||
            state.projectSelectionRevision != 0
        ) {
            pendingWorktreeVisit = null
            return
        }
        if (!state.catalogLoaded) return
        val project = pending.project?.resolve(state.projects)
        if (project == null || project != state.project) {
            pendingWorktreeVisit = null
            return
        }
        if (!state.entriesLoaded) return // Incomplete read: leave the list and Retry available.
        pendingWorktreeVisit = null
        worktreeEditor.visit = pending.validatedForm(state)
    }

    private fun worktreeFormChanged() {
        // Explicit UI changes supersede a deferred restore after a read failure.
        pendingWorktreeVisit = null
        saveWorktreeVisit(worktrees.state.value)
    }

    private fun saveWorktreeVisit(state: WorktreeUiState) {
        if (!state.visible || state.movingSession != null) {
            savedStateHandle.remove<ArrayList<Any>>(WORKTREE_ACTIVE_VISIT)
            return
        }
        val form = if (state.working || state.identityResolutionPending) {
            WorktreeVisit(state.openRevision, state.projectSelectionRevision)
        } else worktreeEditor.visitFor(state)
        val snapshot = pendingWorktreeVisit
            ?: WorktreeVisitSnapshot(state.project?.worktreeDraftScope(), state.includeArchived, form)
        savedStateHandle[WORKTREE_ACTIVE_VISIT] = snapshot.savedValues(serverId, profileRevision)
    }

    fun setGroupSessionsByProject(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setGroupSessionsByProject(enabled) }
    }

    fun toggleFavorite(sessionId: String) {
        val favorites = favoriteSessionIds.value
        val session = uiState.value.sessionGroups
            .asSequence()
            .flatMap { it.sessions.asSequence() }
            .firstOrNull { it.session.id == sessionId }
            ?.session
        viewModelScope.launch {
            settingsRepository.setSessionFavorite(
                serverId = serverId,
                sessionId = sessionId,
                favorite = sessionId !in favorites,
                snapshot = session?.let(FavoriteSessionSnapshot::from),
            )
        }
    }

    fun moveFavorite(sessionId: String, offset: Int) {
        viewModelScope.launch {
            settingsRepository.moveFavoriteSession(serverId, sessionId, offset)
        }
    }

    fun setSessionCategory(sessionId: String, categoryId: String?) {
        viewModelScope.launch {
            settingsRepository.setSessionCategory(serverId, sessionId, categoryId)
        }
    }

    fun saveSessionCategory(id: String?, name: String, color: String, icon: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        viewModelScope.launch {
            settingsRepository.saveSessionCategory(
                SessionCategory(
                    id = id ?: java.util.UUID.randomUUID().toString(),
                    name = trimmed,
                    color = color,
                    icon = icon,
                ),
            )
        }
    }

    fun deleteSessionCategory(categoryId: String) {
        viewModelScope.launch { settingsRepository.deleteSessionCategory(categoryId) }
    }

    fun loadSessions() {
        if (!isServerConnected()) return
        sessionLoadJob?.cancel()
        sessionLoadJob = viewModelScope.launch {
            _isLoading.value = true
            _error.value = null
            try {
                canRestoreArchived.value = api.supportsSessionRestore(conn)
                canMoveSessions.value = api.supportsSessionMove(conn)
                if (showingArchived.value) {
                    val archived = api.listArchivedSessions(conn)
                    eventReducer.setSessions(serverId, archived)
                    return@launch
                }
                // Load all projects first
                val revision = projectRevision
                val loadedProjects = api.listProjects(conn)
                val projects = if (revision == projectRevision) loadedProjects.also { _projects.value = it }
                    else _projects.value
                if (BuildConfig.DEBUG) Log.d(TAG, "Loaded ${projects.size} projects for multi-project session fetch")

                for (directory in api.sessionListDirectories(conn, projects)) {
                    try {
                        eventReducer.setSessions(serverId, api.listSessions(conn, directory))
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        Log.e(TAG, "Failed to load sessions for checkout $directory", e)
                        _error.value = e.message
                    }
                }
                refreshSessionStatuses(projects)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.e(TAG, "Failed to load sessions", e)
                _error.value = e.message ?: "Failed to load sessions"
            } finally {
                _isLoading.value = false
            }
        }
    }

    fun showArchived(show: Boolean) {
        savedStateHandle["showArchived"] = show
        _selectedIds.value = emptySet()
        loadSessions()
    }

    fun setArchived(session: Session, archived: Boolean) {
        if (!isServerConnected() || session.id in archiveChanges.value || (!archived && !canRestoreArchived.value)) return
        archiveChanges.update { it + session.id }
        viewModelScope.launch {
            try {
                val updated = api.setSessionArchived(conn, session, archived)
                eventReducer.upsertSession(serverId, updated)
                if (session.id in favoriteSessionIds.value) {
                    try {
                        settingsRepository.cacheFavoriteSessionSnapshots(mapOf(
                            settingsRepository.favoriteSessionSnapshotKey(serverId, session.id) to FavoriteSessionSnapshot.from(updated),
                        ))
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { Log.e(TAG, "Failed to cache favorite archive state", e) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to change session archive state", e)
                _error.value = e.message ?: "Session archive operation failed"
            } finally {
                archiveChanges.update { it - session.id }
            }
        }
    }

    private suspend fun refreshSessionStatuses(projects: List<Project> = _projects.value) {
        if (!isServerConnected()) return
        val directories = api.sessionListDirectories(conn, projects)
        val serverSessionIds = eventReducer.serverSessions.value[serverId].orEmpty()
        for (directory in directories) {
            try {
                val sessionIds = eventReducer.sessions.value.asSequence()
                    .filter { it.id in serverSessionIds }
                    .filter { directory == null || it.directory == directory }
                    .map { it.id }
                    .toSet()
                val statuses = api.listSessionStatuses(conn, directory)
                eventReducer.replaceSessionStatuses(serverId, sessionIds, statuses)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (BuildConfig.DEBUG) Log.d(TAG, "Failed to refresh project statuses: ${e::class.java.simpleName}")
            }
        }
    }

    private fun loadHomeDir() {
        if (!isServerConnected()) return
        homeDirectoryJob?.cancel()
        homeDirectoryJob = viewModelScope.launch {
            getHomeDirectory()
        }
    }

    internal fun createNewSession(directory: String? = null, request: SessionCreationRequest? = null) =
        createSession(directory, request)

    internal fun createWorktreeSession(directory: String, request: SessionCreationRequest? = null) {
        val state = worktrees.state.value
        if (!state.visible || state.movingSession != null || state.loading || state.working ||
            state.identityResolutionPending || state.entries.none { it.directory == directory }
        ) return
        createSession(directory, request, worktreeRevision = state.openRevision)
    }

    private fun createSession(directory: String?, request: SessionCreationRequest?, worktreeRevision: Int? = null) {
        if (!isServerConnected() || sessionCreationJob?.isActive == true) return
        if (worktreeRevision != null) _worktreeSessionCreation.value = WorktreeSessionCreation(worktreeRevision, true)
        sessionCreationJob = viewModelScope.launch {
            try {
                val session = api.createSession(conn, directory = directory)
                // The SSE stream should pick up the new session, but also add directly
                eventReducer.setSessions(serverId, listOf(session))
                if (BuildConfig.DEBUG) Log.d(TAG, "Created new session: ${session.id}")
                requestSessionNavigation(session.id, request)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.e(TAG, "Failed to create session", e)
                _error.value = e.message ?: "Failed to create session"
                if (worktreeRevision != null) _worktreeSessionCreation.update { it.copy(failed = true) }
            } finally {
                if (worktreeRevision != null) _worktreeSessionCreation.update { it.copy(inProgress = false) }
            }
        }
    }

    fun deleteSession(sessionId: String) {
        if (!isServerConnected()) return
        viewModelScope.launch {
            try {
                val success = api.deleteSession(conn, sessionId)
                if (success) {
                    sessionUnread?.forgetSession(server, sessionId)
                    settingsRepository.setSessionFavorite(serverId, sessionId, false)
                    settingsRepository.setSessionCategory(serverId, sessionId, null)
                    if (BuildConfig.DEBUG) Log.d(TAG, "Deleted session $sessionId")
                    loadSessions()
                } else {
                    _error.value = "Failed to delete session"
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.e(TAG, "Failed to delete session", e)
                _error.value = e.message ?: "Failed to delete session"
            }
        }
    }

    fun toggleSelection(sessionId: String) {
        _selectedIds.update { selected ->
            if (sessionId in selected) selected - sessionId else selected + sessionId
        }
    }

    fun clearSelection() {
        _selectedIds.value = emptySet()
    }

    private fun sessionIds(groups: List<ProjectSessionGroup>) =
        groups.asSequence().flatMap { it.sessions }.map { it.session.id }.toSet()

    fun selectAll(groups: List<ProjectSessionGroup>) {
        _selectedIds.value = sessionIds(groups)
    }

    fun retainSelection(groups: List<ProjectSessionGroup>) {
        val matching = sessionIds(groups)
        _selectedIds.update { it.intersect(matching) }
    }

    fun deleteSelected() {
        if (!isServerConnected()) return
        viewModelScope.launch {
            val ids = _selectedIds.value
            if (ids.isEmpty()) return@launch
            try {
                val results = coroutineScope {
                    ids.map { id ->
                        async {
                            id to api.deleteSession(conn, id)
                        }
                    }.awaitAll()
                }
                val failed = results.filterNot { it.second }
                results.filter { it.second }.forEach { (id, _) ->
                    sessionUnread?.forgetSession(server, id)
                    settingsRepository.setSessionFavorite(serverId, id, false)
                    settingsRepository.setSessionCategory(serverId, id, null)
                }
                if (failed.isNotEmpty()) {
                    _error.value = "Failed to delete ${failed.size} session(s)"
                }
                clearSelection()
                loadSessions()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.e(TAG, "Failed to delete selected sessions", e)
                _error.value = e.message ?: "Failed to delete selected sessions"
            }
        }
    }

    fun renameSession(sessionId: String, newTitle: String) {
        if (!isServerConnected()) return
        viewModelScope.launch {
            try {
                api.updateSession(conn, sessionId, newTitle)
                if (BuildConfig.DEBUG) Log.d(TAG, "Renamed session $sessionId to '$newTitle'")
                loadSessions()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.e(TAG, "Failed to rename session", e)
                _error.value = e.message ?: "Failed to rename session"
            }
        }
    }

    // ============ Directory browsing for Open Project ============

    /** Get the server's home directory (cached). */
    suspend fun getHomeDirectory(): String {
        _homeDir.value?.let { return it }
        return try {
            val paths = api.getServerPaths(conn)
            val home = paths.home
            _homeDir.value = home
            if (BuildConfig.DEBUG) Log.d(TAG, "Server home directory resolved")
            home
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.e(TAG, "Failed to get server paths", e)
            "/"
        }
    }

    /** List directories in a given path on the server. */
    suspend fun listDirectories(directory: String): List<FileNode> {
        if (!isServerConnected()) return emptyList()
        return try {
            val nodes = api.listDirectory(conn, path = "", directory = directory)
            nodes.filter { it.type == "directory" }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.e(TAG, "Failed to list directory", e)
            emptyList()
        }
    }

    /** Search names fuzzily, but resolve typed absolute and home-relative paths like the WebUI. */
    suspend fun searchDirectories(query: String, directory: String): List<String> {
        if (!isServerConnected()) return emptyList()
        val pathQuery = parseDirectoryPathQuery(query, directory)
        if (pathQuery != null) {
            val parentNodes = listDirectories(pathQuery.parent)
            if (pathQuery.segment.isEmpty()) {
                return (listOf(pathQuery.parent) + parentNodes.map { node ->
                    node.absolute ?: joinDirectory(pathQuery.parent, node.name)
                }).distinct()
            }

            val matches = parentNodes.filter { node ->
                node.name.contains(pathQuery.segment, ignoreCase = true)
            }
            val exact = matches.firstOrNull { it.name.equals(pathQuery.segment, ignoreCase = true) }
            if (exact != null) {
                val exactPath = exact.absolute ?: joinDirectory(pathQuery.parent, exact.name)
                val children = listDirectories(exactPath).map { node ->
                    node.absolute ?: joinDirectory(exactPath, node.name)
                }
                return (listOf(exactPath) + children).distinct()
            }
            return matches.map { it.absolute ?: joinDirectory(pathQuery.parent, it.name) }.distinct()
        }

        return try {
            api.findFiles(conn, query = query, type = "directory", directory = directory, limit = 50)
                .map { result ->
                    if (result.startsWith('/')) result.trimEnd('/')
                    else joinDirectory(directory, result)
                }
                .distinct()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.e(TAG, "Failed to search directories", e)
            emptyList()
        }
    }

    private fun joinDirectory(parent: String, child: String): String =
        if (parent == "/") "/${child.trim('/')}" else "${parent.trimEnd('/')}/${child.trim('/')}"

    /** Create a directory inside the currently browsed path. */
    suspend fun createDirectory(parentDirectory: String, folderName: String): Result<String> {
        if (!isServerConnected()) return Result.failure(IllegalStateException("Server disconnected"))
        return try {
            Result.success(api.createDirectory(conn, parentDirectory, folderName))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.e(TAG, "Failed to create project directory", error)
            Result.failure(error)
        }
    }
}
