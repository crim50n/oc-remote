package dev.minios.ocremote.ui.screens.server

import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocol
import dev.minios.ocremote.data.api.ServerProtocolRegistry
import dev.minios.ocremote.domain.model.ServerSkill
import dev.minios.ocremote.domain.model.ServerPlugin
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

enum class ExtensionCatalog { SKILLS, PLUGINS }
data class ServerExtensionsUiState(
    val visible: Boolean = false, val catalog: ExtensionCatalog = ExtensionCatalog.SKILLS,
    val directory: String = "", val session: Session? = null, val v2: Boolean = false,
    val loading: Boolean = false, val working: Boolean = false, val error: Boolean = false,
    val loaded: Boolean = false,
    val unsupported: Boolean = false, val activationRequested: Boolean = false,
    val skills: List<ServerSkill> = emptyList(), val plugins: List<ServerPlugin> = emptyList(),
    val selectedSkill: ServerSkill? = null,
)

class ServerExtensionsController(private val scope: CoroutineScope, private val api: OpenCodeApi,
    private val conn: ServerConnection, private val connected: () -> Boolean,
    private val sessions: StateFlow<List<Session>>? = null,
    private val knownProtocol: () -> ServerProtocol? = { ServerProtocolRegistry.knownProtocol(conn) },
    private val configurationRevision: () -> Long = { 0L },
    private val connectionRevision: () -> Long = { 0L },
) {
    private val _state = MutableStateFlow(ServerExtensionsUiState())
    val state = _state.asStateFlow()
    private var loadJob: Job? = null
    private var generation = 0
    private data class RequestScope(val generation: Int, val configuration: Long, val connection: Long)
    private fun requestScope() = RequestScope(generation, configurationRevision(), connectionRevision())
    private fun current(request: RequestScope) = connected() && request == requestScope()

    init { sessions?.let { source -> scope.launch { source.collect { reconcileContext() } } } }
    private fun reconcileContext() {
        val previous = _state.value.session ?: return
        val current = sessions?.value?.firstOrNull { it.id == previous.id } ?: return
        if (current.directory == previous.directory && current.workspaceId == previous.workspaceId) return
        generation++; loadJob?.cancel()
        _state.update { it.copy(session = current, directory = current.directory, skills = emptyList(), plugins = emptyList(),
            selectedSkill = null, activationRequested = false, loaded = false, loading = false, working = false) }
        if (_state.value.visible) refresh()
    }

    fun open(session: Session? = null) {
        if (_state.value.working) { _state.update { it.copy(visible = true) }; return }
        generation++; loadJob?.cancel()
        _state.value = ServerExtensionsUiState(visible = true, session = session,
            directory = session?.directory ?: _state.value.directory, v2 = knownProtocol() == ServerProtocol.V2)
        refresh()
    }
    fun close() { generation++; loadJob?.cancel(); _state.update { it.copy(visible = false, loading = false, working = false) } }
    fun environmentChanged() {
        generation++
        loadJob?.cancel()
        val v2 = knownProtocol() == ServerProtocol.V2
        _state.update { it.copy(v2 = v2, catalog = if (v2) it.catalog else ExtensionCatalog.SKILLS,
            loading = false, working = false, loaded = false, skills = emptyList(), plugins = emptyList(),
            selectedSkill = null, activationRequested = false) }
        if (_state.value.visible && connected()) refresh()
    }
    fun connectionChanged(available: Boolean) {
        val v2 = knownProtocol() == ServerProtocol.V2
        _state.update { it.copy(v2 = v2, catalog = if (v2) it.catalog else ExtensionCatalog.SKILLS) }
        if (!available) { generation++; loadJob?.cancel(); _state.update { it.copy(loading = false, working = false) } }
        else if (_state.value.visible && !_state.value.loading && !_state.value.working) refresh()
    }
    fun select(skill: ServerSkill?) { if (!_state.value.working) _state.update { it.copy(selectedSkill = skill, activationRequested = false) } }
    fun setDirectory(value: String) {
        if (_state.value.working || _state.value.session != null) return
        generation++; loadJob?.cancel()
        _state.value = ServerExtensionsUiState(visible = true, directory = value, catalog = _state.value.catalog, v2 = _state.value.v2)
    }
    fun setCatalog(value: ExtensionCatalog) {
        if (_state.value.working || (value == ExtensionCatalog.PLUGINS && !_state.value.v2)) return
        _state.update { it.copy(catalog = value, selectedSkill = null, activationRequested = false, loaded = false) }
        refresh()
    }
    fun refresh() {
        reconcileContext()
        if (!connected() || _state.value.working) return
        loadJob?.cancel()
        generation++
        val request = requestScope()
        val state = _state.value
        val directory = state.directory.trim().ifEmpty { null }
        _state.update { it.copy(loading = true, error = false, unsupported = false) }
        loadJob = scope.launch {
            try {
                val v2 = api.serverProtocol(conn) == ServerProtocol.V2
                currentCoroutineContext().ensureActive()
                if (!current(request)) return@launch
                val catalog = if (v2) state.catalog else ExtensionCatalog.SKILLS
                _state.update { it.copy(v2 = v2, catalog = catalog) }
                val skills = if (catalog == ExtensionCatalog.SKILLS) api.skills(conn, directory, state.session?.workspaceId) else state.skills
                val plugins = if (catalog == ExtensionCatalog.PLUGINS) api.plugins(conn, directory) else emptyList()
                currentCoroutineContext().ensureActive()
                if (current(request)) _state.update { current -> current.copy(skills = skills, plugins = plugins, loaded = true,
                    selectedSkill = current.selectedSkill?.let { selected -> skills.firstOrNull {
                        if (selected.id != null) it.id == selected.id else it.name == selected.name && it.sourcePath == selected.sourcePath
                    } }) }
            } catch (e: CancellationException) { throw e }
            catch (_: UnsupportedOperationException) { if (current(request)) _state.update { it.copy(unsupported = true) } }
            catch (e: Exception) { if (current(request)) failed(e) }
            finally { if (current(request)) _state.update { it.copy(loading = false) } }
        }
    }
    fun activate() {
        reconcileContext()
        val state = _state.value
        val session = state.session ?: return
        val id = state.selectedSkill?.id?.takeIf(String::isNotBlank) ?: return
        if (!state.v2 || state.activationRequested) return
        mutate { current ->
            api.activateSkill(conn, session.id, id)
            currentCoroutineContext().ensureActive()
            if (current()) _state.update { it.copy(activationRequested = true) }
        }
    }
    fun checkUpdates() {
        if (!_state.value.v2) return
        mutate { current ->
            val plugins = api.checkPlugins(conn, _state.value.directory.trim().ifEmpty { null })
            currentCoroutineContext().ensureActive()
            if (current()) _state.update { it.copy(plugins = plugins) }
        }
    }
    fun update(plugin: ServerPlugin) {
        reconcileContext()
        if (!_state.value.v2 || _state.value.plugins.none { it.id == plugin.id }) return
        if (plugin.source.type != "package" || plugin.source.updating) return
        val target = plugin.source.target ?: return
        mutate { current ->
            val directory = _state.value.directory.trim().ifEmpty { null }
            api.updatePlugin(conn, target, directory)
            currentCoroutineContext().ensureActive()
            if (!current()) return@mutate
            val plugins = api.plugins(conn, directory)
            currentCoroutineContext().ensureActive()
            if (current()) _state.update { it.copy(plugins = plugins) }
        }
    }
    private fun mutate(block: suspend (current: () -> Boolean) -> Unit) {
        if (!connected() || _state.value.working || _state.value.loading) return
        generation++
        val request = requestScope()
        _state.update { it.copy(working = true, error = false) }
        loadJob = scope.launch {
            try { block { current(request) } }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (current(request)) failed(e) }
            finally { if (current(request)) _state.update { it.copy(working = false) } }
        }
    }
    private fun failed(error: Exception) {
        Log.e("ServerExtensions", "Extension operation failed", error)
        _state.update { it.copy(error = true) }
    }
}
