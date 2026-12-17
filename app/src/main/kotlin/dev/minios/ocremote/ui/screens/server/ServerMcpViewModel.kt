package dev.minios.ocremote.ui.screens.server

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.minios.ocremote.data.api.McpStatus
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocol
import dev.minios.ocremote.data.api.ServerProtocolRegistry
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.data.repository.observeAdditionalApiFeatures
import dev.minios.ocremote.data.repository.additionalApiFeatureAllowed
import dev.minios.ocremote.data.repository.AdditionalApiFeature
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import dev.minios.ocremote.domain.model.ServerConfig
import kotlinx.serialization.json.Json
import dev.minios.ocremote.data.api.runtimeMcpConfig
import dev.minios.ocremote.domain.model.McpResourceCatalog

private const val TAG = "ServerMcpViewModel"

data class McpServerItem(
    val name: String,
    val status: String,
    val error: String? = null,
    val title: String? = null,
    val integrationId: String? = null,
)

internal fun supportsMcpAuthentication(protocol: ServerProtocol?): Boolean = protocol == ServerProtocol.V1

data class ServerMcpUiState(
    val servers: List<McpServerItem> = emptyList(),
    val loadingName: String? = null,
    val connectingName: String? = null,
    val isLoading: Boolean = true,
    val statusLoaded: Boolean = false,
    val error: String? = null,
    val canAuthenticate: Boolean = false,
    val v2: Boolean = false,
    val directory: String = "",
    val runtimeVisible: Boolean = false,
    val runtimeInvalid: Boolean = false,
    val resourcesVisible: Boolean = false,
    val resourcesLoading: Boolean = false,
    val resourcesError: Boolean = false,
    val resources: McpResourceCatalog? = null,
)

internal fun mcpItems(statuses: Map<String, McpStatus>): List<McpServerItem> = statuses
    .map { (name, status) -> McpServerItem(name, status.status, status.error, status.title, status.integrationId) }
    .sortedBy { it.name.lowercase() }

