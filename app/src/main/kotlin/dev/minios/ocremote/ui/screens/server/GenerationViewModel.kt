package dev.minios.ocremote.ui.screens.server

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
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
import javax.inject.Inject

@HiltViewModel
class GenerationViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle, api: OpenCodeApi, files: GenerationFiles,
    connections: ServerConnectionStateRepository,
    settingsRepository: dev.minios.ocremote.data.repository.SettingsRepository,
) : ViewModel() {
    private val serverId = savedStateHandle.get<String>("serverId").orEmpty()
    private val conn = ServerConnection.from(savedStateHandle.get<String>("serverUrl").orEmpty(),
        savedStateHandle.get<String>("username").orEmpty(), savedStateHandle.get<String>("password")?.ifBlank { null })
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
