package dev.minios.ocremote.ui.screens.server

import dev.minios.ocremote.logging.AppLogger as Log
import dev.minios.ocremote.BuildConfig
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.minios.ocremote.data.api.AgentInfo
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ProviderAuthMethod
import dev.minios.ocremote.data.api.ProviderInfo
import dev.minios.ocremote.data.api.ProviderModel
import dev.minios.ocremote.data.api.ProviderOauthAuthorization
import dev.minios.ocremote.data.api.ProviderAuthException
import dev.minios.ocremote.data.api.ServerConfigPatch
import dev.minios.ocremote.data.api.ServerConfigResponse
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocol
import dev.minios.ocremote.data.api.ServerProtocolRegistry
import dev.minios.ocremote.domain.model.ServerIntegration
import dev.minios.ocremote.domain.model.ServerCredential
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.data.repository.DiagnosticLogRepository
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.data.repository.LocalServerManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import dev.minios.ocremote.domain.model.ServerConfig

private const val TAG = "ServerSettingsViewModel"

internal fun shouldSuggestLocalProxy(
    isLocalServer: Boolean,
    proxyConfigured: Boolean,
    statusCode: Int?,
    message: String,
): Boolean {
    if (!isLocalServer || proxyConfigured) return false
    return statusCode?.let { it >= 500 } == true ||
        listOf("403", "network", "connect", "token exchange", "timeout", "dns")
            .any { message.contains(it, ignoreCase = true) }
}

data class ServerSettingsUiState(
    val serverName: String = "",
    val providers: List<ProviderToggle> = emptyList(),
    val connectionIntegrations: List<ServerIntegration> = emptyList(),
    val usesIntegrationCatalog: Boolean = false,
    val accountGroups: List<ProviderAccountGroup> = emptyList(),
    val accountScope: ProviderAccountScope? = null,
    val accountMutationAcknowledged: Boolean = false,
    val modelOptions: List<ModelOption> = emptyList(),
    val agentOptions: List<String> = emptyList(),
    val selectedModel: String? = null,
    val selectedSmallModel: String? = null,
    val selectedDefaultAgent: String? = null,
    val groups: List<ModelGroup> = emptyList(),
    val authMethods: Map<String, List<ProviderAuthMethod>> = emptyMap(),
    val pendingOauth: PendingOauth? = null,
    val isSaving: Boolean = false,
    val isLoading: Boolean = true,
    val hasLoadedProviders: Boolean = false,
    val providerCatalogFresh: Boolean = false,
    val error: String? = null,
    val providerPostAuthError: Boolean = false,
    val oauthProxyHint: Boolean = false,
    val readOnly: Boolean = true,
)

data class PendingOauth(
    val providerId: String,
    val providerName: String,
    val methodIndex: Int,
    val authorization: ProviderOauthAuthorization,
    val connectionGeneration: Long,
    val configurationRevision: Long,
    val fallbackFromHeadless: Boolean = false,
)

data class ProviderToggle(
    val providerId: String,
    val providerName: String,
    val source: String? = null,
    val connected: Boolean = false,
    val hasPaidModels: Boolean = false,
    val enabled: Boolean,
    val integrationId: String? = null,
)

data class ModelOption(
    val key: String,
    val label: String
)

data class ModelGroup(
    val providerId: String,
    val providerName: String,
    val models: List<ModelToggle>
)

data class ModelToggle(
    val modelId: String,
    val modelName: String,
    val visible: Boolean
)

