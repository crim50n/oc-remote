package dev.minios.ocremote.ui.screens.server

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.domain.model.ServerCredential
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import javax.inject.Inject

data class CredentialsUiState(
    val visible: Boolean = false,
    val busy: Boolean = false,
    val error: Boolean = false,
    val unsupported: Boolean = false,
    val availability: dev.minios.ocremote.domain.model.FeatureAvailability? = null,
    val entries: List<ServerCredential> = emptyList(),
    val editing: ServerCredential? = null,
    val label: String = "",
)

@HiltViewModel
class CredentialsViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val api: OpenCodeApi,
    private val connections: ServerConnectionStateRepository,
) : ViewModel() {
    private val serverId = savedStateHandle.get<String>("serverId").orEmpty()
    private val conn = ServerConnection.from(savedStateHandle.get<String>("serverUrl").orEmpty(),
        savedStateHandle.get<String>("username").orEmpty(), savedStateHandle.get<String>("password")?.ifEmpty { null })
    private val _state = MutableStateFlow(CredentialsUiState())
    val state = _state.asStateFlow()
    private var job: Job? = null
    private var generation = 0
    private fun connected() = serverId in connections.connectedServerIdsFor(conn).value

    init {
        viewModelScope.launch {
            api.catalogChanges.collect { changed -> if (changed == conn && _state.value.visible && connected()) refresh() }
        }
        viewModelScope.launch {
            connections.connectedServerIdsFor(conn).map { serverId in it }.distinctUntilChanged().collect { online ->
                if (!online) { generation++; job?.cancel(); _state.update { it.copy(busy = false) } }
                else if (_state.value.visible) refresh()
            }
        }
    }
    fun open() { _state.update { it.copy(visible = true) }; refresh() }
    fun close() { _state.update { it.copy(visible = false) } }
    fun edit(credential: ServerCredential?) {
        if (!_state.value.busy) _state.update { it.copy(editing = credential, label = credential?.label.orEmpty(), error = false) }
    }
    fun setLabel(value: String) { if (!_state.value.busy) _state.update { it.copy(label = value) } }
    fun refresh() = operation { }
    fun activate(credential: ServerCredential) = operation { api.activateCredential(conn, credential.id) }
    fun remove(credential: ServerCredential) = operation { api.removeCredential(conn, credential.id) }
    fun save() {
        val state = _state.value
        val credential = state.editing ?: return
        operation {
            api.renameCredential(conn, credential.id, state.label)
            _state.update { it.copy(editing = null) }
        }
    }
    private fun operation(block: suspend () -> Unit) {
        if (!connected() || _state.value.busy) return
        job?.cancel()
        val token = ++generation
        _state.update { it.copy(busy = true, error = false, unsupported = false) }
        job = viewModelScope.launch {
            try {
                block()
                val credentials = api.credentials(conn)
                if (token == generation) _state.update { state ->
                    val missing = state.editing?.let { entry -> credentials.none { it.id == entry.id } } == true
                    state.copy(entries = credentials, error = missing, availability = if (missing)
                        dev.minios.ocremote.domain.model.FeatureAvailability.RESOURCE_NOT_FOUND else dev.minios.ocremote.domain.model.FeatureAvailability.AVAILABLE)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                Log.e("Credentials", "Credential operation failed", java.io.IOException(e.javaClass.simpleName))
                if (token == generation) _state.update { it.copy(error = true, unsupported = e is UnsupportedOperationException,
                    availability = dev.minios.ocremote.data.api.apiFailureAvailability(e)) }
            } finally { if (token == generation) _state.update { it.copy(busy = false) } }
        }
    }
}