@HiltViewModel(assistedFactory = ServerMcpViewModel.Factory::class)
class ServerMcpViewModel @AssistedInject constructor(
    @Assisted private val server: ServerConfig,
    private val api: OpenCodeApi,
    private val connectionStateRepository: ServerConnectionStateRepository,
    private val json: Json,
    private val clientMcp: dev.minios.ocremote.data.repository.ClientMcpBridge,
    settingsRepository: dev.minios.ocremote.data.repository.SettingsRepository,
    @Assisted private val sessionScope: ChatMcpScope? = null,
) : ViewModel() {
    @AssistedFactory
    interface Factory {
        fun create(server: ServerConfig, sessionScope: ChatMcpScope?): ServerMcpViewModel
    }

    private val serverId = server.id
    private val conn = ServerConnection.from(server.url, server.username, server.password)

    private val _uiState = MutableStateFlow(ServerMcpUiState(directory = sessionScope?.directory.orEmpty()))
    val uiState: StateFlow<ServerMcpUiState> = _uiState.asStateFlow()
    private val _scopeInvalidated = MutableStateFlow(sessionScope?.isCurrent() == false)
    val scopeInvalidated = _scopeInvalidated.asStateFlow()
    val additionalApiFeatures = settingsRepository.observeAdditionalApiFeatures(viewModelScope)
    private fun allows(feature: AdditionalApiFeature) = additionalApiFeatureAllowed(
        additionalApiFeatures.value, ServerProtocolRegistry.knownProtocol(conn), feature)
    val canOpenRuntime: Boolean get() = allows(AdditionalApiFeature.MCP_RUNTIME)
    private var removalName: String? = null
    val clientBridge = clientMcp.state.map { it[serverId] ?: dev.minios.ocremote.data.repository.ClientMcpState() }
        .stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(5000), dev.minios.ocremote.data.repository.ClientMcpState())
    fun enableClientBridge() {
        if (sessionScope != null) return
        if (_uiState.value.v2 && (allows(AdditionalApiFeature.CLIENT_MCP) || clientMcp.state.value[serverId]?.enabled == true))
            clientMcp.enable(serverId, directory())
    }
    fun disableClientBridge() {
        if (sessionScope != null) return
        val name = clientBridge.value.name
        clientMcp.disable(serverId)
        _uiState.update { it.copy(servers = it.servers.filterNot { server -> server.name == name }) }
    }

    private var refreshJob: Job? = null
    private var resourcesJob: Job? = null
    private var operationJob: Job? = null
    private var refreshGeneration = 0
    private var resourcesGeneration = 0
    private var operationGeneration = 0
    private fun directory() = sessionScope?.directory ?: _uiState.value.directory.trim().ifEmpty { null }
    private fun isScopedClientBridge(name: String): Boolean =
        sessionScope != null && name == clientMcp.state.value[serverId]?.name
    val oauth = McpOAuthController(
        viewModelScope, api, conn, ::isServerConnected, ::refresh, profileCurrent = ::isScopeCurrent,
    )

    init {
        if (sessionScope != null && !_scopeInvalidated.value) viewModelScope.launch {
            sessionScope.current.first { !it }
            _scopeInvalidated.value = true
            cancelRequests()
            oauth.invalidate() // Do not cancel an OAuth attempt over the old location's API.
        }
        viewModelScope.launch {
            api.catalogChanges.collect { changed -> if (changed == conn && isServerConnected()) refresh() }
        }
        viewModelScope.launch {
            connectionStateRepository.connectedServerIdsFor(conn)
                .map { serverId in it }
                .distinctUntilChanged()
                .collect { connected ->
                    if (connected) refresh()
                    else {
                        cancelRequests()
                        _uiState.update { it.copy(isLoading = false, loadingName = null, connectingName = null,
                            error = null, resourcesLoading = false) }
                    }
                }
        }
    }

    private fun cancelRequests() {
        refreshGeneration++; resourcesGeneration++; operationGeneration++
        refreshJob?.cancel(); resourcesJob?.cancel(); operationJob?.cancel()
    }

    private fun isScopeCurrent(): Boolean = sessionScope == null ||
        (!_scopeInvalidated.value && sessionScope.isCurrent() && connectionStateRepository.matchesSavedProfileRevision(server))

    private fun isServerConnected(): Boolean =
        isScopeCurrent() && serverId in connectionStateRepository.connectedServerIdsFor(conn).value

    fun refresh() {
        if (!isServerConnected() || _uiState.value.loadingName != null) return
        refreshJob?.cancel()
        val generation = ++refreshGeneration
        val directory = directory()
        _uiState.update { it.copy(isLoading = true, error = null) }
        refreshJob = viewModelScope.launch {
            try {
                if (!isServerConnected()) return@launch
                val servers = mcpItems(api.getMcpStatus(conn, directory))
                if (generation != refreshGeneration || !isScopeCurrent()) return@launch
                _uiState.update {
                    it.copy(
                        servers = servers,
                        canAuthenticate = supportsMcpAuthentication(ServerProtocolRegistry.knownProtocol(conn)),
                        v2 = ServerProtocolRegistry.knownProtocol(conn) == ServerProtocol.V2,
                        isLoading = false,
                        statusLoaded = true,
                    )
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.e(TAG, "Failed to load MCP status", e)
                if (generation == refreshGeneration) _uiState.update { it.copy(isLoading = false, error = e.message ?: "Failed to load MCP status") }
            }
        }
    }

    fun connect(name: String) = updateConnection(name, connect = true)

    fun disconnect(name: String) = updateConnection(name, connect = false)

    private fun updateConnection(name: String, connect: Boolean) {
        if (clientBridge.value.enabled && name == clientBridge.value.name) {
            if (connect) enableClientBridge() else disableClientBridge()
            return
        }
        mutate(name, connecting = connect) { directory ->
            if (connect) api.connectMcp(conn, name, directory) else api.disconnectMcp(conn, name, directory)
        }
    }

    fun authenticate(name: String) {
        if (!isServerConnected() || isScopedClientBridge(name)) return
        if (_uiState.value.v2 && _uiState.value.servers.firstOrNull { it.name == name }?.integrationId == null) return
        oauth.open(name, directory())
    }

    fun setDirectory(value: String) {
        if (sessionScope != null || _uiState.value.loadingName != null) return
        refreshGeneration++; resourcesGeneration++
        refreshJob?.cancel(); resourcesJob?.cancel()
        _uiState.update { it.copy(directory = value, servers = emptyList(), resources = null,
            isLoading = false, statusLoaded = false, resourcesLoading = false, error = null) }
    }

    fun showRuntimeEditor(show: Boolean) {
        if (show && (!isScopeCurrent() || (!_uiState.value.runtimeVisible && !canOpenRuntime))) return
        _uiState.update { it.copy(runtimeVisible = show, runtimeInvalid = false, error = null) }
    }

    fun applyRuntime(name: String, remote: Boolean, target: String, extras: String) {
        if (!_uiState.value.runtimeVisible) return
        val config = try {
            require(name.isNotBlank())
            runtimeMcpConfig(json, remote, target, extras)
        } catch (_: IllegalArgumentException) {
            _uiState.update { it.copy(runtimeInvalid = true) }; return
        }
        mutate(name) { directory ->
            api.addMcp(conn, name, config, directory)
            _uiState.update { it.copy(runtimeVisible = false, runtimeInvalid = false) }
        }
    }

    fun removeRuntime(name: String) {
        if (removalName != name && !allows(AdditionalApiFeature.MCP_RUNTIME)) return
        removalName = null
        if (_uiState.value.v2) mutate(name) { directory -> api.removeMcp(conn, name, directory) }
    }

    fun prepareRuntimeRemoval(name: String): Boolean {
        if (!isScopeCurrent() || !allows(AdditionalApiFeature.MCP_RUNTIME) || isScopedClientBridge(name)) return false
        removalName = name
        return true
    }
    fun cancelRuntimeRemoval() { removalName = null }

    fun closeResources() { resourcesGeneration++; resourcesJob?.cancel(); _uiState.update { it.copy(resourcesVisible = false, resourcesLoading = false) } }

    fun loadResources() {
        if (!_uiState.value.resourcesVisible && !allows(AdditionalApiFeature.MCP_RESOURCES)) return
        if (!isServerConnected()) return
        resourcesJob?.cancel()
        val generation = ++resourcesGeneration
        val directory = directory()
        _uiState.update { it.copy(resourcesVisible = true, resourcesLoading = true, resourcesError = false) }
        resourcesJob = viewModelScope.launch {
            try {
                if (!isServerConnected()) return@launch
                val resources = api.mcpResources(conn, directory)
                if (generation == resourcesGeneration && isScopeCurrent()) _uiState.update { it.copy(resources = resources) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                Log.e(TAG, "Failed to load MCP resources", e)
                if (generation == resourcesGeneration) _uiState.update { it.copy(resourcesError = true) }
            } finally { if (generation == resourcesGeneration) _uiState.update { it.copy(resourcesLoading = false) } }
        }
    }

    private fun mutate(name: String, connecting: Boolean = false, block: suspend (String?) -> Unit) {
        if (!isServerConnected() || isScopedClientBridge(name) || _uiState.value.loadingName != null) return
        refreshGeneration++; refreshJob?.cancel()
        val generation = ++operationGeneration
        val directory = directory()
        _uiState.update { it.copy(loadingName = name, connectingName = name.takeIf { connecting },
            isLoading = false, error = null, runtimeInvalid = false) }
        operationJob = viewModelScope.launch {
            try {
                if (!isServerConnected()) return@launch
                block(directory)
                if (generation != operationGeneration || !isServerConnected()) return@launch
                _uiState.update { it.copy(connectingName = null) }
                val servers = mcpItems(api.getMcpStatus(conn, directory))
                if (generation == operationGeneration && isScopeCurrent()) _uiState.update { it.copy(servers = servers,
                    statusLoaded = true,
                    v2 = ServerProtocolRegistry.knownProtocol(conn) == ServerProtocol.V2,
                    canAuthenticate = supportsMcpAuthentication(ServerProtocolRegistry.knownProtocol(conn))) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                Log.e(TAG, "MCP operation failed", e)
                if (generation == operationGeneration) _uiState.update { it.copy(error = e.message ?: "MCP action failed") }
            } finally {
                if (generation == operationGeneration) _uiState.update { it.copy(loadingName = null, connectingName = null) }
            }
        }
    }
}
