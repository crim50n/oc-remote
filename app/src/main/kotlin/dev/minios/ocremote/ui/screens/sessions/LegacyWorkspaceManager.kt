package dev.minios.ocremote.ui.screens.sessions

import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.WorkspaceInfo
import dev.minios.ocremote.data.api.apiFailureAvailability
import dev.minios.ocremote.data.repository.WorkspaceScope
import dev.minios.ocremote.domain.model.FeatureAvailability
import dev.minios.ocremote.domain.model.LegacyWorkspace
import dev.minios.ocremote.domain.model.Project
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.Json
import java.util.UUID

data class LegacyWorkspaceUiState(
    val visible: Boolean = false,
    val projects: List<Project> = emptyList(),
    val projectId: String? = null,
    val session: Session? = null,
    val sourceWorkspace: String = "",
    val adapters: List<LegacyWorkspace.Adapter> = emptyList(),
    val entries: List<WorkspaceInfo> = emptyList(),
    val statuses: Map<String, String> = emptyMap(),
    val creating: Boolean = false,
    val createId: String? = null,
    val loading: Boolean = false,
    val working: Boolean = false,
    val error: Boolean = false,
    val availability: FeatureAvailability? = null,
) {
    val project: Project? get() = projects.firstOrNull { it.id == projectId }
    val directory: String get() = project?.let { it.worktree.ifBlank { it.path } }.orEmpty()
}

