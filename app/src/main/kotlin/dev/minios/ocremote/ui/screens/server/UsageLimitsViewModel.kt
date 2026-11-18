package dev.minios.ocremote.ui.screens.server

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.domain.model.UsageLimits
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import javax.inject.Inject

data class UsageLimitsUiState(
    val visible: Boolean = false,
    val directory: String = "",
    val loading: Boolean = false,
    val loaded: Boolean = false,
    val unsupported: Boolean = false,
    val error: Boolean = false,
    val info: UsageLimits? = null,
)

@HiltViewModel
class UsageLimitsViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val api: OpenCodeApi,
    private val connections: ServerConnectionStateRepository,
) : ViewModel() {
    private val serverId = savedStateHandle.get<String>("serverId").orEmpty()
    private val conn = ServerConnection.from(savedStateHandle.get<String>("serverUrl").orEmpty(),
        savedStateHandle.get<String>("username").orEmpty(), savedStateHandle.get<String>("password")?.ifEmpty { null })
    private val _state = MutableStateFlow(UsageLimitsUiState())
    val state = _state.asStateFlow()
    private var job: Job? = null
    private var generation = 0

    init {
        viewModelScope.launch {
            connections.connectedServerIdsFor(conn).map { serverId in it }.distinctUntilChanged().collect { connected ->
                if (connected && _state.value.visible) refresh()
                else if (!connected) { generation++; job?.cancel(); _state.update { it.copy(loading = false) } }
            }
        }
    }

    fun open() { _state.update { it.copy(visible = true) }; refresh() }
    fun close() { generation++; job?.cancel(); _state.update { it.copy(visible = false, loading = false) } }

    fun setDirectory(directory: String) {
        generation++
        job?.cancel()
        _state.value = UsageLimitsUiState(visible = true, directory = directory)
    }

    fun refresh() {
        if (serverId !in connections.connectedServerIdsFor(conn).value) return
        job?.cancel()
        val request = ++generation
        val directory = _state.value.directory.trim().ifEmpty { null }
        _state.update { it.copy(loading = true, error = false, unsupported = false) }
        job = viewModelScope.launch {
            try {
                val info = api.usageLimits(conn, directory)
                if (request == generation) _state.update { it.copy(info = info, loaded = true) }
            } catch (e: CancellationException) { throw e }
            catch (e: UnsupportedOperationException) {
                if (request == generation) _state.update { it.copy(unsupported = true, info = null, loaded = false) }
            } catch (e: Exception) {
                Log.e("UsageLimits", "Failed to load usage limits", e)
                if (request == generation) _state.update { it.copy(error = true) }
            } finally {
                if (request == generation) _state.update { it.copy(loading = false) }
            }
        }
    }
}
