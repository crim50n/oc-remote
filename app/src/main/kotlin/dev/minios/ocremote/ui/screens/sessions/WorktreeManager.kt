package dev.minios.ocremote.ui.screens.sessions

import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.domain.model.Project
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.WorkspaceWorktree
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class WorktreeUiState(
    val visible: Boolean = false,
    val projects: List<Project> = emptyList(),
    val projectId: String? = null,
    val worktrees: List<WorkspaceWorktree> = emptyList(),
    val loading: Boolean = false,
    val working: Boolean = false,
    val error: String? = null,
    val v2: Boolean = false,
    val movingSession: Session? = null,
    val moveQueued: Boolean = false,
    val canMove: Boolean = false,
    val includeArchived: Boolean = false,
    val projectEditRevision: Int = 0,
    val initializedProvider: String? = null,
    val identityResolutionPending: Boolean = false,
    // User selection owns the draft lifetime; automatic identity migration does not.
    val projectSelectionRevision: Int = 0,
    val operationDirectory: String? = null,
) {
    val project: Project? get() = projects.firstOrNull { it.id == projectId }
}

class WorktreeManager(private val scope: CoroutineScope, private val api: OpenCodeApi, private val connection: ServerConnection,
    private val connected: () -> Boolean,
    private val onProjectUpdated: (Project, Project) -> Unit = { _, _ -> },
    private val canEditCanonical: () -> Boolean = { false },
    private val onMoved: (Session) -> Unit = {},
) {
    private val _state = MutableStateFlow(WorktreeUiState())
    val state = _state.asStateFlow()
    private var loadJob: Job? = null
    private var loadGeneration = 0
    private var canonicalEditProject: String? = null

    fun beginProjectEdit() {
        canonicalEditProject = _state.value.projectId.takeIf { canEditCanonical() }
    }

    fun open(session: Session? = null) {
        if (!connected()) return
        canonicalEditProject = null
        if (_state.value.working) { _state.update { it.copy(visible = true) }; return }
        if (_state.value.identityResolutionPending) {
            _state.update { it.copy(visible = true) }
            refresh()
            return
        }
        loadJob?.cancel()
        val generation = ++loadGeneration
        _state.value = WorktreeUiState(visible = true, loading = true, movingSession = session)
        loadJob = scope.launch {
            try {
                val v2 = api.serverProtocol(connection) == dev.minios.ocremote.data.api.ServerProtocol.V2
                val canMove = api.supportsSessionMove(connection)
                val projects = api.listProjects(connection, archived = v2 && session != null).let { all ->
                    if (session?.projectId?.isNotBlank() == true) all.filter { it.id == session.projectId } else all
                }
                val selected = projects.firstOrNull { it.id == session?.projectId } ?: projects.firstOrNull()
                if (generation != loadGeneration) return@launch
                _state.update { it.copy(v2 = v2, canMove = canMove, projects = projects, projectId = selected?.id,
                    operationDirectory = selected?.worktree?.ifBlank { selected.path }) }
                val entries = selected?.let { api.listWorktrees(connection, it) }.orEmpty()
                if (generation == loadGeneration) _state.update { it.copy(worktrees = entries) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (generation == loadGeneration) failed(e) }
            finally { if (generation == loadGeneration) _state.update { it.copy(loading = false) } }
        }
    }

    fun close() { _state.update { it.copy(visible = false) } }

    fun select(project: Project) {
        if (_state.value.working) return
        canonicalEditProject = null
        // Selecting a stale list entry must not discard an acknowledged init's unresolved identity.
        if (_state.value.identityResolutionPending) { refresh(); return }
        loadJob?.cancel()
        _state.update { it.copy(projectId = project.id, worktrees = emptyList(), error = null, initializedProvider = null,
            identityResolutionPending = false,
            projectSelectionRevision = it.projectSelectionRevision + 1,
            operationDirectory = project.worktree.ifBlank { project.path }) }
        refresh()
    }

    fun includeArchived(include: Boolean) {
        val state = _state.value
        if (!state.v2 || state.working || state.loading || state.movingSession != null || !connected()) return
        _state.update { it.copy(includeArchived = include) }
        refresh()
    }

    fun refresh(discover: Boolean = false) {
        if (_state.value.working || !connected()) return
        val snapshot = _state.value
        loadJob?.cancel()
        val generation = ++loadGeneration
        _state.update { it.copy(loading = true, error = null) }
        loadJob = scope.launch {
            try {
                val initializedId = snapshot.initializedProvider?.let {
                    api.getProjectIdForDirectory(connection, requireNotNull(snapshot.operationDirectory))
                }
                val projects = api.listProjects(connection, archived = snapshot.includeArchived || snapshot.movingSession != null)
                    .let { all -> snapshot.movingSession?.let { session -> all.filter { it.id == session.projectId } } ?: all }
                val project = if (initializedId != null) projects.firstOrNull { it.id == initializedId }
                    else projects.firstOrNull { it.id == snapshot.projectId } ?: projects.firstOrNull()
                if (generation != loadGeneration) return@launch
                // Keep the acknowledged init's directory until its new identity is readable.
                check(project != null || initializedId == null) { "Initialized OpenCode project is unavailable" }
                val selectionChanged = initializedId == null && project?.id != snapshot.projectId
                _state.update { it.copy(projects = projects, projectId = project?.id, worktrees = emptyList(),
                    identityResolutionPending = false,
                    projectSelectionRevision = it.projectSelectionRevision + if (selectionChanged) 1 else 0,
                    operationDirectory = if (initializedId != null) snapshot.operationDirectory
                        else project?.worktree?.ifBlank { project.path }) }
                if (!selectionChanged && project != null && snapshot.project != null) onProjectUpdated(snapshot.project!!, project)
                if (discover && project != null) api.refreshWorktrees(connection, project)
                val entries = project?.let { api.listWorktrees(connection, it) }.orEmpty()
                if (generation == loadGeneration) _state.update { it.copy(worktrees = entries) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (generation == loadGeneration) failed(e) }
            finally { if (generation == loadGeneration) _state.update { it.copy(loading = false) } }
        }
    }

    fun create(name: String, branch: String = "", from: String = "", parent: String = "") = mutate { project ->
        val created = api.createWorktree(connection, project, name, branch, from, parent)
        _state.update { it.copy(worktrees = (it.worktrees + created).distinctBy(WorkspaceWorktree::directory)) }
    }

    fun updateProject(name: String, icon: String, color: String, start: String, canonical: String? = null) = mutate { project ->
        if (canonical != null && canonical != project.worktree &&
            canonicalEditProject != project.id && !canEditCanonical()) return@mutate
        val patch = dev.minios.ocremote.data.api.projectMetadataPatch(project, name, icon, color, start,
            canonical ?: project.worktree)
        if (patch.isNotEmpty()) {
            val updated = api.updateProjectMetadata(connection, project, patch)
            // Publish the acknowledged response before dependent reads, which may themselves fail.
            _state.update { it.copy(projects = it.projects.map { item -> if (item.id == project.id) updated else item },
                projectId = updated.id, projectEditRevision = it.projectEditRevision + 1,
                operationDirectory = if (it.initializedProvider == null) updated.worktree.ifBlank { updated.path }
                    else it.operationDirectory,
                worktrees = if (updated.worktree != project.worktree) emptyList() else it.worktrees) }
            onProjectUpdated(project, updated)
            val entries = api.listWorktrees(connection, updated)
            _state.update { it.copy(worktrees = entries) }
        }
    }

    fun initializeGit() = initializeVcs()

    fun initializeVcs(provider: String = "git") = mutate { project ->
        if (_state.value.initializedProvider != null) return@mutate
        val directory = _state.value.operationDirectory ?: project.worktree.ifBlank { project.path }
        api.initializeProjectGit(connection, directory, provider)
        _state.update { it.copy(initializedProvider = provider, identityResolutionPending = true,
            operationDirectory = directory, worktrees = emptyList()) }
        val projectId = api.getProjectIdForDirectory(connection, directory)
        val projects = api.listProjects(connection, archived = _state.value.includeArchived)
        val selected = projects.firstOrNull { it.id == projectId }
            ?: error("Initialized OpenCode project is unavailable")
        _state.update { it.copy(projects = projects, projectId = selected.id, identityResolutionPending = false) }
        onProjectUpdated(project, selected)
        val entries = api.listWorktrees(connection, selected)
        _state.update { it.copy(worktrees = entries) }
    }
    fun reset(entry: WorkspaceWorktree) {
        if (_state.value.v2) return
        mutate { project -> api.resetWorktree(connection, project, entry.directory) }
    }

    fun remove(entry: WorkspaceWorktree) = mutate { project ->
        api.removeWorktree(connection, project, entry.directory)
        _state.update { it.copy(worktrees = it.worktrees.filterNot { item -> item.directory == entry.directory }) }
    }

    fun move(directory: String, moveChanges: Boolean = false) {
        val state = _state.value
        val session = state.movingSession ?: return
        if (!state.canMove || state.moveQueued) return
        mutate {
            try {
                api.moveSession(connection, session.id, directory, moveChanges)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                // V1 can publish the move before failing to reset source files. Always reconcile
                // location after an uncertain result instead of assuming the operation was atomic.
                if (!state.v2) try { onMoved(api.getSession(connection, session.id, session.directory)) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (reconcileError: Exception) { Log.e("WorktreeManager", "Unable to reconcile failed session move", reconcileError) }
                throw e
            }
            if (!state.v2) {
                val moved = api.getSession(connection, session.id, directory)
                check(dev.minios.ocremote.domain.model.sameWorktreeDirectory(moved.directory, directory)) { "Server did not move the session" }
                onMoved(moved)
            }
            // V2 HTTP 204 acknowledges queueing; V1's location was confirmed by GET above.
            _state.update { it.copy(moveQueued = true) }
        }
    }

    private fun mutate(block: suspend (Project) -> Unit) {
        val state = _state.value
        val project = state.project ?: return
        if (state.working || state.loading || state.identityResolutionPending || !connected()) return
        _state.update { it.copy(working = true, error = null) }
        scope.launch {
            try { block(project) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { failed(e) }
            finally { _state.update { it.copy(working = false) } }
        }
    }

    private fun failed(error: Exception) {
        Log.e("WorktreeManager", "Worktree operation failed", error)
        _state.update { it.copy(error = error.message ?: "Worktree operation failed") }
    }
}
