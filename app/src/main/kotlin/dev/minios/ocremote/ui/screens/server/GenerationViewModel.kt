package dev.minios.ocremote.ui.screens.server

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.minios.ocremote.data.api.GenerationFiles
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.data.repository.additionalApiFeatureGate
import dev.minios.ocremote.data.repository.AdditionalApiFeature
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import dev.minios.ocremote.domain.model.ServerConfig

@HiltViewModel(assistedFactory = GenerationViewModel.Factory::class)
class GenerationViewModel @AssistedInject constructor(
    @Assisted server: ServerConfig, api: OpenCodeApi, files: GenerationFiles,
    connections: ServerConnectionStateRepository,
    settingsRepository: dev.minios.ocremote.data.repository.SettingsRepository,
) : ViewModel() {
    @AssistedFactory
    interface Factory {
        fun create(server: ServerConfig): GenerationViewModel
    }

    private val serverId = server.id
    private val conn = ServerConnection.from(server.url, server.username, server.password)
    private val connectedIds = connections.connectedServerIdsFor(conn)
    internal val controller = GenerationController(viewModelScope, api, conn, files,
        connected = { serverId in connectedIds.value },
        configurationRevision = { connections.configurationRevision(serverId) },
        canOpen = settingsRepository.additionalApiFeatureGate(viewModelScope, conn, AdditionalApiFeature.GENERATION))
    init {
        viewModelScope.launch {
            connectedIds.map { serverId in it }.distinctUntilChanged().collect(controller::connectionChanged)
        }
        viewModelScope.launch { api.catalogChanges.collect { if (it == conn) controller.catalogChanged() } }
    }
}
