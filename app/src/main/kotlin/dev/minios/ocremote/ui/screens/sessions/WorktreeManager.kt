package dev.minios.ocremote.ui.screens.sessions

import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocol
import dev.minios.ocremote.domain.model.Project
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.WorkspaceWorktree
import dev.minios.ocremote.domain.model.sameWorktreeDirectory
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class WorktreeRead { LOAD, REFRESH, DISCOVER, VERIFY_MOVE }

enum class WorktreeAction { CREATE, REMOVE, RESET, MOVE, SAVE_PROJECT, INITIALIZE }

data class WorktreeOperation(val action: WorktreeAction, val directory: String)

data class WorktreeOperationFailure(val operation: WorktreeOperation, val detail: String)

enum class WorktreeMoveOutcome { REQUESTED, CONFIRMED }

data class WorktreeUiState(
    val visible: Boolean = false,
    val projects: List<Project> = emptyList(),
    val projectId: String? = null,
    val worktrees: List<WorkspaceWorktree> = emptyList(),
    val read: WorktreeRead? = null,
    val catalogLoaded: Boolean = false,
    val entriesLoaded: Boolean = false,
    val readError: String? = null,
    val failedRead: WorktreeRead? = null,
    val operation: WorktreeOperation? = null,
    val operationFailure: WorktreeOperationFailure? = null,
    val completedOperation: WorktreeOperation? = null,
    val v2: Boolean = false,
    val movingSession: Session? = null,
    val moveOutcome: WorktreeMoveOutcome? = null,
    val moveCurrentDirectory: String? = null,
    val moveVerificationDirectory: String? = null,
    val canMove: Boolean = false,
    val includeArchived: Boolean = false,
    val projectEditRevision: Int = 0,
    val initializedProvider: String? = null,
    val identityResolutionPending: Boolean = false,
    // User selection owns the draft lifetime; automatic identity migration does not.
    val projectSelectionRevision: Int = 0,
    val previousProjectIdentity: String? = null,
    val operationDirectory: String? = null,
    val openRevision: Int = 0,
    val creationRevision: Int = 0,
    val createdDirectory: String? = null,
) {
    val project: Project? get() = projects.firstOrNull { it.id == projectId }
    val loading: Boolean get() = read != null
    val working: Boolean get() = operation != null
    val error: String? get() = readError ?: operationFailure?.detail
    val moveQueued: Boolean get() = moveOutcome == WorktreeMoveOutcome.REQUESTED

    internal val currentDirectory: String? get() = moveCurrentDirectory ?: movingSession?.directory

    internal fun isCurrentDirectory(directory: String): Boolean =
        currentDirectory?.takeIf(String::isNotBlank)?.let { sameWorktreeDirectory(directory, it) } == true

    internal val entries: List<WorkspaceWorktree>
        get() {
            val project = project ?: return emptyList()
            val root = project.worktree.ifBlank { project.path }
            val children = worktrees.filterNot { sameWorktreeDirectory(it.directory, root) }
            val created = children.firstOrNull { it.directory == createdDirectory }
            return listOfNotNull(root.takeIf(String::isNotBlank)?.let { WorkspaceWorktree(it) }, created) +
                children.filterNot { it == created }
        }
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
    private var restoredProject: WorktreeDraftScope? = null
    private val outstandingMoves = mutableMapOf<String, WorktreeUiState>()

    fun beginProjectEdit() {
        canonicalEditProject = _state.value.projectId.takeIf { canEditCanonical() }
    }

    /** Restore visibility without authorizing a target until its project catalog is read. */
    internal fun restoreManagementVisit(project: WorktreeDraftScope?, includeArchived: Boolean) {
        if (_state.value.openRevision != 0) return
        restoredProject = project
        _state.value = WorktreeUiState(visible = true, includeArchived = includeArchived, openRevision = 1)
    }

    fun open(session: Session? = null) {
        if (session != null && !connected()) return
        val previous = _state.value
        val previousMoveSource = previous.movingSession
        val sameContext = previousMoveSource?.id == session?.id
        if (!sameContext && (previous.working || previous.identityResolutionPending)) return
        if (previous.working) { _state.update { it.copy(visible = true) }; return }
        if (!previous.visible || !sameContext) canonicalEditProject = null
        if (previous.identityResolutionPending ||
            (session != null && previousMoveSource != null && previousMoveSource.id == session.id &&
                (previous.moveVerificationDirectory != null || previous.moveQueued &&
                    sameWorktreeDirectory(previousMoveSource.directory, session.directory)))
        ) {
            _state.update { it.copy(visible = true) }
            if (!previous.moveQueued && !previous.loading) refresh()
            return
        }
        if (session != null) {
            val pending = outstandingMoves[session.id]
            if (pending != null && (pending.moveVerificationDirectory != null ||
                    sameWorktreeDirectory(requireNotNull(pending.movingSession).directory, session.directory))) {
                loadJob?.cancel()
                _state.value = pending.copy(visible = true, movingSession = session, read = null,
                    openRevision = previous.openRevision + 1)
                if (!pending.moveQueued) refresh()
                return
            }
            outstandingMoves.remove(session.id)
        }
        loadJob?.cancel()
        restoredProject = null
        _state.value = WorktreeUiState(visible = true, movingSession = session, openRevision = previous.openRevision + 1)
        refresh()
    }

    fun close() { _state.update { it.copy(visible = false) } }

    internal fun onConnectionChanged(connected: Boolean) {
        if (!connected) {
            loadGeneration++
            loadJob?.cancel()
            _state.update { it.copy(read = null) }
        } else {
            val state = _state.value
            if (state.visible && !state.loading && !state.moveQueued) refresh()
        }
    }

    fun select(project: Project) {
        val state = _state.value
        if (state.working || state.moveOutcome != null || state.moveVerificationDirectory != null) return
        canonicalEditProject = null
        // Selecting a stale list entry must not discard an acknowledged init's unresolved identity.
        if (state.identityResolutionPending) { refresh(); return }
        loadJob?.cancel()
        _state.update { it.copy(projectId = project.id, worktrees = emptyList(), entriesLoaded = false,
            readError = null, failedRead = null, operationFailure = null, completedOperation = null, createdDirectory = null, initializedProvider = null,
            identityResolutionPending = false, previousProjectIdentity = null,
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

    fun retryRead() = refresh(discover = _state.value.failedRead == WorktreeRead.DISCOVER)

    fun refresh(discover: Boolean = false) {
        if (_state.value.working || !connected()) return
        val snapshot = _state.value
        val preferredProject = restoredProject
        loadJob?.cancel()
        val generation = ++loadGeneration
        val verifyDirectory = snapshot.moveVerificationDirectory
        val phase = when {
            verifyDirectory != null -> WorktreeRead.VERIFY_MOVE
            discover && snapshot.v2 && snapshot.project != null -> WorktreeRead.DISCOVER
            !snapshot.entriesLoaded -> WorktreeRead.LOAD
            else -> WorktreeRead.REFRESH
        }
        _state.update { it.copy(read = phase, readError = null, failedRead = null) }
        loadJob = scope.launch {
            var failedPhase = phase
            try {
                if (verifyDirectory != null) {
                    val moved = api.getSession(connection, requireNotNull(snapshot.movingSession).id, verifyDirectory)
                    if (generation == loadGeneration) confirmMove(moved, verifyDirectory)
                    return@launch
                }
                if (!snapshot.catalogLoaded) {
                    val v2 = api.serverProtocol(connection) == ServerProtocol.V2
                    val canMove = api.supportsSessionMove(connection)
                    val session = snapshot.movingSession
                    val projects = api.listProjects(connection, archived = v2 && (session != null || snapshot.includeArchived)).let { all ->
                        if (session?.projectId?.isNotBlank() == true) all.filter { it.id == session.projectId } else all
                    }
                    if (generation != loadGeneration) return@launch
                    val catalog = if (preferredProject != null && projects.count { it.id == preferredProject.projectId } > 1) {
                        projects.filterNot { it.id == preferredProject.projectId }
                    } else projects
                    val selected = preferredProject?.resolve(catalog)
                        ?: catalog.firstOrNull { it.id == session?.projectId } ?: catalog.firstOrNull()
                    restoredProject = null
                    _state.update { it.copy(v2 = v2, canMove = canMove, projects = catalog, projectId = selected?.id,
                        catalogLoaded = true, operationDirectory = selected?.worktree?.ifBlank { selected.path }) }
                    val entries = selected?.let { api.listWorktrees(connection, it) }.orEmpty()
                    if (generation == loadGeneration) _state.update { it.copy(worktrees = entries, entriesLoaded = true) }
                    return@launch
                }
                val initializedId = snapshot.initializedProvider?.let {
                    api.getProjectIdForDirectory(connection, requireNotNull(snapshot.operationDirectory))
                }
                val projects = api.listProjects(connection, archived = snapshot.includeArchived || snapshot.movingSession != null)
                    .let { all ->
                        val id = snapshot.movingSession?.projectId?.takeIf(String::isNotBlank)
                        if (id == null) all else all.filter { it.id == id }
                    }
                val project = if (initializedId != null) projects.firstOrNull { it.id == initializedId }
                    else projects.firstOrNull { it.id == snapshot.projectId } ?: projects.firstOrNull()
                if (generation != loadGeneration) return@launch
                // Keep the acknowledged init's directory until its new identity is readable.
                check(project != null || initializedId == null) { "Initialized OpenCode project is unavailable" }
                val rootChanged = snapshot.project?.let { previous ->
                    project == null || !sameWorktreeDirectory(previous.worktree.ifBlank { previous.path },
                        project.worktree.ifBlank { project.path })
                } ?: (project != null)
                val projectIdChanged = initializedId == null && project?.id != snapshot.projectId
                val selectionChanged = projectIdChanged || initializedId == null && rootChanged
                val clearEntries = selectionChanged || rootChanged || project?.id != snapshot.projectId
                _state.update { it.copy(projects = projects, projectId = project?.id,
                    worktrees = if (clearEntries) emptyList() else it.worktrees,
                    entriesLoaded = !clearEntries && it.entriesLoaded,
                    identityResolutionPending = false,
                    operationFailure = if (selectionChanged) null else it.operationFailure,
                    completedOperation = when {
                        it.moveOutcome != null -> it.completedOperation
                        selectionChanged -> null
                        snapshot.identityResolutionPending -> WorktreeOperation(WorktreeAction.INITIALIZE,
                            requireNotNull(snapshot.operationDirectory))
                        else -> it.completedOperation
                    },
                    createdDirectory = if (selectionChanged) null else it.createdDirectory,
                    projectSelectionRevision = it.projectSelectionRevision + if (selectionChanged) 1 else 0,
                    previousProjectIdentity = when {
                        selectionChanged -> null
                        snapshot.projectId != project?.id -> snapshot.projectId
                        else -> it.previousProjectIdentity
                    },
                    operationDirectory = if (initializedId != null) snapshot.operationDirectory
                        else project?.worktree?.ifBlank { project.path }) }
                if (!projectIdChanged && project != null && snapshot.project != null) onProjectUpdated(snapshot.project!!, project)
                if (discover && project != null) {
                    api.refreshWorktrees(connection, project)
                    failedPhase = WorktreeRead.REFRESH
                }
                val entries = project?.let { api.listWorktrees(connection, it) }.orEmpty()
                if (generation == loadGeneration) _state.update { it.copy(worktrees = entries, entriesLoaded = true) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (generation == loadGeneration) readFailed(e, failedPhase) }
            finally { if (generation == loadGeneration) _state.update { it.copy(read = null) } }
        }
    }

    fun create(name: String, branch: String = "", from: String = "", parent: String = "") =
        mutate(WorktreeAction.CREATE, parent.trim().takeIf(String::isNotEmpty)) { project, operation ->
            val created = api.createWorktree(connection, project, name, branch, from, parent)
            _state.update { it.copy(
                worktrees = (listOf(created) + it.worktrees).distinctBy(WorkspaceWorktree::directory),
                creationRevision = it.creationRevision + 1,
                createdDirectory = created.directory,
                completedOperation = operation.copy(directory = created.directory),
            ) }
        }

    fun updateProject(name: String, icon: String, color: String, start: String, canonical: String? = null) =
        mutate(WorktreeAction.SAVE_PROJECT) { project, operation ->
            if (canonical != null && canonical != project.worktree &&
                canonicalEditProject != project.id && !canEditCanonical()) return@mutate
            val patch = dev.minios.ocremote.data.api.projectMetadataPatch(project, name, icon, color, start,
                canonical ?: project.worktree)
            if (patch.isNotEmpty()) {
                val updated = api.updateProjectMetadata(connection, project, patch)
                // Publish the acknowledged response before dependent reads, which may themselves fail.
                _state.update { it.copy(projects = it.projects.map { item -> if (item.id == project.id) updated else item },
                    projectId = updated.id, projectEditRevision = it.projectEditRevision + 1,
                    completedOperation = operation,
                    previousProjectIdentity = if (project.id != updated.id) project.id else it.previousProjectIdentity,
                    operationDirectory = if (it.initializedProvider == null) updated.worktree.ifBlank { updated.path }
                        else it.operationDirectory,
                    worktrees = if (updated.worktree != project.worktree) emptyList() else it.worktrees,
                    entriesLoaded = updated.worktree == project.worktree && it.entriesLoaded) }
                onProjectUpdated(project, updated)
                readAfterMutation {
                    val entries = api.listWorktrees(connection, updated)
                    _state.update { it.copy(worktrees = entries, entriesLoaded = true) }
                }
            } else {
                _state.update { it.copy(completedOperation = operation) }
            }
        }

    fun initializeGit() = initializeVcs()

    fun initializeVcs(provider: String = "git") = mutate(WorktreeAction.INITIALIZE) { project, operation ->
        if (_state.value.initializedProvider != null) return@mutate
        val directory = _state.value.operationDirectory ?: project.worktree.ifBlank { project.path }
        api.initializeProjectGit(connection, directory, provider)
        _state.update { it.copy(initializedProvider = provider, identityResolutionPending = true,
            operationDirectory = directory, worktrees = emptyList(), entriesLoaded = false) }
        readAfterMutation {
            val projectId = api.getProjectIdForDirectory(connection, directory)
            val projects = api.listProjects(connection, archived = _state.value.includeArchived)
            val selected = projects.firstOrNull { it.id == projectId }
                ?: error("Initialized OpenCode project is unavailable")
            _state.update { it.copy(projects = projects, projectId = selected.id, identityResolutionPending = false,
                previousProjectIdentity = if (project.id != selected.id) project.id else it.previousProjectIdentity,
                completedOperation = operation) }
            onProjectUpdated(project, selected)
            val entries = api.listWorktrees(connection, selected)
            _state.update { it.copy(worktrees = entries, entriesLoaded = true) }
        }
    }
    fun reset(entry: WorkspaceWorktree) {
        if (_state.value.v2) return
        mutate(WorktreeAction.RESET, entry.directory) { project, operation ->
            api.resetWorktree(connection, project, entry.directory)
            _state.update { it.copy(completedOperation = operation) }
        }
    }

    fun remove(entry: WorkspaceWorktree) = mutate(WorktreeAction.REMOVE, entry.directory) { project, operation ->
        api.removeWorktree(connection, project, entry.directory)
        _state.update { it.copy(
            worktrees = it.worktrees.filterNot { item -> sameWorktreeDirectory(item.directory, entry.directory) },
            createdDirectory = it.createdDirectory?.takeUnless { path -> sameWorktreeDirectory(path, entry.directory) },
            completedOperation = operation,
        ) }
    }

    fun move(directory: String, moveChanges: Boolean = false) {
        val state = _state.value
        val session = state.movingSession ?: return
        if (!state.canMove || state.moveOutcome != null || state.moveVerificationDirectory != null ||
            state.isCurrentDirectory(directory)
        ) return
        mutate(WorktreeAction.MOVE, directory) { _, operation ->
            try {
                api.moveSession(connection, session.id, directory, moveChanges)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                // V1 can publish the move before failing to reset source files. Always reconcile
                // location after an uncertain result instead of assuming the operation was atomic.
                if (!state.v2) try {
                    val actual = api.getSession(connection, session.id, session.directory)
                    onMoved(actual)
                    _state.update { it.copy(moveCurrentDirectory = actual.directory) }
                }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (reconcileError: Exception) { Log.e("WorktreeManager", "Unable to reconcile failed session move", reconcileError) }
                throw e
            }
            if (!state.v2) {
                _state.update { it.copy(moveVerificationDirectory = directory) }
                rememberOutstandingMove(session.id)
                readAfterMutation {
                    confirmMove(api.getSession(connection, session.id, directory), directory)
                }
            } else {
                _state.update { it.copy(moveOutcome = WorktreeMoveOutcome.REQUESTED, completedOperation = operation) }
                rememberOutstandingMove(session.id)
            }
        }
    }

    private fun confirmMove(moved: Session, directory: String) {
        check(sameWorktreeDirectory(moved.directory, directory)) { "Server did not move the session" }
        outstandingMoves.remove(moved.id)
        onMoved(moved)
        _state.update { it.copy(moveVerificationDirectory = null, moveCurrentDirectory = moved.directory,
            moveOutcome = WorktreeMoveOutcome.CONFIRMED, completedOperation = WorktreeOperation(WorktreeAction.MOVE, directory)) }
    }

    private fun rememberOutstandingMove(sessionId: String) {
        outstandingMoves[sessionId] = _state.value.copy(read = null, operation = null)
    }

    private fun mutate(action: WorktreeAction, directory: String? = null, block: suspend (Project, WorktreeOperation) -> Unit) {
        val state = _state.value
        val project = state.project ?: return
        if (state.working || state.loading || state.identityResolutionPending || !connected()) return
        val operation = WorktreeOperation(action, directory ?: state.operationDirectory ?: project.worktree.ifBlank { project.path })
        _state.update { it.copy(operation = operation, operationFailure = null, completedOperation = null) }
        scope.launch {
            try { block(project, operation) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                Log.e("WorktreeManager", "Worktree operation failed", e)
                _state.update { it.copy(operationFailure = WorktreeOperationFailure(operation, errorDetail(e))) }
            }
            finally { _state.update { it.copy(operation = null) } }
        }
    }

    private suspend fun readAfterMutation(block: suspend () -> Unit) {
        try {
            block()
            _state.update { it.copy(readError = null, failedRead = null) }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { readFailed(e, WorktreeRead.REFRESH) }
    }

    private fun readFailed(error: Exception, phase: WorktreeRead) {
        Log.e("WorktreeManager", "Worktree read failed", error)
        _state.update { it.copy(readError = errorDetail(error), failedRead = phase) }
    }

    private fun errorDetail(error: Exception) = error.message ?: error.javaClass.simpleName
}