@HiltViewModel(assistedFactory = ServerSettingsViewModel.Factory::class)
class ServerSettingsViewModel @AssistedInject constructor(
    @Assisted private val server: ServerConfig,
    private val api: OpenCodeApi,
    private val settingsRepository: SettingsRepository,
    private val diagnosticLogRepository: DiagnosticLogRepository,
    private val connectionStateRepository: ServerConnectionStateRepository,
) : ViewModel() {

    @AssistedFactory
    interface Factory {
        fun create(server: ServerConfig): ServerSettingsViewModel
    }

    private val serverId = server.id
    private val serverName = server.displayName

    private val conn = ServerConnection.from(server.url, server.username, server.password)
    private fun connectionSnapshot() = connectionStateRepository.connectionSnapshot(serverId, conn)
    private fun profileIsCurrent() = connectionSnapshot().matchesConfiguration &&
        connectionStateRepository.matchesSavedProfileRevision(server)
    private fun isServerConnected(): Boolean = connectionSnapshot().connected && profileIsCurrent()
    val integrationAuth = McpOAuthController(viewModelScope, api, conn, ::isServerConnected,
        onCompleted = { refreshProviderSettings() },
        configurationRevision = { connectionStateRepository.configurationRevision(serverId) },
        profileCurrent = { profileIsCurrent() && ServerProtocolRegistry.knownProtocol(conn) != ServerProtocol.V1 })

    fun openIntegrationConnection(integrationId: String) {
        if (!isServerConnected() || _uiState.value.isLoading || providerConnectionsScope != readScope() ||
            _uiState.value.accountScope != accountScope()) return
        val integration = _uiState.value.accountGroups.find { it.integrationId == integrationId && it.canAdd }?.integration
            ?: _uiState.value.connectionIntegrations.find { it.id == integrationId } ?: return
        providerAuthGuard.invalidate()
        integrationAuth.openIntegration(integration.name, integration.id, null)
    }

    fun addProviderAccount(integrationId: String, scope: ProviderAccountScope) {
        if (!isProviderAccountScopeCurrent(scope) || _uiState.value.isSaving) return
        openIntegrationConnection(integrationId)
    }

    fun isProviderAccountScopeCurrent(scope: ProviderAccountScope): Boolean =
        isServerConnected() && scope == accountScope() && _uiState.value.accountScope == scope &&
            providerConnectionsScope == readScope()

    fun refreshProviderAccounts(scope: ProviderAccountScope) {
        if (isServerConnected() && scope == accountScope()) refreshProviderSettings()
    }

    fun openProviderConnection(providerId: String, onLegacy: () -> Unit) {
        if (!isServerConnected()) return
        val scope = readScope()
        val token = providerAuthGuard.begin()
        viewModelScope.launch {
            try {
                val protocol = api.serverProtocol(conn)
                currentCoroutineContext().ensureActive()
                if (!isCurrent(scope) || !providerAuthGuard.isCurrent(token)) return@launch
                if (protocol == ServerProtocol.V2) integrationAuth.open(providerId, null, providerId)
                else onLegacy()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                Log.e(TAG, "Unable to open provider connection", e)
                if (isCurrent(scope) && providerAuthGuard.isCurrent(token)) _uiState.update { it.copy(error = e.message) }
            }
        }
    }

    private val _allProviders = MutableStateFlow<List<ProviderInfo>>(emptyList())
    private val _providerCatalog = MutableStateFlow<List<ProviderInfo>>(emptyList())
    private val _providerConnected = MutableStateFlow<Set<String>>(emptySet())
    private val _agents = MutableStateFlow<List<AgentInfo>>(emptyList())
    // Fail closed until the server's configuration capabilities have loaded.
    private val _config = MutableStateFlow(ServerConfigResponse(readOnly = true))
    private val _authMethods = MutableStateFlow<Map<String, List<ProviderAuthMethod>>>(emptyMap())
    private val _hiddenModels = MutableStateFlow<Set<String>>(emptySet())
    private val _uiState = MutableStateFlow(ServerSettingsUiState(serverName = serverName, isLoading = true))
    val uiState: StateFlow<ServerSettingsUiState> = _uiState.asStateFlow()
    private var providersLoadJob: Job? = null
    private var authMethodsLoadJob: Job? = null
    private var configLoadJob: Job? = null
    private var agentsLoadJob: Job? = null
    private var connectionGeneration = 0L
    private var providersGeneration = 0L
    private var providersRefreshPending = false
    private var providersLoadScope: ReadScope? = null
    private var providerConnectionsScope: ReadScope? = null
    private val providerAuthGuard = ProviderAuthGuard()

    private data class ReadScope(val connectionGeneration: Long, val revision: Long, val transportRevision: Long)
    private fun readScope() = connectionSnapshot().let { ReadScope(connectionGeneration, it.configurationRevision, it.connectionRevision) }
    private fun isCurrent(scope: ReadScope) = isServerConnected() && scope == readScope()
    private fun accountScope() = ProviderAccountScope(connectionGeneration, connectionStateRepository.configurationRevision(serverId))

    init {
        viewModelScope.launch {
            var previous = ServerProtocolRegistry.knownProtocol(conn)
            ServerProtocolRegistry.confirmedProtocols.map { it[conn] }.distinctUntilChanged().collect { protocol ->
                val changed = previous != null && protocol != null && previous != protocol
                previous = protocol
                if (changed) {
                    providerAuthGuard.invalidate()
                    // A forced navigation probe can overtake loaders that used the warm protocol cache.
                    // Only accepted protocol transitions invalidate these jobs, never ordinary catalog reads.
                    connectionGeneration++
                    providersGeneration++
                    providersRefreshPending = false
                    providerConnectionsScope = null
                    providersLoadJob?.cancel()
                    authMethodsLoadJob?.cancel()
                    configLoadJob?.cancel()
                    agentsLoadJob?.cancel()
                    _allProviders.value = emptyList()
                    _providerCatalog.value = emptyList()
                    _providerConnected.value = emptySet()
                    _agents.value = emptyList()
                    _authMethods.value = emptyMap()
                    _config.value = ServerConfigResponse(readOnly = true)
                    _uiState.update { it.copy(usesIntegrationCatalog = protocol == ServerProtocol.V2,
                        connectionIntegrations = emptyList(), accountGroups = emptyList(), accountScope = null,
                        accountMutationAcknowledged = false, pendingOauth = null, hasLoadedProviders = false,
                        providerCatalogFresh = false, isSaving = false) }
                    integrationAuth.invalidate()
                    rebuildUi()
                    if (isServerConnected()) {
                        loadProviders()
                        loadConfig()
                        loadAgents()
                        loadAuthMethods()
                    }
                }
            }
        }
        viewModelScope.launch {
            api.catalogChanges.collect { changed ->
                if (changed == conn && isServerConnected()) {
                    loadProviders()
                    loadConfig()
                    loadAuthMethods()
                }
            }
        }
        viewModelScope.launch {
            settingsRepository.hiddenModels(serverId).collect { hidden ->
                _hiddenModels.value = hidden
                rebuildUi()
            }
        }
        viewModelScope.launch {
            var previousRevision: Long? = null
            connectionStateRepository.connectionChanges
                .map { connectionSnapshot() to profileIsCurrent() }
                .distinctUntilChanged()
                .collect { (snapshot, profileCurrent) ->
                    val revision = snapshot.configurationRevision
                    val connected = snapshot.connected && profileCurrent
                    val revisionChanged = previousRevision != null && previousRevision != revision
                    val profileChanged = revisionChanged || !profileCurrent
                    previousRevision = revision
                    connectionGeneration++
                    providersGeneration++
                    providersRefreshPending = false
                    providerConnectionsScope = null
                    if (profileChanged) {
                        providerAuthGuard.invalidate()
                        _allProviders.value = emptyList()
                        _providerCatalog.value = emptyList()
                        _providerConnected.value = emptySet()
                        _agents.value = emptyList()
                        _authMethods.value = emptyMap()
                        _config.value = ServerConfigResponse(readOnly = true)
                        rebuildUi()
                    }
                    _uiState.update {
                        it.copy(
                            connectionIntegrations = emptyList(),
                            accountGroups = emptyList(),
                            accountScope = null,
                            providerCatalogFresh = false,
                            hasLoadedProviders = if (profileChanged) false else it.hasLoadedProviders,
                            pendingOauth = if (profileChanged) null else it.pendingOauth,
                            isSaving = false,
                            providerPostAuthError = if (profileChanged) false else it.providerPostAuthError,
                            accountMutationAcknowledged = false,
                        )
                    }
                    // A remote server can hand SSE off to push while the browser is in front.
                    // Retire stale catalogs, but keep the exact provider attempt for this profile.
                    if (profileChanged) integrationAuth.invalidate()
                    else integrationAuth.connectionChanged(connected)
                    if (connected) {
                        loadProviders()
                        loadConfig()
                        loadAgents()
                        loadAuthMethods()
                    } else {
                        providersLoadJob?.cancel()
                        authMethodsLoadJob?.cancel()
                        configLoadJob?.cancel()
                        agentsLoadJob?.cancel()
                        _uiState.update { it.copy(isLoading = false, isSaving = false, error = null) }
                    }
                }
        }
    }

    fun loadProviders() {
        if (!isServerConnected()) return
        val scope = readScope()
        // Catalog invalidation and auth completion may request the same refresh. Finish the read,
        // then reconcile once instead of repeatedly cancelling an in-flight catalog request.
        if (providersLoadJob?.isActive == true && providersLoadScope == scope) {
            providersRefreshPending = true
            return
        }
        providersLoadJob?.cancel()
        providersRefreshPending = false
        providersLoadScope = scope
        val token = ++providersGeneration
        val previousGroups = _uiState.value.accountGroups.takeIf { providerConnectionsScope == scope }.orEmpty()
        val previousCredentials = previousGroups.flatMap { it.accounts }
        val previousIntegrations = previousGroups.mapNotNull { it.integration }
        _uiState.update { it.copy(isLoading = true, error = null, accountScope = null, providerCatalogFresh = false) }
        providersLoadJob = viewModelScope.launch {
            val errors = mutableListOf<String>()
            try {
                val native = api.serverProtocol(conn) == ServerProtocol.V2
                currentCoroutineContext().ensureActive()
                if (!isCurrent(scope) || token != providersGeneration) return@launch
                _uiState.update { it.copy(usesIntegrationCatalog = native) }
                // Model/default/provider metadata is not a prerequisite for exact credential management.
                // A failed refresh retains the last accepted routes but never marks that catalog fresh.
                try {
                    // getProviders is already the connected subset of this same catalog.
                    val catalog = api.listProviderCatalog(conn)
                    currentCoroutineContext().ensureActive()
                    if (!isCurrent(scope) || token != providersGeneration) return@launch
                    if (BuildConfig.DEBUG) Log.d(TAG, "loadProviders: catalog.connected=${catalog.connected}")
                    val connectedProviders = catalog.connected.toSet()
                    _allProviders.value = catalog.all.filter { it.id in connectedProviders }
                    _providerCatalog.value = catalog.all
                    _providerConnected.value = connectedProviders
                    _uiState.update { it.copy(providerCatalogFresh = true) }
                    rebuildUi()
                } catch (e: CancellationException) { throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to load provider/model catalog", java.io.IOException(e.javaClass.simpleName))
                    errors += e.message ?: "Failed to load provider/model catalog"
                }
                currentCoroutineContext().ensureActive()
                if (!isCurrent(scope) || token != providersGeneration) return@launch
                // This UI catalog never enters providers/models used by chat or model selectors.
                val allIntegrations = if (native) try {
                    api.integrations(conn, null).distinctBy { it.id }
                } catch (e: CancellationException) { throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to load integration metadata", java.io.IOException(e.javaClass.simpleName))
                    errors += e.message ?: "Failed to load integration metadata"
                    previousIntegrations
                } else emptyList()
                val integrations = allIntegrations.filter {
                    it.source != "mcp" && it.connectionTypes.isEmpty() &&
                        it.methods.any { method -> method.type in setOf("key", "oauth", "external", "command") }
                }.sortedBy { it.name.lowercase() }
                currentCoroutineContext().ensureActive()
                if (!isCurrent(scope) || token != providersGeneration) return@launch
                // Preserve same-scope display metadata on a partial failure, but authorize account
                // actions only after an independent successful credential read for this generation.
                if (isCurrent(scope) && token == providersGeneration) _uiState.update {
                    it.copy(connectionIntegrations = integrations,
                        accountGroups = if (native) providerAccountGroups(it.providers, allIntegrations, previousCredentials) else emptyList())
                }
                val credentials = if (native) api.credentials(conn) else emptyList()
                currentCoroutineContext().ensureActive()
                if (isCurrent(scope) && token == providersGeneration) {
                    providerConnectionsScope = scope
                    _uiState.update { it.copy(
                        accountGroups = if (native) providerAccountGroups(it.providers, allIntegrations, credentials) else emptyList(),
                        accountScope = if (native) accountScope() else null,
                        error = errors.takeIf { it.isNotEmpty() }?.joinToString("\n"),
                    ) }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.e(TAG, "Failed to load providers", e)
                if (isCurrent(scope) && token == providersGeneration) _uiState.update {
                    it.copy(
                        error = (errors + (e.message ?: "Failed to load accounts")).joinToString("\n")
                    )
                }
            } finally {
                if (token == providersGeneration) {
                    providersLoadJob = null
                    val refresh = providersRefreshPending
                    providersRefreshPending = false
                    if (refresh && isCurrent(scope)) {
                        // Do not briefly authorize writes between a completed read and its queued
                        // reconciliation. UI callbacks captured in that idle gap would be rejected.
                        loadProviders()
                    } else {
                        _uiState.update { it.copy(isLoading = false, hasLoadedProviders = true) }
                    }
                }
            }
        }
    }

    private fun loadAuthMethods() {
        if (!isServerConnected()) return
        authMethodsLoadJob?.cancel()
        val scope = readScope()
        authMethodsLoadJob = viewModelScope.launch {
            try {
                // V2 obtains fresh methods from the actual integration when opening native auth.
                val methods = if (api.serverProtocol(conn) == ServerProtocol.V2) emptyMap()
                    else api.getProviderAuthMethods(conn)
                currentCoroutineContext().ensureActive()
                if (!isCurrent(scope)) return@launch
                _authMethods.value = methods
                rebuildUi()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.e(TAG, "Failed to load auth methods", e)
            }
        }
    }

    private fun loadConfig() {
        if (!isServerConnected()) return
        configLoadJob?.cancel()
        val scope = readScope()
        configLoadJob = viewModelScope.launch {
            try {
                val config = api.getGlobalConfig(conn)
                currentCoroutineContext().ensureActive()
                if (!isCurrent(scope)) return@launch
                _config.value = config
                rebuildUi()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.e(TAG, "Failed to load config", e)
            }
        }
    }

    private fun loadAgents() {
        if (!isServerConnected()) return
        agentsLoadJob?.cancel()
        val scope = readScope()
        agentsLoadJob = viewModelScope.launch {
            try {
                val agents = api.listAgents(conn)
                currentCoroutineContext().ensureActive()
                if (!isCurrent(scope)) return@launch
                _agents.value = agents
                rebuildUi()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.e(TAG, "Failed to load agents", e)
            }
        }
    }

    fun setProviderEnabled(providerId: String, enabled: Boolean) {
        if (!isServerConnected() || _config.value.readOnly) return
        viewModelScope.launch {
            if (!isServerConnected() || _config.value.readOnly) return@launch
            val before = _config.value
            val current = before.disabledProviders.toSet()
            val next = if (enabled) current - providerId else current + providerId
            _config.value = before.copy(disabledProviders = next.toList().sorted())
            rebuildUi()
            try {
                api.updateGlobalConfig(conn, ServerConfigPatch(disabledProviders = next.toList().sorted()))
                _config.value = api.getGlobalConfig(conn)
                rebuildUi()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to update provider state", e)
                _config.value = before
                _uiState.update { it.copy(error = e.message ?: "Failed to update provider") }
                rebuildUi()
            }
        }
    }

    fun connectProviderApi(providerId: String, apiKey: String, onSuccess: () -> Unit) {
        if (!isServerConnected() || apiKey.isBlank() || _uiState.value.isSaving) return
        val scope = readScope()
        val token = providerAuthGuard.begin()
        fun current() = providerAuthGuard.isCurrent(token) && isCurrent(scope)
        _uiState.update { it.copy(isSaving = true, error = null) }
        viewModelScope.launch {
            try {
                val updated = api.setProviderApiKey(conn, providerId, apiKey.trim())
                if (!current()) return@launch
                if (!updated) {
                    _uiState.update { it.copy(isSaving = false, error = "Failed to connect provider") }
                    return@launch
                }
                onSuccess()
                // Ensure provider is enabled after successful connect
                val disabled = _config.value.disabledProviders.toSet() - providerId
                if (!_config.value.readOnly) api.updateGlobalConfig(conn, ServerConfigPatch(disabledProviders = disabled.toList().sorted()))
                if (!current()) return@launch
                val config = api.getGlobalConfig(conn)
                if (!current()) return@launch
                _config.value = config
                loadProviders()
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to connect provider via API key", e)
                if (current()) _uiState.update { it.copy(error = e.message ?: "Failed to connect provider") }
            } finally {
                if (current()) _uiState.update { it.copy(isSaving = false) }
            }
        }
    }

    fun startProviderOauth(providerId: String, methodIndex: Int) {
        if (!isServerConnected() || _uiState.value.isSaving) return
        val scope = readScope()
        val token = providerAuthGuard.begin()
        fun current() = providerAuthGuard.isCurrent(token) && isCurrent(scope)
        _uiState.update { it.copy(isSaving = true, error = null) }
        viewModelScope.launch {
            try {
                var auth = api.authorizeProviderOauth(conn, providerId, methodIndex)
                if (!current()) return@launch

                if (auth == null) {
                    _uiState.update { it.copy(isSaving = false, error = "OAuth is not available for this provider") }
                    return@launch
                }
                val providerName = (_providerCatalog.value.find { it.id == providerId }?.name ?: providerId)
                _uiState.update {
                    it.copy(
                        pendingOauth = PendingOauth(
                            providerId = providerId,
                            providerName = providerName,
                            methodIndex = methodIndex,
                            authorization = auth,
                            connectionGeneration = scope.connectionGeneration,
                            configurationRevision = scope.revision,
                            fallbackFromHeadless = false,
                        ),
                        isSaving = false
                    )
                }
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start provider oauth", e)
                val proxyHint = recordOauthFailure("authorize", providerId, methodIndex, e)
                if (!current()) return@launch
                _uiState.update {
                    it.copy(
                        isSaving = false,
                        error = e.message ?: "Failed to start OAuth",
                        oauthProxyHint = proxyHint,
                    )
                }
            }
        }
    }

    fun completeProviderOauth(code: String?) {
        if (!isServerConnected()) return
        val pending = _uiState.value.pendingOauth ?: return
        // Prevent duplicate calls while already in progress
        if (_uiState.value.isSaving) return
        val scope = readScope()
        if (scope.connectionGeneration != pending.connectionGeneration || scope.revision != pending.configurationRevision) return
        val token = providerAuthGuard.begin()
        fun operationCurrent() = providerAuthGuard.isCurrent(token) && isCurrent(scope)
        fun current() = operationCurrent() && _uiState.value.pendingOauth === pending
        // Set isSaving synchronously before launching coroutine to prevent race
        _uiState.update { it.copy(isSaving = true, error = null) }
        viewModelScope.launch {
            var acknowledged = false
            try {
                val oauthCode = if (pending.authorization.method == "code") code?.trim()?.ifEmpty { null } else null
                if (BuildConfig.DEBUG) Log.d(TAG, "completeProviderOauth: calling callback for ${pending.providerId}, method=${pending.methodIndex}")
                val completed = api.completeProviderOauth(conn, pending.providerId, pending.methodIndex, oauthCode)
                if (!current()) return@launch
                if (!completed) {
                    // Some server builds complete auth out-of-band and callback can return non-success.
                    // Refresh provider catalog before surfacing an error.
                    val catalog = api.listProviderCatalog(conn)
                    if (!current()) return@launch
                    val config = api.getGlobalConfig(conn)
                    if (!current()) return@launch
                    _providerCatalog.value = catalog.all
                    _providerConnected.value = catalog.connected.toSet()
                    _config.value = config
                    if (pending.providerId in catalog.connected) {
                        _uiState.update { it.copy(pendingOauth = null) }
                        rebuildUi()
                        return@launch
                    }
                    _uiState.update { it.copy(isSaving = false, error = "Failed to complete OAuth") }
                    return@launch
                }
                acknowledged = true
                _uiState.update { it.copy(pendingOauth = null) }
                val disabled = _config.value.disabledProviders.toSet() - pending.providerId
                if (!_config.value.readOnly) api.updateGlobalConfig(conn, ServerConfigPatch(disabledProviders = disabled.toList().sorted()))
                if (!operationCurrent()) return@launch
                val config = api.getGlobalConfig(conn)
                if (!operationCurrent()) return@launch
                _config.value = config
                if (pending.providerId in config.disabledProviders) {
                    _uiState.update { it.copy(providerPostAuthError = true) }
                    return@launch
                }
                loadProviders()
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) {
                if (acknowledged) {
                    Log.e(TAG, "Failed to update provider configuration after OAuth", e)
                    if (operationCurrent()) _uiState.update { it.copy(providerPostAuthError = true) }
                } else {
                    Log.e(TAG, "Failed to complete provider oauth", e)
                    val proxyHint = recordOauthFailure("callback", pending.providerId, pending.methodIndex, e)
                    if (current()) _uiState.update {
                        it.copy(error = e.message ?: "Failed to complete OAuth", oauthProxyHint = proxyHint)
                    }
                }
            } finally {
                if (providerAuthGuard.isCurrent(token) && isCurrent(scope)) _uiState.update { it.copy(isSaving = false) }
            }
        }
    }

    fun cancelProviderOauth() {
        cancelProviderAuth()
        _uiState.update { it.copy(pendingOauth = null) }
    }

    fun cancelProviderAuth() {
        providerAuthGuard.invalidate()
        _uiState.update { it.copy(isSaving = false, error = null, oauthProxyHint = false) }
    }

    fun clearError() {
        _uiState.update { it.copy(error = null, oauthProxyHint = false, providerPostAuthError = false,
            accountMutationAcknowledged = false) }
    }

    fun activateProviderAccount(credential: ServerCredential, scope: ProviderAccountScope) =
        mutateProviderAccount(credential, scope) { canMutate -> api.activateCredential(conn, credential.id, canMutate) }

    fun removeProviderAccount(credential: ServerCredential, scope: ProviderAccountScope, onAcknowledged: () -> Unit = {}) =
        mutateProviderAccount(credential, scope, onAcknowledged) { canMutate -> api.removeCredential(conn, credential.id, canMutate) }

    fun renameProviderAccount(credential: ServerCredential, scope: ProviderAccountScope, label: String, onAcknowledged: () -> Unit) {
        if (label.isBlank()) return
        mutateProviderAccount(credential, scope, onAcknowledged) { canMutate ->
            api.renameCredential(conn, credential.id, label.trim(), canMutate)
        }
    }

    private fun mutateProviderAccount(
        credential: ServerCredential,
        scope: ProviderAccountScope,
        onAcknowledged: () -> Unit = {},
        mutation: suspend (() -> Boolean) -> Unit,
    ) {
        val state = _uiState.value
        if (state.isLoading || state.isSaving || !state.usesIntegrationCatalog || !isProviderAccountScopeCurrent(scope) ||
            state.accountGroups.none { group -> group.integrationId == credential.integrationId &&
                group.accounts.any { it.id == credential.id } }) return
        val read = readScope()
        _uiState.update { it.copy(isSaving = true, error = null, accountMutationAcknowledged = false) }
        viewModelScope.launch {
            try {
                if (!isCurrent(read) || accountScope() != scope) return@launch
                mutation { isCurrent(read) && ServerProtocolRegistry.knownProtocol(conn) == ServerProtocol.V2 }
                currentCoroutineContext().ensureActive()
                if (!isCurrent(read)) return@launch
                _uiState.update { it.copy(accountMutationAcknowledged = true) }
                onAcknowledged()
                // No model/provider config writes: switching an account preserves the user's selection.
                loadProviders()
                loadConfig()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                Log.e(TAG, "Provider account operation failed", java.io.IOException(e.javaClass.simpleName))
                if (isCurrent(read)) _uiState.update { it.copy(error = "Account operation failed") }
            } finally {
                if (isCurrent(read)) _uiState.update { it.copy(isSaving = false) }
            }
        }
    }

    fun refreshProviderSettings() {
        clearError()
        loadConfig()
        loadProviders()
    }

    private suspend fun recordOauthFailure(
        stage: String,
        providerId: String,
        methodIndex: Int,
        error: Exception,
    ): Boolean {
        val isLocal = conn.baseUrl == LocalServerManager.LOCAL_SERVER_URL
        val proxyEnabled = settingsRepository.localProxyEnabled.first()
        val proxyConfigured = proxyEnabled && settingsRepository.localProxyUrl.first().isNotBlank()
        val statusCode = (error as? ProviderAuthException)?.statusCode
        val message = error.message ?: error::class.simpleName.orEmpty()
        val proxyHint = shouldSuggestLocalProxy(isLocal, proxyConfigured, statusCode, message)
        try {
            diagnosticLogRepository.record(
                level = "ERROR",
                category = "Provider OAuth",
                message = message,
                details = mapOf(
                    "stage" to stage,
                    "provider" to providerId,
                    "methodIndex" to methodIndex.toString(),
                    "server" to if (isLocal) "local" else "remote",
                    "httpStatus" to (statusCode?.toString() ?: "unknown"),
                    "localProxyEnabled" to proxyEnabled.toString(),
                    "localProxyConfigured" to proxyConfigured.toString(),
                    "missingProxyLikely" to proxyHint.toString(),
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to record provider OAuth diagnostic", e)
        }
        return proxyHint
    }

    fun disconnectProvider(providerId: String) {
        if (!isServerConnected() || _uiState.value.isSaving || _uiState.value.usesIntegrationCatalog) return
        val scope = readScope()
        _uiState.update { it.copy(isSaving = true, error = null) }
        viewModelScope.launch {
            try {
                // The V2 compatibility disconnect deletes every account. It must never be used by this UI.
                if (api.serverProtocol(conn) != ServerProtocol.V1 || !isCurrent(scope)) return@launch
                if (BuildConfig.DEBUG) Log.d(TAG, "disconnectProvider: calling DELETE /auth/$providerId")
                val removed = api.removeProviderAuth(conn, providerId)
                if (!isCurrent(scope)) return@launch
                if (BuildConfig.DEBUG) Log.d(TAG, "disconnectProvider: removed=$removed")
                if (!removed) {
                    _uiState.update { it.copy(isSaving = false, error = "Failed to disconnect provider") }
                    return@launch
                }

                val disposed = runCatching { api.disposeGlobal(conn) }.getOrElse { false }
                if (!isCurrent(scope)) return@launch
                if (BuildConfig.DEBUG) Log.d(TAG, "disconnectProvider: disposed=$disposed")

                // Optimistically remove from connected set before reload
                _providerConnected.update { it - providerId }
                rebuildUi()
                loadProviders()

                if (!disposed) {
                    _uiState.update { it.copy(error = "Provider credentials removed, but failed to refresh server instance") }
                }
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to disconnect provider", e)
                if (isCurrent(scope)) _uiState.update { it.copy(error = e.message ?: "Failed to disconnect provider") }
            } finally {
                if (isCurrent(scope)) _uiState.update { it.copy(isSaving = false) }
            }
        }
    }

    fun setDefaultModel(model: String?) {
        if (!isServerConnected() || _config.value.readOnly) return
        viewModelScope.launch {
            updateConfigPatch(ServerConfigPatch(model = model))
        }
    }

    fun setSmallModel(model: String?) {
        if (!isServerConnected() || _config.value.readOnly) return
        viewModelScope.launch {
            updateConfigPatch(ServerConfigPatch(smallModel = model))
        }
    }

    fun setDefaultAgent(agent: String?) {
        if (!isServerConnected() || _config.value.readOnly) return
        viewModelScope.launch {
            updateConfigPatch(ServerConfigPatch(defaultAgent = agent))
        }
    }

    private suspend fun updateConfigPatch(patch: ServerConfigPatch) {
        if (!isServerConnected() || _config.value.readOnly) return
        val before = _config.value
        try {
            api.updateGlobalConfig(conn, patch)
            _config.value = api.getGlobalConfig(conn)
            rebuildUi()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to update config", e)
            _config.value = before
            _uiState.update { it.copy(error = e.message ?: "Failed to update config") }
            rebuildUi()
        }
    }

    fun setModelVisible(providerId: String, modelId: String, visible: Boolean) {
        viewModelScope.launch {
            settingsRepository.setModelVisibility(serverId, providerId, modelId, visible)
        }
    }

    private fun rebuildUi() {
        val hidden = _hiddenModels.value
        val disabled = _config.value.disabledProviders.toSet()

        val providerSource = if (_providerCatalog.value.isNotEmpty()) _providerCatalog.value else _allProviders.value
        val providerToggles = providerSource
            .map {
                ProviderToggle(
                    providerId = it.id,
                    providerName = it.name.ifEmpty { it.id },
                    source = it.source,
                    connected = (it.id in _providerConnected.value) && (it.id !in disabled),
                    hasPaidModels = it.models.values.any { model -> (model.cost?.input ?: 0.0) > 0.0 },
                    enabled = it.id !in disabled,
                    integrationId = it.integrationId,
                )
            }
            .sortedWith(
                compareByDescending<ProviderToggle> { it.connected }
                    .thenBy { it.providerName.lowercase() }
            )

        val modelOptions = _allProviders.value
            .filter { it.id !in disabled }
            .flatMap { provider ->
                provider.models.values
                    .filter { modelVisible(hidden, provider.id, it) }
                    .map { model ->
                    ModelOption(
                        key = "${provider.id}/${model.id}",
                        label = "${provider.name.ifEmpty { provider.id }} / ${model.name}"
                    )
                    }
            }
            .sortedBy { it.label.lowercase() }

        val agentOptions = _agents.value
            .filter { it.mode != "subagent" && !it.hidden }
            .map { it.name }
            .distinct()
            .sorted()

        val groups = _allProviders.value
            .mapNotNull { provider ->
                val models = provider.models.values
                    .sortedBy { it.name.lowercase() }
                    .map { model ->
                        ModelToggle(
                            modelId = model.id,
                            modelName = model.name,
                            visible = modelVisible(hidden, provider.id, model)
                        )
                    }
                if (models.isEmpty()) return@mapNotNull null
                ModelGroup(
                    providerId = provider.id,
                    providerName = provider.name.ifEmpty { provider.id },
                    models = models
                )
            }
            .sortedBy { it.providerName.lowercase() }

        _uiState.update {
            it.copy(
                serverName = serverName,
                providers = providerToggles,
                modelOptions = modelOptions,
                agentOptions = agentOptions,
                selectedModel = _config.value.model,
                selectedSmallModel = _config.value.smallModel,
                selectedDefaultAgent = _config.value.defaultAgent,
                readOnly = _config.value.readOnly,
                groups = groups,
                authMethods = _authMethods.value,
                pendingOauth = it.pendingOauth,
                isSaving = it.isSaving,
                error = it.error
            )
        }
    }

    private fun modelVisible(hidden: Set<String>, providerId: String, model: ProviderModel): Boolean {
        return "$providerId:${model.id}" !in hidden
    }

}
