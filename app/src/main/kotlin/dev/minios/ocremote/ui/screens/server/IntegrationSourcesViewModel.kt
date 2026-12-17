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
import dev.minios.ocremote.data.repository.additionalApiFeatureGate
import dev.minios.ocremote.data.repository.AdditionalApiFeature
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import dev.minios.ocremote.domain.model.ServerConfig

@HiltViewModel(assistedFactory = IntegrationSourcesViewModel.Factory::class)
class IntegrationSourcesViewModel @AssistedInject constructor(
    @Assisted private val server: ServerConfig,
    api: OpenCodeApi,
    private val connections: ServerConnectionStateRepository,
    settingsRepository: dev.minios.ocremote.data.repository.SettingsRepository,
) : ViewModel() {
    @AssistedFactory
    interface Factory {
        fun create(server: ServerConfig): IntegrationSourcesViewModel
    }

    private val serverId = server.id
    private val conn = ServerConnection.from(server.url, server.username, server.password)
    private fun profileIsCurrent() = connections.connectionSnapshot(serverId, conn).matchesConfiguration &&
        connections.matchesSavedProfileRevision(server)
    val controller = IntegrationSourcesController(viewModelScope, api, conn,
        connected = { connections.connectionSnapshot(serverId, conn).connected && profileIsCurrent() },
        configurationRevision = { connections.configurationRevision(serverId) },
        canOpen = settingsRepository.additionalApiFeatureGate(viewModelScope, conn, AdditionalApiFeature.INTEGRATION_SOURCES),
        profileCurrent = { profileIsCurrent() && ServerProtocolRegistry.knownProtocol(conn) != ServerProtocol.V1 })

    init {
        viewModelScope.launch {
            var previousRevision: Long? = null
            var previousProtocol: ServerProtocol? = null
            combine(connections.connectionChanges, ServerProtocolRegistry.confirmedProtocols) { _, protocols ->
                Triple(connections.connectionSnapshot(serverId, conn), profileIsCurrent(), protocols[conn])
            }.distinctUntilChanged().collect { (snapshot, profileCurrent, protocol) ->
                if (!profileCurrent || (previousRevision != null && previousRevision != snapshot.configurationRevision) ||
                    (previousProtocol != null && protocol != null && previousProtocol != protocol)) controller.profileChanged()
                previousRevision = snapshot.configurationRevision
                previousProtocol = protocol
                controller.connectionChanged(snapshot.connected && profileCurrent && protocol != ServerProtocol.V1)
            }
        }
        viewModelScope.launch {
            api.catalogChanges.collect { if (it == conn) controller.catalogChanged() }
        }
    }
}
