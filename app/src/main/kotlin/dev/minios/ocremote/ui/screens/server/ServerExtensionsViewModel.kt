package dev.minios.ocremote.ui.screens.server

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocolRegistry
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class ServerExtensionsViewModel @Inject constructor(savedStateHandle: SavedStateHandle, api: OpenCodeApi,
    connections: ServerConnectionStateRepository,
) : ViewModel() {
    private val serverId = savedStateHandle.get<String>("serverId").orEmpty()
    private val conn = ServerConnection.from(savedStateHandle.get<String>("serverUrl").orEmpty(),
        savedStateHandle.get<String>("username").orEmpty(), savedStateHandle.get<String>("password")?.ifBlank { null })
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