class LegacyWorkspaceManager(private val scope: CoroutineScope, private val api: OpenCodeApi,
    private val conn: ServerConnection, private val connected: () -> Boolean, private val json: Json,
    workspaceStatuses: StateFlow<Map<WorkspaceScope, String>>, private val onSessionChanged: (Session) -> Unit,
) {
    private val _state = MutableStateFlow(LegacyWorkspaceUiState())
    val state = _state.asStateFlow()
    private var job: Job? = null
    private var generation = 0
    private var statusRevision = 0L
    private val statusRevisions = mutableMapOf<String, Long>()
    private var lastStatuses: Map<String, String> = emptyMap()

    init {
        scope.launch {
            workspaceStatuses.collect { scopes ->
                val current = scopes.entries.associate { it.key.workspaceId to it.value }
                val changes = current.filter { lastStatuses[it.key] != it.value }
                lastStatuses = current
                if (changes.isNotEmpty()) {
                    statusRevision++
                    changes.keys.forEach { statusRevisions[it] = statusRevision }
                    _state.update { state -> state.copy(statuses = state.statuses + changes.filterKeys { id -> state.entries.any { it.id == id } }) }
                }
            }
        }
    }
    fun open(session: Session? = null) {
        if (!connected()) return
        if (_state.value.working) { _state.update { it.copy(visible = true) }; return }
        generation++; job?.cancel()
        _state.value = LegacyWorkspaceUiState(visible = true, session = session)
        refresh()
    }
    fun close() { _state.update { it.copy(visible = false) } }
    fun selectProject(project: Project) {
        if (_state.value.working || _state.value.creating) return
        generation++; job?.cancel()
        _state.update { it.copy(projectId = project.id, sourceWorkspace = "", entries = emptyList(), statuses = emptyMap(), loading = false) }
        refresh()
    }
    fun setSourceWorkspace(value: String) {
        if (_state.value.working || _state.value.creating) return
        generation++; job?.cancel()
        _state.update { it.copy(sourceWorkspace = value, entries = emptyList(), statuses = emptyMap(), loading = false, error = false, availability = null) }
    }
    fun refresh(discover: Boolean = false) {
        val state = _state.value
        if (!connected() || state.working || state.loading) return
        val token = ++generation
        _state.update { it.copy(loading = true, error = false) }
        job = scope.launch {
            try {
                val projects = api.listProjects(conn).let { all -> state.session?.projectId?.takeIf { it.isNotBlank() }?.let { id -> all.filter { it.id == id } } ?: all }
                val project = projects.firstOrNull { it.id == state.projectId } ?: projects.firstOrNull()
                val directory = project?.let { it.worktree.ifBlank { it.path } }.orEmpty()
                require(directory.isNotBlank())
                val source = state.sourceWorkspace.trim().ifBlank { null }
                val adapters = api.workspaceAdapters(conn, directory, source)
                if (discover) api.syncWorkspaceInventory(conn, directory, source)
                val entries = api.listWorkspaces(conn, directory, source)
                check(entries.all { it.projectId == project!!.id }) { "Workspace project mismatch" }
                val beforeStatusRead = statusRevision
                val statuses = api.workspaceStatuses(conn, directory, source).associate { it.workspaceId to it.status }
                if (token == generation) _state.update { it.copy(projects = projects, projectId = project?.id, adapters = adapters,
                    entries = entries, statuses = statuses + lastStatuses.filterKeys { id -> (statusRevisions[id] ?: 0) > beforeStatusRead && entries.any { it.id == id } },
                    availability = FeatureAvailability.AVAILABLE, error = false) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (token == generation) failed(e) }
            finally { if (token == generation) _state.update { it.copy(loading = false) } }
        }
    }
    fun beginCreate() {
        if (_state.value.working || _state.value.loading || _state.value.availability?.allowsActions == false) return
        _state.update { it.copy(creating = true, createId = "wrk_${UUID.randomUUID().toString().replace("-", "")}", error = false) }
    }
    fun cancelCreate() { if (!_state.value.working) _state.update { it.copy(creating = false, error = false) } }
    fun create(type: String, branch: String, extra: String) {
        val state = _state.value
        val id = state.createId ?: return
        if (state.entries.any { it.id == id }) return
        val options = try { extra.takeIf { it.isNotBlank() }?.let { json.parseToJsonElement(it) } }
        catch (e: Exception) { failed(e); return }
        mutate {
            val created = api.createWorkspace(conn, state.directory, state.sourceWorkspace.trim().ifBlank { null }, id, type, branch.trim().ifBlank { null }, options)
            check(created.id == id && created.projectId == state.projectId) { "Created workspace scope mismatch" }
            _state.update { it.copy(creating = false, entries = (it.entries + created).distinctBy { entry -> entry.id }) }
        }
    }
    fun remove(workspace: WorkspaceInfo) {
        val state = _state.value
        if (workspace.projectId != state.projectId) return
        mutate { api.removeWorkspace(conn, state.directory, state.sourceWorkspace.trim().ifBlank { null }, workspace.id) }
    }
    fun warp(destination: WorkspaceInfo?, copyChanges: Boolean) {
        val state = _state.value
        val session = state.session ?: return
        if (destination != null && destination.projectId != session.projectId) return
        mutate {
            try { api.warpSession(conn, state.directory, state.sourceWorkspace.trim().ifBlank { null }, session.id, destination?.id, copyChanges) }
            finally {
                try {
                    val current = api.getSession(conn, session.id, state.directory)
                    onSessionChanged(current)
                    _state.update { it.copy(session = current) }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { Log.e("LegacyWorkspaces", "Unable to reconcile workspace session", java.io.IOException(e.javaClass.simpleName)) }
            }
        }
    }
    private fun mutate(operation: suspend () -> Unit) {
        if (!connected() || _state.value.working || _state.value.loading || _state.value.availability?.allowsActions == false) return
        generation++; job?.cancel()
        _state.update { it.copy(working = true, error = false) }
        job = scope.launch {
            try { operation() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { failed(e) }
            finally { _state.update { it.copy(working = false) }; if (!_state.value.error) refresh() }
        }
    }
    private fun failed(error: Exception) {
        Log.e("LegacyWorkspaces", "Workspace operation failed", java.io.IOException(error.javaClass.simpleName))
        _state.update { it.copy(error = true, availability = apiFailureAvailability(error) ?: it.availability) }
    }
}
