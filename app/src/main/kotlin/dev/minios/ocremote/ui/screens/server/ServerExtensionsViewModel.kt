package dev.minios.ocremote.ui.screens.server

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocolRegistry
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import dev.minios.ocremote.domain.model.ServerConfig

@HiltViewModel(assistedFactory = ServerExtensionsViewModel.Factory::class)
class ServerExtensionsViewModel @AssistedInject constructor(
    @Assisted server: ServerConfig, api: OpenCodeApi,
    connections: ServerConnectionStateRepository,
) : ViewModel() {
    @AssistedFactory
    interface Factory {
        fun create(server: ServerConfig): ServerExtensionsViewModel
    }

    private val serverId = server.id
    private val conn = ServerConnection.from(server.url, server.username, server.password)
    val controller = ServerExtensionsController(viewModelScope, api, conn,
        connected = { serverId in connections.connectedServerIdsFor(conn).value },
        knownProtocol = { ServerProtocolRegistry.knownProtocol(conn).takeIf {
            connections.connectionSnapshot(serverId, conn).matchesConfiguration
        } },
        configurationRevision = { connections.configurationRevision(serverId) },
        connectionRevision = { connections.connectionSnapshot(serverId, conn).connectionRevision },
    )

    init {
        viewModelScope.launch {
            connections.connectionChanges.map { connections.connectionSnapshot(serverId, conn) }
                .distinctUntilChanged().collect { controller.environmentChanged() }
        }
    }
}
