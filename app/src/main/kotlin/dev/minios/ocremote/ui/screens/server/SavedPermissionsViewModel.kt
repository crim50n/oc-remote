package dev.minios.ocremote.ui.screens.server

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.OpenCodeHttpException
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocol
import dev.minios.ocremote.data.api.ServerProtocolRegistry
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.data.repository.observeAdditionalApiFeatures
import dev.minios.ocremote.data.repository.additionalApiFeatureAllowed
import dev.minios.ocremote.data.repository.AdditionalApiFeature
import dev.minios.ocremote.domain.model.SavedPermission
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import dev.minios.ocremote.domain.model.ServerConfig

data class SavedPermissionsUiState(
    val visible: Boolean = false, val projectId: String = "", val loading: Boolean = false,
    val loaded: Boolean = false, val working: Boolean = false, val unsupported: Boolean = false,
    val error: Boolean = false, val conflict: Boolean = false,
    val permissions: List<SavedPermission> = emptyList(), val editing: SavedPermission? = null,
    val draftAction: String = "", val draftResource: String = "",
)

@HiltViewModel(assistedFactory = SavedPermissionsViewModel.Factory::class)
class SavedPermissionsViewModel @AssistedInject constructor(
    @Assisted server: ServerConfig, private val api: OpenCodeApi,
    private val connections: ServerConnectionStateRepository,
    settingsRepository: dev.minios.ocremote.data.repository.SettingsRepository,
) : ViewModel() {
    @AssistedFactory
    interface Factory {
        fun create(server: ServerConfig): SavedPermissionsViewModel
    }

    private val serverId = server.id
    private val conn = ServerConnection.from(server.url, server.username, server.password)
    private val _state = MutableStateFlow(SavedPermissionsUiState())
    val state = _state.asStateFlow()
    val additionalApiFeatures = settingsRepository.observeAdditionalApiFeatures(viewModelScope)
    private fun canOpen() = additionalApiFeatureAllowed(additionalApiFeatures.value,
        ServerProtocolRegistry.knownProtocol(conn), AdditionalApiFeature.SAVED_PERMISSIONS)
    private var loadJob: Job? = null
    private var generation = 0
    private fun snapshot() = connections.connectionSnapshot(serverId, conn)
    private fun connected() = snapshot().connected && ServerProtocolRegistry.knownProtocol(conn) == ServerProtocol.V2

    init {
        viewModelScope.launch {
            combine(connections.connectionChanges, ServerProtocolRegistry.confirmedProtocols) { _, protocols ->
                snapshot() to protocols[conn]
            }.distinctUntilChanged().collect {
                generation++
                loadJob?.cancel()
                _state.update { it.copy(loading = false, working = false) }
                if (connected() && _state.value.visible) refresh()
            }
        }
    }

    fun open() {
        if (!_state.value.visible && !canOpen()) return
        _state.update { it.copy(visible = true) }; refresh()
    }
    fun close() { generation++; loadJob?.cancel(); _state.update { it.copy(visible = false, loading = false, working = false) } }
    fun edit(permission: SavedPermission?) {
        if (_state.value.working) return
        _state.update { current ->
            if (permission != null && current.editing?.id == permission.id && current.editing.projectId == permission.projectId) {
                current.copy(error = false, conflict = false)
            } else current.copy(editing = permission, draftAction = permission?.action.orEmpty(),
                draftResource = permission?.resource.orEmpty(), error = false, conflict = false)
        }
    }
    fun setDraftAction(value: String) {
        if (!_state.value.working && _state.value.editing != null) _state.update { it.copy(draftAction = value) }
    }
    fun setDraftResource(value: String) {
        if (!_state.value.working && _state.value.editing != null) _state.update { it.copy(draftResource = value) }
    }

    fun setProject(value: String) {
        if (!_state.value.visible || _state.value.working) return
        generation++; loadJob?.cancel()
        _state.value = SavedPermissionsUiState(visible = true, projectId = value)
    }

    fun refresh() {
        if (!_state.value.visible || !connected() || _state.value.working) return
        loadJob?.cancel()
        val request = ++generation
        val context = snapshot()
        fun current() = request == generation && connected() && context == snapshot()
        val projectId = _state.value.projectId.trim().ifEmpty { null }
        _state.update { it.copy(loading = true, error = false, conflict = false) }
        loadJob = viewModelScope.launch {
            try {
                val permissions = api.savedPermissions(conn, projectId)
                currentCoroutineContext().ensureActive()
                if (current()) _state.update { it.copy(permissions = permissions, loaded = true, unsupported = false) }
            } catch (e: CancellationException) { throw e }
            catch (_: UnsupportedOperationException) {
                if (current()) _state.update { it.copy(unsupported = true, permissions = emptyList()) }
            } catch (e: Exception) {
                Log.e("SavedPermissions", "Failed to load saved permissions", e)
                if (current()) _state.update { it.copy(error = true) }
            } finally { if (current()) _state.update { it.copy(loading = false) } }
        }
    }

    fun save(action: String, resource: String) {
        val permission = _state.value.editing ?: return
        mutate { current ->
            val updated = api.updateSavedPermission(conn, permission.id, action, resource)
            currentCoroutineContext().ensureActive()
            if (current()) _state.update { it.copy(permissions = it.permissions.map { old -> if (old.id == updated.id) updated else old },
                editing = null, draftAction = "", draftResource = "") }
        }
    }

    fun remove(permission: SavedPermission) = mutate { current ->
        api.removeSavedPermission(conn, permission.id)
        currentCoroutineContext().ensureActive()
        if (current()) _state.update { it.copy(permissions = it.permissions.filterNot { old -> old.id == permission.id }) }
    }

    private fun mutate(block: suspend (current: () -> Boolean) -> Unit) {
        if (!_state.value.visible || !connected() || _state.value.working || _state.value.loading) return
        loadJob?.cancel()
        val request = ++generation
        val context = snapshot()
        fun current() = request == generation && connected() && context == snapshot()
        _state.update { it.copy(working = true, error = false, conflict = false) }
        loadJob = viewModelScope.launch {
            try { block(::current) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                Log.e("SavedPermissions", "Failed to update saved permission", e)
                if (current()) _state.update { it.copy(error = true, conflict = e is OpenCodeHttpException && e.statusCode == 409) }
            } finally { if (current()) _state.update { it.copy(working = false) } }
        }
    }
}
