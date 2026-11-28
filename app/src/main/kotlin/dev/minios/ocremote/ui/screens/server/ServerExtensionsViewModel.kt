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
import dev.minios.ocremote.domain.model.ServerConfig
import kotlinx.coroutines.launch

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
    private val connectedIds = connections.connectedServerIdsFor(conn)
    val controller = ServerExtensionsController(viewModelScope, api, conn,
        connected = { serverId in connectedIds.value },
        knownProtocol = { ServerProtocolRegistry.knownProtocol(conn).takeIf {
            connections.connectionSnapshot(serverId, conn).matchesConfiguration
        } },
        configurationRevision = { connections.configurationRevision(serverId) },
        connectionRevision = { connections.connectionSnapshot(serverId, conn).connectionRevision },
    )

    init {
        val initial = connections.connectionSnapshot(serverId, conn)
        viewModelScope.launch {
            var previous = initial
            connections.connectionChanges.collect {
                val current = connections.connectionSnapshot(serverId, conn)
                if (current != previous) {
                    previous = current
                    controller.environmentChanged()
                }
            }
        }
    }

    fun openCatalog() {
        // A covered or recreated page may re-enter composition with the same binding.
        if (!controller.state.value.visible) controller.open()
    }
}
