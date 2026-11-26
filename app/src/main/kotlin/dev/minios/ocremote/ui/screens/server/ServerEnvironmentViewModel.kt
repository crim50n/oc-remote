package dev.minios.ocremote.ui.screens.server

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocol
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.data.repository.additionalApiFeatureGate
import dev.minios.ocremote.data.repository.AdditionalApiFeature
import dev.minios.ocremote.domain.model.ConsoleOrganization
import dev.minios.ocremote.domain.model.ServerShellSettings
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import dev.minios.ocremote.domain.model.ServerConfig

data class ServerEnvironmentUiState(
    val visible: Boolean = false,
    val loading: Boolean = false,
    val working: Boolean = false,
    val error: Boolean = false,
    val availability: dev.minios.ocremote.domain.model.FeatureAvailability? = null,
    val v2: Boolean? = null,
    val shells: ServerShellSettings? = null,
    val organizations: List<ConsoleOrganization> = emptyList(),
)

@HiltViewModel(assistedFactory = ServerEnvironmentViewModel.Factory::class)
class ServerEnvironmentViewModel @AssistedInject constructor(
    @Assisted server: ServerConfig,
    private val api: OpenCodeApi,
    private val connections: ServerConnectionStateRepository,
    settingsRepository: dev.minios.ocremote.data.repository.SettingsRepository,
) : ViewModel() {
    @AssistedFactory
    interface Factory {
        fun create(server: ServerConfig): ServerEnvironmentViewModel
    }

    private val serverId = server.id
    private val conn = ServerConnection.from(server.url, server.username, server.password)
    private val _state = MutableStateFlow(ServerEnvironmentUiState())
    val state = _state.asStateFlow()
    private val canOpenOrganizations = settingsRepository.additionalApiFeatureGate(viewModelScope, conn, AdditionalApiFeature.CONSOLE_ORGANIZATIONS)
    private var job: Job? = null
    private var revision = 0
    private fun connected() = serverId in connections.connectedServerIdsFor(conn).value

    init {
        viewModelScope.launch {
            api.catalogChanges.collect { changed -> if (changed == conn && _state.value.visible && connected()) refresh() }
        }
        viewModelScope.launch {
            connections.connectedServerIdsFor(conn).map { serverId in it }.distinctUntilChanged().collect { online ->
                if (online && _state.value.visible) refresh()
                else if (!online) { revision++; job?.cancel(); _state.update { it.copy(loading = false, working = false) } }
            }
        }
    }

    fun open() {
        if (!_state.value.visible && dev.minios.ocremote.data.api.ServerProtocolRegistry.knownProtocol(conn) != ServerProtocol.V2 &&
            !canOpenOrganizations()) return
        _state.update { it.copy(visible = true) }; refresh()
    }
    fun close() { _state.update { it.copy(visible = false) } }
    fun refresh() {
        if (!_state.value.visible || !connected() || _state.value.working) return
        job?.cancel()
        val token = ++revision
        _state.update { it.copy(loading = true, error = false) }
        job = viewModelScope.launch {
            try {
                val v2 = api.serverProtocol(conn) == ServerProtocol.V2
                val shells = if (v2) api.shellSettings(conn) else null
                val orgs = if (v2) emptyList() else api.consoleOrganizations(conn)
                if (token == revision) _state.update { it.copy(v2 = v2, shells = shells, organizations = orgs, availability = dev.minios.ocremote.domain.model.FeatureAvailability.AVAILABLE) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                Log.e("ServerEnvironment", "Unable to load server environment", e)
                if (token == revision) _state.update { it.copy(error = true, availability = dev.minios.ocremote.data.api.apiFailureAvailability(e)) }
            } finally { if (token == revision) _state.update { it.copy(loading = false) } }
        }
    }

    fun setShell(path: String?) = mutate { api.setGlobalShell(conn, path) }
    fun switchOrganization(organization: ConsoleOrganization) = mutate { api.switchConsoleOrganization(conn, organization) }

    private fun mutate(operation: suspend () -> Unit) {
        if (!_state.value.visible || !connected() || _state.value.working || _state.value.loading) return
        job?.cancel()
        val token = ++revision
        _state.update { it.copy(working = true, error = false) }
        job = viewModelScope.launch {
            try { operation() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                Log.e("ServerEnvironment", "Unable to update server environment", e)
                if (token == revision) _state.update { it.copy(error = true, availability = dev.minios.ocremote.data.api.apiFailureAvailability(e)) }
            } finally {
                if (token == revision) {
                    _state.update { it.copy(working = false) }
                    if (!_state.value.error) refresh()
                }
            }
        }
    }
}
