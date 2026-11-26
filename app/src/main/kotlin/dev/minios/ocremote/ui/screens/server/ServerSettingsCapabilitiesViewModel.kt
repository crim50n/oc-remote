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
import dev.minios.ocremote.data.api.ServerProtocolRegistry
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.data.repository.observeAdditionalApiFeatures
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import dev.minios.ocremote.domain.model.ServerConfig

/** Navigation only: endpoint availability and authentication remain owned by each feature. */
internal class ServerSettingsProtocolState(
    scope: CoroutineScope,
    private val connections: ServerConnectionStateRepository,
    private val serverId: String,
    private val conn: ServerConnection,
    knownProtocol: () -> ServerProtocol? = { ServerProtocolRegistry.knownProtocol(conn) },
    resolve: suspend (current: () -> Boolean) -> ServerProtocol,
) {
    private var confirmed = knownProtocol()
    private fun snapshot() = connections.connectionSnapshot(serverId, conn)
    private val _state = MutableStateFlow(ServerSettingsCapabilities(confirmed.takeIf { snapshot().matchesConfiguration }))
    val state = _state.asStateFlow()

    init {
        scope.launch {
            var probe: Job? = null
            var generation = 0L
            connections.connectionChanges.map { snapshot() }.distinctUntilChanged().collect { connection ->
                val token = ++generation
                probe?.cancel()
                if (!connection.matchesConfiguration) {
                    _state.value = ServerSettingsCapabilities()
                } else {
                    confirmed = confirmed ?: knownProtocol()
                    _state.value = ServerSettingsCapabilities(confirmed)
                    if (connection.connected) probe = launch {
                        try {
                            val protocol = resolve { token == generation && snapshot() == connection }
                            currentCoroutineContext().ensureActive()
                            if (token == generation && snapshot() == connection) {
                                confirmed = protocol
                                _state.value = ServerSettingsCapabilities(protocol)
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.e("ServerSettingsProtocol", "Unable to resolve settings protocol", e)
                        }
                    }
                }
            }
        }
    }
}

@HiltViewModel(assistedFactory = ServerSettingsCapabilitiesViewModel.Factory::class)
class ServerSettingsCapabilitiesViewModel @AssistedInject constructor(
    @Assisted server: ServerConfig,
    api: OpenCodeApi,
    connections: ServerConnectionStateRepository,
    settingsRepository: dev.minios.ocremote.data.repository.SettingsRepository,
) : ViewModel() {
    @AssistedFactory
    interface Factory {
        fun create(server: ServerConfig): ServerSettingsCapabilitiesViewModel
    }

    val additionalApiFeatures = settingsRepository.observeAdditionalApiFeatures(viewModelScope)
    private val conn = ServerConnection.from(server.url, server.username, server.password)
    val capabilities = ServerSettingsProtocolState(
        viewModelScope, connections, server.id, conn,
        resolve = { current -> api.serverProtocol(conn, refresh = true, current = current) },
    ).state
}
