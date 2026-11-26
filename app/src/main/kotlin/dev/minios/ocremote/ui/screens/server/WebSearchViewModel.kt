package dev.minios.ocremote.ui.screens.server

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.WebSearchApi
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.data.repository.additionalApiFeatureGate
import dev.minios.ocremote.data.repository.AdditionalApiFeature
import io.ktor.client.HttpClient
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import dev.minios.ocremote.domain.model.ServerConfig

@HiltViewModel(assistedFactory = WebSearchViewModel.Factory::class)
class WebSearchViewModel @AssistedInject constructor(
    client: HttpClient,
    json: Json,
    api: OpenCodeApi,
    connections: ServerConnectionStateRepository,
    @Assisted server: ServerConfig,
    settingsRepository: dev.minios.ocremote.data.repository.SettingsRepository,
) : ViewModel() {
    @AssistedFactory
    interface Factory {
        fun create(server: ServerConfig): WebSearchViewModel
    }

    private val serverId = server.id
    private val conn = ServerConnection.from(server.url, server.username, server.password)
    private val connectedIds = connections.connectedServerIdsFor(conn)
    val connected = connectedIds.map { serverId in it }.distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), serverId in connectedIds.value)
    val controller = WebSearchController(viewModelScope, WebSearchApi(client, json), conn,
        connected = { serverId in connectedIds.value },
        configurationRevision = { connections.configurationRevision(serverId) },
        canOpen = settingsRepository.additionalApiFeatureGate(viewModelScope, conn, AdditionalApiFeature.WEB_SEARCH))
    val state = controller.state

    init {
        viewModelScope.launch {
            connected.collect(controller::connectionChanged)
        }
        viewModelScope.launch {
            api.catalogChanges.collect { if (it == conn) controller.catalogChanged() }
        }
    }
}
