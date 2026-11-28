package dev.minios.ocremote.ui.screens.home

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.IBinder
import dev.minios.ocremote.logging.AppLogger as Log
import androidx.annotation.StringRes
import dev.minios.ocremote.BuildConfig
import dev.minios.ocremote.R
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerAuthenticationException
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerHealthHttpException
import dev.minios.ocremote.data.repository.LocalServerManager
import dev.minios.ocremote.data.repository.LocalRuntimeActionException
import dev.minios.ocremote.data.repository.LocalRuntimeActionFailure
import dev.minios.ocremote.data.repository.LocalRuntimeCommands
import dev.minios.ocremote.data.repository.LocalRuntimeProbeException
import dev.minios.ocremote.data.repository.localRuntimeFailureDiagnostic
import dev.minios.ocremote.data.repository.LocalRuntimeLaunchConfiguration
import dev.minios.ocremote.data.repository.LocalStartOutcome
import dev.minios.ocremote.data.repository.LocalStartVerification
import dev.minios.ocremote.data.repository.verifyLocalRuntimeStart
import dev.minios.ocremote.data.repository.withLocalRuntimeStartDeadline
import dev.minios.ocremote.data.repository.verifyLocalRuntimeStop
import dev.minios.ocremote.data.repository.LocalStopOutcome
import dev.minios.ocremote.domain.model.LocalRuntimeControlState
import dev.minios.ocremote.domain.model.LocalRuntimeInstallation
import dev.minios.ocremote.domain.model.LocalRuntimeMaintenance
import dev.minios.ocremote.domain.model.LocalRuntimeProbeFailure
import dev.minios.ocremote.domain.model.LocalServerChannel
import dev.minios.ocremote.data.repository.ServerRepository
import dev.minios.ocremote.data.repository.ServerProfileRevision
import dev.minios.ocremote.data.repository.SavedServerRegistry
import dev.minios.ocremote.data.repository.savedProfileRevision
import dev.minios.ocremote.data.repository.shareHomeRegistry
import dev.minios.ocremote.data.repository.normalizeServerUrl
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.data.repository.DiagnosticLogRepository
import dev.minios.ocremote.data.repository.ServerEventStore
import dev.minios.ocremote.data.repository.ServerConnectionCommands
import dev.minios.ocremote.data.repository.StaleServerProfileException
import dev.minios.ocremote.data.update.UpdateRepository
import dev.minios.ocremote.data.update.UpdateState
import dev.minios.ocremote.data.update.AvailableUpdate
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.domain.model.LocalRuntimePresence
import dev.minios.ocremote.domain.model.hasSameConnectionIdentity
import dev.minios.ocremote.distribution.DistributionPolicy
import dev.minios.ocremote.service.AndroidServerConnectionCommands
import dev.minios.ocremote.service.OpenCodeConnectionService
import dev.minios.ocremote.service.CONFIGURATION_ADMISSION_TIMEOUT_MS
import dev.minios.ocremote.ui.screens.chat.ServerTerminalRegistry
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import javax.inject.Inject

private const val TAG = "HomeViewModel"
private const val LOCAL_SERVER_NAME = "Local OpenCode"
private const val ADMISSION_ACK_TIMEOUT_MS = CONFIGURATION_ADMISSION_TIMEOUT_MS + 5_000L
private const val DISCONNECT_ACK_TIMEOUT_MS = 5_000L

enum class LocalRuntimeStatus {
    Unavailable,
    NeedsSetup,
    Stopped,
    Starting,
    Stopping,
    Running,
    Error,
}

data class HomeUiState(
    val servers: List<ServerConfig> = emptyList(),
    val connectedServerIds: Set<String> = emptySet(),
    val serverSettingsReadyIds: Set<String> = emptySet(),
    val connectingServerIds: Set<String> = emptySet(),
    val connectionErrors: Map<String, String> = emptyMap(),
    val isLoading: Boolean = true,
    val termuxInstalled: Boolean = false,
    val localControl: LocalRuntimeControlState = LocalRuntimeControlState(),
    val localControlMessage: String? = null,
    val localControlOutcomeMessage: String? = null,
    val localControlIssue: dev.minios.ocremote.domain.model.LocalRuntimeIssue? = null,
    val localControlOutcomeIsError: Boolean = false,
    val localCheckRequested: Boolean = false,
    val localCheckedAtMillis: Long? = null,
    val localAvailableBytes: Long? = null,
    val localResidentBytes: Long? = null,
    val localProbeFailure: LocalRuntimeProbeFailure? = null,
    val localLaunchRevision: Long = 0,
    val localRuntimeStatus: LocalRuntimeStatus = LocalRuntimeStatus.Unavailable,
    val localRuntimeMessage: String? = null,
    val showLocalRuntime: Boolean = true,
    val localProxyEnabled: Boolean = false,
    val localProxyUrl: String = "",
    val localProxyNoProxy: String = LocalServerManager.DEFAULT_NO_PROXY_LIST,
    val localServerAllowLan: Boolean = false,
    val localServerUsername: String = "",
    val localServerPassword: String = "",
    val localServerRunInBackground: Boolean = true,
    val localServerAutoStart: Boolean = false,
    val localServerStartupTimeoutSec: Int = 30,
    val updateState: UpdateState = UpdateState.Idle,
    val hasFavoriteSessions: Boolean? = null,
    val backgroundWakeLockEnabled: Boolean = false,
)

@HiltViewModel
class HomeViewModel @Inject constructor(
    application: Application,
    private val serverRepository: ServerRepository,
    private val api: OpenCodeApi,
    private val localServerManager: LocalServerManager,
    private val settingsRepository: SettingsRepository,
    private val diagnosticLogRepository: DiagnosticLogRepository,
    private val updateRepository: UpdateRepository,
    private val eventReducer: ServerEventStore,
    private val connectionCommands: ServerConnectionCommands,
) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(HomeUiState().let { initial ->
        val termuxInstalled = dev.minios.ocremote.distribution.DistributionPolicy.LOCAL_RUNTIME && localServerManager.isTermuxInstalled()
        val snapshot = localServerManager.observations.snapshot.takeIf { termuxInstalled }
        initial.copy(
            termuxInstalled = termuxInstalled,
            localCheckedAtMillis = localServerManager.observations.checkedAtMillis.takeIf { termuxInstalled },
            localAvailableBytes = snapshot?.availableBytes,
            localResidentBytes = snapshot?.residentBytes,
            localControl = initial.localControl.copy(installed = snapshot?.installation ?: LocalRuntimeInstallation(),
                processState = snapshot?.runningState ?: "unknown"),
            localRuntimeStatus = when {
                snapshot?.runningState in listOf("owned", "running") -> LocalRuntimeStatus.Running
                snapshot != null -> LocalRuntimeStatus.Stopped
                termuxInstalled && localServerManager.observations.hasObservation -> LocalRuntimeStatus.Error
                else -> LocalRuntimeStatus.Unavailable
            },
        )
    })
    val uiState: StateFlow<HomeUiState> = _uiState.asStateFlow()
    internal val savedServerRegistry = serverRepository.savedServerRegistry.shareHomeRegistry(viewModelScope)

    private val serverForm = ServerFormController(
        scope = viewModelScope,
        persist = ::persistServer,
        // Persistence exceptions can include serialized connection credentials. Keep logs and UI generic.
        logFailure = { Log.e(TAG, "Failed to save server", IllegalStateException(it.javaClass.simpleName)) },
    )
    val serverFormState = serverForm.state

    private var serviceBinder: OpenCodeConnectionService.LocalBinder? = null
    private var sseObserverJob: Job? = null
    private val serverSettingsCheckJobs = mutableMapOf<String, Job>()
    private val connectionAttemptJobs = mutableMapOf<String, Job>()
    private val connectionAttempts = HomeConnectionAttempts()
    private var localAutoStartTriggered: Boolean
        get() = localServerManager.observations.autoStartConsumed
        set(value) { localServerManager.observations.autoStartConsumed = value }
    private var localControlJob: Job? = null
    private var localSettingsReady = false
    private val localSettingsLoaded = CompletableDeferred<Unit>()
    private val _savedLocalConnect = MutableStateFlow<ServerProfileRevision?>(null)
    internal val savedLocalConnect = _savedLocalConnect.asStateFlow()
    private var forceLocalInspection = false
    private var inspectLocalMemory = false
    private val localLifecycle: LocalRuntimeLifecycle = LocalRuntimeLifecycle(viewModelScope) { localRefresh.drain() }
    private var localStartAttemptId: String? = null
    private var localUnconfirmedStartAttemptId: String? = null
    private var localClientAutoConnectProfile: ServerProfileRevision? = null
    private val localRefresh: LocalRuntimeRefreshQueue = LocalRuntimeRefreshQueue(
        scope = viewModelScope,
        allowed = { !localLifecycle.isActive && !_uiState.value.localControl.busy },
        refresh = { refreshLocalRuntimeObservation() },
        finished = { _uiState.update { it.copy(localControl = it.localControl.copy(checking = false), localCheckRequested = false) } },
    )

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            serviceBinder = service as? OpenCodeConnectionService.LocalBinder
            restoreConnectionStateFromService()
            observeServiceConnectionState()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            serviceBinder = null
            sseObserverJob?.cancel()
            sseObserverJob = null
            serverSettingsCheckJobs.values.forEach { it.cancel() }
            serverSettingsCheckJobs.clear()
            _uiState.update {
                it.copy(
                    connectedServerIds = emptySet(),
                    connectingServerIds = connectingIds(),
                    serverSettingsReadyIds = emptySet(),
                )
            }
        }
    }

    init {
        viewModelScope.launch {
            settingsRepository.backgroundWakeLock.collect { enabled ->
                _uiState.update { it.copy(backgroundWakeLockEnabled = enabled) }
            }
        }
        loadServers()
        AndroidServerConnectionCommands.bindForObservation(application, serviceConnection)
        observeSettings()
        observeFavoriteSessions()
        viewModelScope.launch {
            updateRepository.state.collect { state -> _uiState.update { it.copy(updateState = state) } }
        }
    }

    private fun observeSettings() {
        viewModelScope.launch {
            settingsRepository.localRuntimeLaunchConfiguration.distinctUntilChanged().collect { config ->
                updateLocalLaunchSettings { state -> state.copy(
                    localControl = state.localControl.copy(selected = config.channel),
                    localProxyEnabled = config.proxyEnabled,
                    localProxyUrl = config.proxyUrl,
                    localProxyNoProxy = config.noProxy,
                    localServerAllowLan = config.allowLan,
                    localServerUsername = config.username,
                    localServerPassword = config.password,
                    localServerRunInBackground = config.background,
                    localServerStartupTimeoutSec = config.timeoutSec,
                ) }
                localSettingsReady = true
                localSettingsLoaded.complete(Unit)
                refreshLocalRuntimeState()
            }
        }
        viewModelScope.launch {
            settingsRepository.showLocalRuntime.collect { enabled ->
                _uiState.update { it.copy(showLocalRuntime = enabled) }
            }
        }
        viewModelScope.launch {
            settingsRepository.localServerAutoStart.collect { enabled ->
                _uiState.update { it.copy(localServerAutoStart = enabled) }
            }
        }
    }

    private fun updateLocalLaunchSettings(change: (HomeUiState) -> HomeUiState) {
        _uiState.update { before -> updateLocalLaunchConfiguration(before, change) }
    }

    private fun invalidatePendingLocalStart() {
        if (localStartAttemptId != null) _uiState.update { it.copy(localLaunchRevision = it.localLaunchRevision + 1) }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun observeFavoriteSessions() {
        viewModelScope.launch {
            savedServerRegistry.filterIsInstance<SavedServerRegistry.Available>().map { it.profiles }.flatMapLatest { servers ->
                if (servers.isEmpty()) {
                    flowOf(false)
                } else {
                    combine(servers.map { settingsRepository.favoriteSessionIds(it.id) }) { favoritesByServer ->
                        favoritesByServer.any(List<String>::isNotEmpty)
                    }
                }
            }.collect { hasFavorites ->
                _uiState.update { it.copy(hasFavoriteSessions = hasFavorites) }
            }
        }
    }

    /**
     * Restore connected state from the already-running service.
     */
    private fun restoreConnectionStateFromService() {
        val service = serviceBinder?.getService() ?: return
        val ids = service.connectedServerIds.value
        if (ids.isNotEmpty()) {
            if (BuildConfig.DEBUG) Log.d(TAG, "Restoring connected state from service: serverIds=$ids")
            _uiState.update { it.copy(connectedServerIds = ids, connectingServerIds = connectingIds()) }
        }
    }

    /**
     * Observe connectedServerIds and connectingServerIds from the service.
     */
    private fun observeServiceConnectionState() {
        sseObserverJob?.cancel()
        val service = serviceBinder?.getService() ?: return
        sseObserverJob = viewModelScope.launch {
            launch {
                service.connectedServerIds.collect { ids ->
                    if (BuildConfig.DEBUG) Log.d(TAG, "Service connected server IDs changed: $ids")
                    _uiState.update {
                        it.copy(
                            connectedServerIds = ids,
                            connectingServerIds = connectingIds(),
                            serverSettingsReadyIds = it.serverSettingsReadyIds.intersect(ids),
                            connectionErrors = it.connectionErrors - ids,
                        )
                    }
                    refreshServerSettingsAvailability(ids)
                }
            }
            launch {
                service.connectingServerIds.collect { ids ->
                    if (BuildConfig.DEBUG) Log.d(TAG, "Service connecting server IDs changed: $ids")
                    _uiState.update { state ->
                        state.copy(
                            connectingServerIds = connectingIds(),
                            connectionErrors = state.connectionErrors - ids,
                        )
                    }
                }
            }
        }
    }

    private fun connectingIds(): Set<String> {
        val service = serviceBinder?.getService()
        return connectionAttempts.connectingIds(
            service?.connectingServerIds?.value.orEmpty(),
            service?.connectedServerIds?.value.orEmpty(),
        )
    }

    private fun loadServers() {
        viewModelScope.launch {
            savedServerRegistry.filterIsInstance<SavedServerRegistry.Available>().collect { registry ->
                val servers = registry.profiles
                ServerTerminalRegistry.retireChangedProfiles(_uiState.value.servers, servers)
                _uiState.update { state ->
                    state.copy(
                        servers = servers,
                        isLoading = false,
                        connectionErrors = state.connectionErrors.filterKeys { id ->
                            val previous = state.servers.singleOrNull { it.id == id }
                            val current = servers.singleOrNull { it.id == id }
                            previous != null && current != null &&
                                previous.localConnectionRevision == current.localConnectionRevision &&
                                previous.hasSameConnectionIdentity(current)
                        },
                    )
                }
                refreshServerSettingsAvailability(_uiState.value.connectedServerIds)
            }
        }
    }

    private fun refreshServerSettingsAvailability(connectedIds: Set<String>) {
        // Cancel checks for disconnected servers
        val disconnected = serverSettingsCheckJobs.keys - connectedIds
        disconnected.forEach { id ->
            serverSettingsCheckJobs.remove(id)?.cancel()
        }

        // Start or restart checks for connected servers
        connectedIds.forEach { serverId ->
            serverSettingsCheckJobs.remove(serverId)?.cancel()
            serverSettingsCheckJobs[serverId] = viewModelScope.launch {
                val server = _uiState.value.servers.find { it.id == serverId }
                if (server == null) {
                    _uiState.update { it.copy(serverSettingsReadyIds = it.serverSettingsReadyIds - serverId) }
                    return@launch
                }

                try {
                    val conn = ServerConnection.from(server.url, server.username, server.password)
                    api.getProviders(conn)
                    _uiState.update {
                        it.copy(
                            serverSettingsReadyIds = resolveServerSettingsReadyIds(
                                readyIds = it.serverSettingsReadyIds,
                                connectedIds = it.connectedServerIds,
                                serverId = serverId,
                                probeSucceeded = true,
                            )
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _uiState.update {
                        it.copy(
                            serverSettingsReadyIds = resolveServerSettingsReadyIds(
                                readyIds = it.serverSettingsReadyIds,
                                connectedIds = it.connectedServerIds,
                                serverId = serverId,
                                probeSucceeded = false,
                            )
                        )
                    }
                    if (BuildConfig.DEBUG) Log.d(TAG, "Providers check failed for $serverId: ${e.message}")
                }
            }
        }
    }

    fun showAddServerDialog() {
        serverForm.open()
    }

    fun showEditServerDialog(server: ServerConfig) {
        serverForm.open(server)
    }

    fun hideServerDialog(generation: Long = serverFormState.value.generation) {
        serverForm.close(generation)
    }

    suspend fun redeemPairing(input: String, serverUrl: String): dev.minios.ocremote.data.api.PairingCredentials =
        api.redeemPairingLink(input, serverUrl)

    fun saveServer(
        name: String,
        url: String,
        username: String,
        password: String,
        autoConnect: Boolean,
        formGeneration: Long,
    ) {
        serverForm.submit(formGeneration, ServerFormValues(name, url, username, password, autoConnect))
    }

    private suspend fun persistServer(editingServer: ServerConfig?, values: ServerFormValues) {
        val (name, url, username, password, autoConnect) = values
        if (editingServer != null) {
            val updatedServer = editingServer.copy(
                name = name,
                url = url,
                username = username,
                password = if (password == editingServer.password.orEmpty()) editingServer.password
                    else password.ifEmpty { null },
                autoConnect = autoConnect
            )
            val saved = serverRepository.updateServer(updatedServer, expectedRevision = editingServer.localConnectionRevision)
            if (editingServer.localConnectionRevision != saved.localConnectionRevision ||
                !editingServer.hasSameConnectionIdentity(saved)
            ) {
                ServerTerminalRegistry.retireProfile(editingServer)
                // The service observes the revision and disconnects its old stream. An ID-only
                // Disconnect command here could arrive after the replacement stream is installed.
                retireLocalConnectionAttempt(editingServer.id)
                _uiState.update { it.copy(connectingServerIds = connectingIds()) }
            }
            if (
                normalizeServerUrl(editingServer.url) != normalizeServerUrl(updatedServer.url) ||
                editingServer.username != updatedServer.username
            ) {
                eventReducer.clearForServer(editingServer.id)
            }
        } else {
            serverRepository.addServer(
                url = url,
                username = username,
                password = password,
                name = name,
                autoConnect = autoConnect
            )
        }
    }

    fun deleteServer(serverId: String) {
        viewModelScope.launch {
            val retiredProfiles = _uiState.value.servers.filter { it.id == serverId }
            // Disconnect first if connected or connecting
            if (_uiState.value.connectedServerIds.contains(serverId) ||
                _uiState.value.connectingServerIds.contains(serverId)) {
                disconnectFromServer(serverId)
            }
            serverRepository.deleteServer(serverId)
            retiredProfiles.forEach(ServerTerminalRegistry::retireProfile)
            eventReducer.clearForServer(serverId)
        }
    }

    fun setServerOrder(expectedServerIds: List<String>, serverIds: List<String>) {
        viewModelScope.launch {
            serverRepository.setServerOrder(expectedServerIds, serverIds)
        }
    }

    /**
     * Connect to a specific server. Multiple servers can be connected simultaneously.
     */
    fun connectToServer(serverId: String) {
        val state = _uiState.value
        val server = state.servers.singleOrNull { it.id == serverId } ?: return

        if (serverId in state.connectedServerIds || serverId in state.connectingServerIds ||
            _savedLocalConnect.value?.id == serverId
        ) return

        val attempt = connectionAttempts.begin(serverId)
        connectionAttemptJobs.remove(serverId)?.cancel()
        _uiState.update {
            it.copy(
                connectingServerIds = connectingIds(),
                connectionErrors = it.connectionErrors - serverId
            )
        }

        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                val healthResult = serverRepository.checkHealth(server)
                val current = serverRepository.servers.first().singleOrNull { it.id == serverId }
                if (!connectionAttempts.isCurrent(attempt) || serverId !in _uiState.value.connectingServerIds) return@launch
                if (current == null || current.localConnectionRevision != server.localConnectionRevision ||
                    !current.hasSameConnectionIdentity(server)
                ) return@launch
                if (healthResult.getOrNull()?.healthy != true) {
                    val error = healthResult.exceptionOrNull()
                    val message = when (error) {
                        is ServerAuthenticationException -> s(R.string.home_server_auth_failed)
                        is ServerHealthHttpException -> s(R.string.home_server_health_http_error, error.statusCode)
                        else -> s(R.string.home_server_not_responding)
                    }
                    _uiState.update {
                        it.copy(connectionErrors = it.connectionErrors + (serverId to message))
                    }
                    return@launch
                }
                if (_savedLocalConnect.value?.id == serverId) return@launch
                val admissionFinished = CompletableDeferred<Unit>()
                if (usesManagedLocalConnect(server, DistributionPolicy.LOCAL_RUNTIME)) {
                    val profile = server.savedProfileRevision() ?: return@launch
                    connectionCommands.connectRevision(profile.id, profile.revision) { admissionFinished.complete(Unit) }
                } else {
                    connectionCommands.connect(serverId) { admissionFinished.complete(Unit) }
                }
                // A rejected read may leave the service's connecting flow unchanged. Wait for
                // this command's completion, then let the service own any accepted spinner.
                withTimeoutOrNull(ADMISSION_ACK_TIMEOUT_MS) { admissionFinished.await() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!connectionAttempts.isCurrent(attempt)) return@launch
                _uiState.update { state ->
                    val current = state.servers.singleOrNull { it.id == serverId }
                    state.copy(
                        connectionErrors = if (current != null && current.localConnectionRevision == server.localConnectionRevision &&
                            current.hasSameConnectionIdentity(server)
                        ) state.connectionErrors + (serverId to (e.message ?: "Connection failed")) else state.connectionErrors,
                    )
                }
            } finally {
                if (connectionAttempts.finish(attempt)) {
                    connectionAttemptJobs.remove(serverId)
                    _uiState.update { it.copy(connectingServerIds = connectingIds()) }
                }
            }
        }
        connectionAttemptJobs[serverId] = job
        job.start()
    }

    fun refreshLocalRuntimeState(force: Boolean = false, includeMemory: Boolean = false) {
        if (!dev.minios.ocremote.distribution.DistributionPolicy.LOCAL_RUNTIME) return
        forceLocalInspection = forceLocalInspection || force
        inspectLocalMemory = inspectLocalMemory || includeMemory
        if (!localSettingsReady) return
        localRefresh.request()
    }

    private suspend fun refreshLocalRuntimeObservation() {
        // Keep publication and retry ownership in the serialized refresh queue.
        run observation@ {
            val termuxInstalled = localServerManager.isTermuxInstalled()
            if (!termuxInstalled) {
                localServerManager.observations.invalidate(forgetInstallation = true)
                _uiState.update {
                    it.copy(
                        termuxInstalled = false,
                        localCheckedAtMillis = null,
                        localAvailableBytes = null,
                        localResidentBytes = null,
                        localRuntimeStatus = LocalRuntimeStatus.Unavailable,
                        localRuntimeMessage = null,
                        localProbeFailure = null,
                        localControl = it.localControl.copy(installed = LocalRuntimeInstallation(), runningVersion = null,
                            checking = false, ownedRunning = false, legacyRunning = false, legacyOffline = false, processState = "unknown"),
                    )
                }
                return@observation
            }

            // Package presence is independent of runtime status and launch settings. Publish it
            // before either async probe: a changed configuration can retire their results, but
            // must not leave the initial "Termux missing" value on screen.
            _uiState.update { it.copy(termuxInstalled = true) }
            val captured = _uiState.value
            val force = forceLocalInspection
            if (force || !localServerManager.observations.hasObservation) {
                _uiState.update { it.copy(localControl = it.localControl.copy(checking = true)) }
            }
            val configuration = captured.localLaunchConfiguration()
            fun current(): Boolean = _uiState.value.isCurrentLocalLaunch(captured)
            // Live connectivity does not wait for proot/version discovery.
            val health = localServerManager.healthObservation(
                username = configuration.username.trim().ifBlank { "opencode" },
                password = configuration.password.trim().takeIf { it.isNotBlank() },
            )
            if (!current()) { localRefresh.request(); return@observation }
            if (health.healthy) {
                _uiState.update { it.copy(localRuntimeStatus = LocalRuntimeStatus.Running,
                    localControl = it.localControl.copy(runningVersion = health.version)) }
                val localServer = ensureLocalServerExists(configuration)
                if (!current()) { localRefresh.request(); return@observation }
                connectDiscoveredLocalClient(localServer)
            }
            // Retired health/config observations must not consume an explicit Check (including A→B→A).
            val inspectForced = forceLocalInspection
            val measureMemory = inspectLocalMemory || inspectForced || !localServerManager.observations.hasObservation
            forceLocalInspection = false
            inspectLocalMemory = false
            val inspection = localServerManager.installationObservation(configuration.observationKey(), inspectForced)
            // A timeout does not uninstall OpenCode or retire the last useful disk observation.
            var snapshot = inspection.getOrNull() ?: localServerManager.observations.snapshot
            var processFailure: Throwable? = null
            if (!health.healthy && snapshot?.ownedProcess == null &&
                snapshot?.installation?.presence == dev.minios.ocremote.domain.model.LocalRuntimePresence.PRESENT) {
                // Manual/old-client processes have no controller receipt, even when runtime.sh exists.
                // This only reads /proc. Ordinary Home returns never repeat the proot/version probe.
                val process = localServerManager.legacyProcessState()
                processFailure = process.exceptionOrNull()
                snapshot = snapshot?.copy(runningState = process.getOrDefault("unknown"))
            } else if (health.healthy && snapshot?.ownedProcess == null) {
                snapshot = snapshot?.copy(runningState = "running")
            }
            if (measureMemory && snapshot?.runningState in listOf("owned", "running") && current()) {
                // The existing refresh queue owns cancellation and stale-result guards.
                // This reads /proc only and is never repeated merely for returning Home.
                snapshot = snapshot?.copy(residentBytes = localServerManager.residentMemoryBytes().getOrNull())
            }
            if (!current()) {
                inspectLocalMemory = inspectLocalMemory || measureMemory
                localRefresh.request()
                _uiState.update { it.copy(localControl = it.localControl.copy(checking = false)) }
                return@observation
            }
            snapshot?.let { localServerManager.observations.rememberProcess(it.runningState, it.residentBytes) }
            val observed = snapshot
            if (!health.healthy && observed?.runningState == "stopped") localClientAutoConnectProfile = null
            val fresh = inspection.getOrNull()
            if (observed?.runningState == "stopped" ||
                (localUnconfirmedStartAttemptId != null && fresh?.ownedProcess?.attemptId == localUnconfirmedStartAttemptId)) {
                localUnconfirmedStartAttemptId = null
            }
            _uiState.update { it.copy(
                localProbeFailure = ((inspection.exceptionOrNull() ?: processFailure) as? LocalRuntimeProbeException)?.reason,
                localCheckedAtMillis = localServerManager.observations.checkedAtMillis,
                localAvailableBytes = observed?.availableBytes,
                localResidentBytes = observed?.residentBytes?.takeIf { observed.runningState in listOf("owned", "running") },
                localControl = it.localControl.copy(
                    installed = (observed?.installation ?: LocalRuntimeInstallation()).let {
                        if (localUnconfirmedStartAttemptId != null) it.copy(lifecycleBusy = true) else it
                    },
                    runningVersion = health.version.takeIf { health.healthy },
                    checking = false,
                    ownedRunning = observed?.ownedProcess != null && observed.runningState == "owned",
                    legacyRunning = observed?.ownedProcess == null && (health.healthy || observed?.runningState == "running"),
                    legacyOffline = observed?.runningState == "stopped",
                    processState = observed?.runningState ?: "unknown",
                ),
            ) }
            if (health.healthy || observed?.runningState in listOf("owned", "running")) {
                if (_uiState.value.localControl.ownedRunning) {
                    settingsRepository.setLocalSetupCompleted(true)
                    if (!current()) return@observation
                }
                _uiState.update { it.copy(termuxInstalled = true, localRuntimeStatus = LocalRuntimeStatus.Running,
                    localRuntimeMessage = null,
                ).withLocalControlProbeMessage(when {
                    health.httpStatus in listOf(401, 403) -> s(R.string.local_runtime_auth_failed)
                    !health.healthy -> s(R.string.local_runtime_running_unreachable)
                    else -> null
                }) }
                return@observation
            }
            val recovery = localRuntimeRecovery(snapshot, health)
            if (recovery == LocalRuntimeRecovery.UNAVAILABLE) {
                _uiState.update { it.copy(
                    termuxInstalled = true,
                    localRuntimeStatus = LocalRuntimeStatus.Error,
                    localRuntimeMessage = s(R.string.local_runtime_control_unavailable),
                ) }
                return@observation
            }

            // Preferences are historical hints, never evidence that today's disk is installed.
            val setupDone = recovery == LocalRuntimeRecovery.STOPPED
            _uiState.update {
                it.copy(
                    termuxInstalled = true,
                    localRuntimeStatus = if (setupDone) LocalRuntimeStatus.Stopped else LocalRuntimeStatus.NeedsSetup,
                    localRuntimeMessage = null,
                ).withLocalControlProbeMessage(null)
            }

            if (setupDone && _uiState.value.localControlOutcomeMessage == null && !localAutoStartTriggered &&
                settingsRepository.localServerRunInBackground.first() &&
                settingsRepository.localServerAutoStart.first()
            ) {
                localAutoStartTriggered = true
                if (_uiState.value.localControl.canStart) startLocalServer(getApplication())
            }
        }
    }

    /**
     * Copy the setup command and open Termux so the user can paste it.
     */
    fun setupLocalServer(callerContext: Context) {
        if (!dev.minios.ocremote.distribution.DistributionPolicy.LOCAL_RUNTIME) return
        if (!localServerManager.openTermux(callerContext)) {
            _uiState.update { it.copy(localControlMessage = s(R.string.home_local_error_launch_failed)) }
        }
    }


    fun expectExternalLocalMaintenance() {
        if (dev.minios.ocremote.distribution.DistributionPolicy.LOCAL_RUNTIME) localServerManager.observations.invalidate()
    }

    fun selectLocalChannel(channel: LocalServerChannel) {
        if (!dev.minios.ocremote.distribution.DistributionPolicy.LOCAL_RUNTIME) return
        if (_uiState.value.localControl.busy || _uiState.value.localControl.checking) return
        invalidatePendingLocalStart()
        viewModelScope.launch {
            try {
                settingsRepository.setLocalServerChannel(channel)
            } catch (e: Exception) {
                Log.e(TAG, "Could not save local branch", IllegalStateException(e.javaClass.simpleName))
                _uiState.update { it.copy(localControlMessage = s(R.string.local_runtime_save_failed)) }
            }
        }
    }

    fun checkLocalInstallation() {
        if (!dev.minios.ocremote.distribution.DistributionPolicy.LOCAL_RUNTIME) return
        _uiState.update { it.copy(localCheckRequested = true).withLocalControlOutcome(null) }
        refreshLocalRuntimeState(force = true)
    }

    fun maintainLocalRuntime(action: LocalRuntimeMaintenance, expected: LocalRuntimeControlState, target: LocalServerChannel = expected.installed.channel ?: expected.selected) {
        if (!dev.minios.ocremote.distribution.DistributionPolicy.LOCAL_RUNTIME) return
        if (!localSettingsReady) return
        val current = _uiState.value.localControl
        if (current != expected || !current.allows(action) || action == LocalRuntimeMaintenance.INSTALL) return
        if (action == LocalRuntimeMaintenance.UPDATE && target != current.installed.channel) return
        if (action == LocalRuntimeMaintenance.UPGRADE_V2 &&
            (current.installed.channel != LocalServerChannel.V1 || target != LocalServerChannel.V2)) return
        if (localLifecycle.isActive || localControlJob?.isCompleted == false) return
        localRefresh.cancel()
        _uiState.update { it.copy(localControl = it.localControl.copy(busy = true)).withLocalControlOutcome(null) }
        localControlJob = viewModelScope.launch {
            var stopped = false
            var resumeClients = emptyList<String>()
            try {
                if (action != LocalRuntimeMaintenance.REFRESH_CONTROL) resumeClients = disconnectLocalClients()
                var alreadyCurrent = false
                val success = if (current.usesLegacyControl &&
                    action in listOf(LocalRuntimeMaintenance.UPDATE, LocalRuntimeMaintenance.UPGRADE_V2)) {
                    val installedVersion = checkNotNull(current.installed.version)
                    val version = localServerManager.updateLegacyServer(checkNotNull(current.installed.channel), installedVersion,
                        upgradeToV2 = action == LocalRuntimeMaintenance.UPGRADE_V2).getOrThrow()
                    alreadyCurrent = version == installedVersion
                    true
                } else localServerManager.maintain(action, target)
                stopped = success && !alreadyCurrent && action != LocalRuntimeMaintenance.REFRESH_CONTROL
                if (success && action == LocalRuntimeMaintenance.UPGRADE_V2) settingsRepository.setLocalServerChannel(target)
                _uiState.update { it.copy(
                    // Recheck disk after any outcome: a lost callback is not proof of failure.
                    localControl = it.localControl.copy(
                        runningVersion = if (stopped) null else it.localControl.runningVersion),
                    localRuntimeStatus = if (stopped) LocalRuntimeStatus.Stopped else it.localRuntimeStatus,
                ).withLocalControlOutcome(s(when {
                    alreadyCurrent -> R.string.update_up_to_date
                    success -> R.string.local_runtime_command_done
                    else -> R.string.local_runtime_command_uncertain
                }), isError = !success) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Local maintenance failed: action=${action.name}, channel=${target.name}, " +
                    "reason=${localRuntimeFailureDiagnostic(e)}")
                _uiState.update { it.withLocalControlOutcome(localActionMessage(e),
                    issue = dev.minios.ocremote.data.repository.localRuntimeIssue(e)) }
            } finally {
                _uiState.update { it.copy(localControl = it.localControl.copy(busy = false)) }
                if (!stopped) resumeClients.forEach(::connectToServer)
                refreshLocalRuntimeState(force = true)
            }
        }
    }

    fun cancelLocalControlWait() {
        localRefresh.cancel()
        localControlJob?.cancel()
        _uiState.update { it.copy(
            localControl = it.localControl.copy(busy = false, checking = false),
        ).withLocalControlOutcome(s(R.string.local_runtime_command_uncertain)) }
    }

    internal fun connectSavedLocalProfile(
        expected: ServerConfig,
        callerContext: Context,
        stillRequested: () -> Boolean,
        requestPermission: suspend () -> Boolean,
        onFailure: (String) -> Unit,
    ) {
        if (!usesManagedLocalConnect(expected, DistributionPolicy.LOCAL_RUNTIME)) return
        val profile = expected.savedProfileRevision() ?: return
        if (_savedLocalConnect.value == profile) return
        if (localLifecycle.isActive || _uiState.value.localControl.busy) {
            onFailure(s(R.string.local_runtime_maintenance_unavailable))
            return
        }
        localRefresh.cancel()
        _savedLocalConnect.value = profile
        localLifecycle.launch {
            try {
                var captured: HomeUiState? = null
                var observedSettings: LocalRuntimeLaunchConfiguration? = null
                val message = connectSavedLocalRuntime(
                    isCurrent = {
                        currentSavedLocalProfile(expected, serverRepository.servers.first()) != null &&
                            (captured?.let { _uiState.value.isCurrentLocalLaunch(it) } != false) &&
                            (observedSettings?.let { it == settingsRepository.localRuntimeLaunchConfiguration.first() } != false) &&
                            stillRequested()
                    },
                    observeHealth = { localServerManager.healthObservation(expected.username, expected.password) },
                    termuxInstalled = localServerManager::isTermuxInstalled,
                    requestPermission = {
                        if (withTimeoutOrNull(5_000) { localSettingsLoaded.await() } == null) {
                            throw LocalRuntimeProbeException(LocalRuntimeProbeFailure.UNAVAILABLE)
                        }
                        captured = _uiState.value
                        observedSettings = settingsRepository.localRuntimeLaunchConfiguration.first()
                        stillRequested() && currentSavedLocalProfile(expected, serverRepository.servers.first()) != null &&
                            requestPermission()
                    },
                    inspect = {
                        val config = checkNotNull(captured).localLaunchConfiguration()
                        val fresh = localServerManager.installationObservation(config.observationKey(), force = true).getOrThrow()
                        if (fresh.ownedProcess != null || fresh.installation.presence != LocalRuntimePresence.PRESENT) fresh
                        else fresh.copy(runningState = localServerManager.legacyProcessState().getOrThrow())
                    },
                    start = { snapshot ->
                        _uiState.update { it.copy(localControl = it.localControl.copy(
                            installed = snapshot.installation, processState = snapshot.runningState, runningVersion = null,
                            ownedRunning = false, legacyRunning = false, legacyOffline = true,
                        )) }
                        val started = runLocalServerStart(callerContext, expected, observedSettings, stillRequested)
                        if (started != null) {
                            _savedLocalConnect.value = started.savedProfileRevision()
                            attachVerifiedLocalProfile(started, stillRequested)
                        } else _uiState.value.localControlOutcomeMessage ?: s(R.string.local_runtime_command_uncertain)
                    },
                    attach = { attachVerifiedLocalProfile(expected, stillRequested) },
                    message = { s(it) },
                )
                if (message != null && stillRequested()) onFailure(message)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Saved local connection failed: ${localRuntimeFailureDiagnostic(e)}")
                if (stillRequested()) onFailure(
                    if (e is java.io.IOException) s(R.string.saved_servers_read_unavailable) else localActionMessage(e),
                )
            } finally {
                _savedLocalConnect.value = null
            }
        }
    }

    private suspend fun attachVerifiedLocalProfile(expected: ServerConfig, stillRequested: () -> Boolean = { true }): String? {
        val current = currentSavedLocalProfile(expected, serverRepository.servers.first())
            ?: return s(R.string.session_link_unavailable)
        if (!stillRequested()) return s(R.string.session_link_unavailable)
        val profile = checkNotNull(current.savedProfileRevision())
        // A deferred Home observation must not dispatch a second connection for this same Start.
        localClientAutoConnectProfile = profile
        if (serviceBinder?.getService()?.hasActiveStreamFor(current) == true) return null
        val admission = CompletableDeferred<Boolean>()
        try {
            connectionCommands.connectRevision(profile.id, profile.revision) { admission.complete(it) }
        } catch (e: RuntimeException) {
            Log.e(TAG, "Could not dispatch verified local connection", IllegalStateException(e.javaClass.simpleName))
            return s(R.string.home_server_not_responding)
        }
        return if (withTimeoutOrNull(ADMISSION_ACK_TIMEOUT_MS) { admission.await() } == true) null
        else s(R.string.home_server_not_responding)
    }

    fun startLocalServer(callerContext: Context) {
        if (!DistributionPolicy.LOCAL_RUNTIME) return
        if (!localSettingsReady) return
        if (localLifecycle.isActive || _uiState.value.localControl.busy) return
        if (!_uiState.value.localControl.canStart) {
            _uiState.update { it.withLocalControlOutcome(s(R.string.local_runtime_process_unavailable)) }
            return
        }
        localRefresh.cancel()
        localLifecycle.launch {
            runLocalServerStart(callerContext)?.let { connectDiscoveredLocalClient(it, explicitStart = true) }
        }
    }

    /** Called only by the single local lifecycle owner after permission and installation checks. */
    private suspend fun runLocalServerStart(
        callerContext: Context,
        expectedProfile: ServerConfig? = null,
        expectedSettings: LocalRuntimeLaunchConfiguration? = null,
        stillRequested: () -> Boolean = { true },
    ): ServerConfig? {
        fun profileCurrent(): Boolean = expectedProfile == null || currentSavedLocalProfile(
            expectedProfile, (savedServerRegistry.value as? SavedServerRegistry.Available)?.profiles.orEmpty(),
        ) != null

        var expectedLaunch = expectedSettings
        suspend fun settingsCurrent(): Boolean =
            expectedLaunch?.let { it == settingsRepository.localRuntimeLaunchConfiguration.first() } ?: true

        suspend fun targetCurrent(): Boolean {
            if (expectedProfile != null &&
                currentSavedLocalProfile(expectedProfile, serverRepository.servers.first()) == null
            ) return false
            return settingsCurrent()
        }

        if (!_uiState.value.localControl.canStart) {
            _uiState.update { it.withLocalControlOutcome(s(R.string.local_runtime_process_unavailable)) }
            return null
        }
        if (!targetCurrent() || !stillRequested()) {
            _uiState.update { it.withLocalControlOutcome(s(R.string.session_link_unavailable)) }
            return null
        }
        localAutoStartTriggered = true
        if (_uiState.value.localControl.installed.channel == LocalServerChannel.V2 &&
            _uiState.value.localServerPassword.isBlank()) {
            val before = _uiState.value
            val password = try {
                settingsRepository.ensureLocalV2Password()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Could not prepare V2 authentication", IllegalStateException(e.javaClass.simpleName))
                _uiState.update { it.withLocalControlOutcome(s(R.string.local_runtime_save_failed)) }
                return null
            }
            expectedLaunch = expectedLaunch?.copy(password = password)
            val current = withTimeoutOrNull(5_000) { uiState.first { it.localServerPassword == password } }
            if (current == null || current.localLaunchRevision != before.localLaunchRevision + 1 ||
                current.localLaunchConfiguration() != before.localLaunchConfiguration().copy(password = password) ||
                current.localControl.installed != before.localControl.installed || !targetCurrent() || !stillRequested()
            ) {
                _uiState.update { it.withLocalControlOutcome(s(R.string.local_runtime_maintenance_unavailable)) }
                return null
            }
        }
        val captured = _uiState.value
        if (!captured.localControl.usesLegacyControl) localServerManager.observations.invalidate()
        // Start the installed branch; a previous maintenance choice cannot select another binary.
        val configuration = captured.localLaunchConfiguration().copy(channel = checkNotNull(captured.localControl.installed.channel))
        val attemptId = UUID.randomUUID().toString()
        localStartAttemptId = attemptId
        fun launchCurrent(): Boolean = localStartAttemptId == attemptId && _uiState.value.isCurrentLocalLaunch(captured)
        fun isCurrent(): Boolean = launchCurrent() && profileCurrent() && stillRequested()
        _uiState.update {
            it.copy(
                localRuntimeStatus = LocalRuntimeStatus.Starting,
                localControl = it.localControl.copy(runningVersion = null),
                localRuntimeMessage = null,
            ).withLocalControlOutcome(null)
        }

        return try {
            if (!targetCurrent() || !isCurrent() || !stillRequested()) {
                _uiState.update { it.copy(localRuntimeStatus = LocalRuntimeStatus.Stopped)
                    .withLocalControlOutcome(s(R.string.session_link_unavailable)) }
                return null
            }
            val verification = withLocalRuntimeStartDeadline(configuration.timeoutSec * 1000L) { deadline ->
                if (captured.localControl.usesLegacyControl) {
                    val result = localServerManager.startExistingRuntime(callerContext, configuration,
                        checkNotNull(captured.localControl.installed.version), deadline, ::isCurrent)
                    return@withLocalRuntimeStartDeadline LocalStartVerification(LocalStartOutcome.READY,
                        legacyVersion = result.getOrThrow())
                }
                val acknowledged = localServerManager.startServer(
                    callerContext = callerContext,
                    attemptId = attemptId,
                    proxyUrl = configuration.proxyUrl.trim().takeIf { configuration.proxyEnabled && it.isNotBlank() },
                    noProxyList = configuration.noProxy,
                    hostName = if (configuration.allowLan) "0.0.0.0" else LocalServerManager.DEFAULT_LOCAL_HOST,
                    serverUsername = configuration.username.trim().takeIf { it.isNotBlank() },
                    serverPassword = configuration.password.trim().takeIf { it.isNotBlank() },
                    runInBackground = configuration.background,
                    channel = configuration.channel,
                    deadline = deadline,
                )
                verifyLocalRuntimeStart(
                    attemptId = attemptId,
                    channel = configuration.channel,
                    deadline = deadline,
                    acknowledgement = acknowledged.getOrThrow(),
                    isCurrent = ::isCurrent,
                    observeOwnedProcess = {
                        val snapshot = localServerManager.inspectRuntimeSnapshot(deadline).getOrNull()
                        if (isCurrent()) _uiState.update { it.copy(localControl = it.localControl.copy(
                            installed = snapshot?.installation ?: it.localControl.installed,
                        )) }
                        snapshot?.ownedProcess?.takeUnless { snapshot.installation.lifecycleBusy }
                    },
                    observeHealth = {
                        localServerManager.healthObservation(configuration.username.trim().ifBlank { "opencode" },
                            configuration.password.trim().takeIf { it.isNotBlank() }, deadline)
                    },
                )
            }
            if (!targetCurrent() || !isCurrent() || verification.outcome != LocalStartOutcome.READY) {
                localStartUnconfirmed(
                    if (verification.outcome == LocalStartOutcome.TIMEOUT) s(R.string.local_runtime_start_timeout) else null,
                    verification.issue,
                )
                return null
            }
            if (verification.legacyVersion != null) localServerManager.observations.rememberProcess("running")
            settingsRepository.setLocalSetupCompleted(true)
            if (!targetCurrent() || !isCurrent()) { localStartUnconfirmed(); return null }
            val localServer = if (expectedProfile == null) {
                ensureLocalServerExists(configuration, updateCredentials = true)
            } else {
                serverRepository.updateStartedLocalCredentials(
                    expected = expectedProfile,
                    username = configuration.username.trim().ifBlank { "opencode" },
                    password = configuration.password.trim().takeIf { it.isNotBlank() },
                )
            }
            if (!settingsCurrent() || !launchCurrent() || !stillRequested()) { localStartUnconfirmed(); return null }
            _uiState.update { it.copy(
                termuxInstalled = true,
                localRuntimeStatus = LocalRuntimeStatus.Running,
                localControl = it.localControl.copy(
                    runningVersion = verification.process?.version ?: verification.legacyVersion,
                    ownedRunning = verification.process != null,
                    legacyRunning = verification.legacyVersion != null,
                    legacyOffline = false,
                    processState = if (verification.process != null) "owned" else "running",
                ),
                localRuntimeMessage = null,
            ) }
            localServer
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Local start could not be confirmed: ${localRuntimeFailureDiagnostic(e)}")
            localStartUnconfirmed(localActionMessage(e), dev.minios.ocremote.data.repository.localRuntimeIssue(e))
            null
        } finally {
            if (localStartAttemptId == attemptId) localStartAttemptId = null
            // A normal legacy lifecycle changes process state, not the installed environment.
            if (expectedProfile == null) refreshLocalRuntimeState(
                force = !captured.localControl.usesLegacyControl || _uiState.value.localRuntimeStatus == LocalRuntimeStatus.Error,
            )
        }
    }

    private fun localStartUnconfirmed(message: String? = null, issue: dev.minios.ocremote.domain.model.LocalRuntimeIssue? = null) {
        localUnconfirmedStartAttemptId = localStartAttemptId
        _uiState.update { it.copy(
            localRuntimeStatus = LocalRuntimeStatus.Error,
            localControl = it.localControl.copy(installed = it.localControl.installed.copy(lifecycleBusy = true), runningVersion = null),
            localRuntimeMessage = message ?: s(R.string.local_runtime_command_uncertain),
        ).withLocalControlOutcome(message ?: s(R.string.local_runtime_command_uncertain), issue = issue) }
    }

    private fun connectDiscoveredLocalClient(server: ServerConfig, explicitStart: Boolean = false) {
        val profile = server.savedProfileRevision() ?: return
        if (!explicitStart && localClientAutoConnectProfile == profile) return
        if (_uiState.value.servers.singleOrNull { it.id == profile.id }?.savedProfileRevision() != profile) return
        // Home re-entry/resume can probe the runtime again. Only a new discovery or explicit Start
        // should dispatch; a rejected SSE admission is not a reason to replay on rotation or Back.
        localClientAutoConnectProfile = profile
        connectToServer(profile.id)
    }

    fun stopLocalServer(callerContext: Context) {
        if (!dev.minios.ocremote.distribution.DistributionPolicy.LOCAL_RUNTIME) return
        if (!localSettingsReady) return
        if (localLifecycle.isActive || _uiState.value.localControl.busy) return
        if (!_uiState.value.localControl.canStop) {
            _uiState.update { it.withLocalControlOutcome(s(R.string.local_runtime_process_unavailable)) }
            return
        }
        localRefresh.cancel()
        val captured = _uiState.value
        if (captured.localControl.ownedRunning) localServerManager.observations.invalidate()
        val configuration = captured.localLaunchConfiguration()
        localAutoStartTriggered = true
        fun current(): Boolean = _uiState.value.isCurrentLocalLaunch(captured)
        _uiState.update {
            it.copy(
                localRuntimeStatus = LocalRuntimeStatus.Stopping,
                localControl = it.localControl.copy(processState = "unknown", ownedRunning = false, legacyRunning = false),
                localRuntimeMessage = null,
            ).withLocalControlOutcome(null)
        }

        localLifecycle.launch {
            var stopped = false
            var resumeClients = emptyList<String>()
            try {
                resumeClients = disconnectLocalClients()
                if (!captured.localControl.ownedRunning) {
                    localServerManager.stopLegacyServer(configuration, ::current).getOrThrow()
                    if (current()) {
                        stopped = true
                        localServerManager.observations.rememberProcess("stopped")
                        _uiState.update { it.copy(localRuntimeStatus = LocalRuntimeStatus.Stopped,
                            localControl = it.localControl.copy(runningVersion = null, ownedRunning = false,
                                legacyRunning = false, legacyOffline = true, processState = "stopped"),
                            localRuntimeMessage = null) }
                    } else localStopUnconfirmed()
                    return@launch
                }
                val verification = verifyLocalRuntimeStop(
                    timeoutMs = configuration.timeoutSec.coerceIn(10, 120) * 1000L,
                    isCurrent = ::current,
                    dispatch = {
                        val snapshot = localServerManager.inspectRuntimeSnapshot().getOrNull()
                        val owner = snapshot?.ownedProcess?.takeUnless { snapshot.installation.lifecycleBusy }
                        current() && owner != null && localServerManager.stopServer(callerContext, owner.attemptId).isSuccess
                    },
                    observeSnapshot = { localServerManager.inspectRuntimeSnapshot().getOrNull() },
                    observeHealth = {
                        localServerManager.healthObservation(configuration.username.trim().ifBlank { "opencode" },
                            configuration.password.trim().takeIf { it.isNotBlank() })
                    },
                )
                if (current() && verification.outcome == LocalStopOutcome.STOPPED) {
                    stopped = true
                    _uiState.update { it.copy(
                        localRuntimeStatus = LocalRuntimeStatus.Stopped,
                        localControl = it.localControl.copy(
                            installed = verification.snapshot!!.installation,
                            runningVersion = null, ownedRunning = false, legacyRunning = false, processState = "stopped",
                        ),
                        localRuntimeMessage = null,
                    ) }
                } else {
                    localStopUnconfirmed()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Local stop could not be confirmed: ${localRuntimeFailureDiagnostic(e)}")
                localStopUnconfirmed(localActionMessage(e), dev.minios.ocremote.data.repository.localRuntimeIssue(e))
            } finally {
                if (!stopped && current()) resumeClients.forEach(::connectToServer)
                refreshLocalRuntimeState(force = captured.localControl.ownedRunning)
            }
        }
    }

    /** Close local client streams before a requested Stop; retain active IDs for a failed/no-op operation. */
    private suspend fun disconnectLocalClients(): List<String> {
        val state = _uiState.value
        val local = state.servers.filter(::isManagedLocalEndpoint)
        val resume = local.filter { it.id in state.connectedServerIds || it.id in state.connectingServerIds }.map { it.id }
        val completions = local.map {
            CompletableDeferred<Unit>().also { finished ->
                dispatchDisconnect(it.id) { finished.complete(Unit) }
            }
        }
        // The Android command is asynchronous. Let the service cancel its streams before stopping the process.
        check(withTimeoutOrNull(DISCONNECT_ACK_TIMEOUT_MS) {
            completions.forEach { it.await() }
            true
        } == true) { "Local client disconnection was not acknowledged" }
        return resume
    }

    private fun localStopUnconfirmed(message: String? = null, issue: dev.minios.ocremote.domain.model.LocalRuntimeIssue? = null) {
        _uiState.update { it.copy(
            localRuntimeStatus = LocalRuntimeStatus.Error,
            localControl = it.localControl.copy(processState = "unknown", ownedRunning = false, legacyRunning = false),
            localRuntimeMessage = message ?: s(R.string.local_runtime_command_uncertain),
        ).withLocalControlOutcome(message ?: s(R.string.local_runtime_command_uncertain), issue = issue) }
    }

    private fun localActionMessage(error: Throwable): String {
        if (error is StaleServerProfileException) return s(R.string.session_link_unavailable)
        val issue = dev.minios.ocremote.data.repository.localRuntimeIssue(error)
        if (issue.reason != dev.minios.ocremote.domain.model.LocalRuntimeIssueReason.UNKNOWN) return s(localRuntimeIssueLabel(issue))
        return s(when {
        error is SecurityException -> R.string.local_runtime_probe_permission
        error is LocalRuntimeProbeException -> when (error.reason) {
            LocalRuntimeProbeFailure.PERMISSION_DENIED -> R.string.local_runtime_probe_permission
            LocalRuntimeProbeFailure.TIMEOUT -> R.string.local_runtime_probe_timeout
            LocalRuntimeProbeFailure.COMMAND_REJECTED -> R.string.local_runtime_probe_rejected
            else -> R.string.local_runtime_control_unavailable
        }
        error is LocalRuntimeActionException -> when (error.reason) {
            LocalRuntimeActionFailure.PORT_IN_USE -> R.string.local_runtime_port_in_use
            LocalRuntimeActionFailure.AUTHENTICATION -> R.string.local_runtime_auth_failed
            LocalRuntimeActionFailure.NOT_READY -> R.string.local_runtime_running_unreachable
            LocalRuntimeActionFailure.AMBIGUOUS_PROCESS -> R.string.local_runtime_process_ambiguous
            LocalRuntimeActionFailure.PROCESS_UNAVAILABLE -> R.string.local_runtime_process_unavailable
            LocalRuntimeActionFailure.TIMEOUT -> R.string.local_runtime_start_timeout
            LocalRuntimeActionFailure.START_FAILED -> R.string.home_local_error_launch_failed
            LocalRuntimeActionFailure.UPDATE_FAILED -> R.string.update_prepare_error
            LocalRuntimeActionFailure.INSTALLATION_CHANGED -> R.string.local_runtime_maintenance_unavailable
        }
        else -> R.string.local_runtime_command_uncertain
        })
    }

    fun saveLocalLaunchOptions(proxyEnabled: Boolean, proxyUrl: String, noProxy: String, allowLan: Boolean,
        username: String, password: String, background: Boolean, autoStart: Boolean, timeout: Int) {
        invalidatePendingLocalStart()
        val configuration = _uiState.value.localLaunchConfiguration().copy(proxyEnabled = proxyEnabled,
            proxyUrl = proxyUrl, noProxy = noProxy, allowLan = allowLan, username = username, password = password,
            background = background, timeoutSec = timeout)
        viewModelScope.launch {
            try {
                settingsRepository.setLocalLaunchOptions(configuration, autoStart)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                Log.e(TAG, "Could not save local launch options", IllegalStateException(e.javaClass.simpleName))
                _uiState.update { it.withLocalControlOutcome(s(R.string.local_runtime_save_failed)) }
            }
        }
    }

    fun prepareInstall(release: AvailableUpdate) {
        viewModelScope.launch { updateRepository.prepareInstall(release) }
    }

    fun cancelUpdateDownload() = updateRepository.cancelDownload()
    fun dismissUpdateError() = updateRepository.dismissTransferError()

    fun installerLaunched() {
        updateRepository.markInstallerLaunched()
    }

    fun checkForUpdates() {
        viewModelScope.launch { updateRepository.check(manual = true) }
    }

    private suspend fun ensureLocalServerExists(configuration: LocalRuntimeLaunchConfiguration = _uiState.value.localLaunchConfiguration(),
        updateCredentials: Boolean = false): ServerConfig {
        val desiredUsername = configuration.username.trim().ifBlank { "opencode" }
        val desiredPassword = configuration.password.trim().takeIf { it.isNotBlank() }
        val result = serverRepository.upsertLocalServer(
            url = LocalServerManager.LOCAL_SERVER_URL,
            username = desiredUsername,
            password = desiredPassword,
            defaultName = LOCAL_SERVER_NAME,
            preserveExisting = !updateCredentials,
        )
        result.removedServerIds.forEach { duplicateId ->
            disconnectFromServer(duplicateId)
        }
        return result.server
    }

    private fun s(@StringRes id: Int, vararg args: Any): String =
        getApplication<Application>().getString(id, *args)

    /**
     * Disconnect from a specific server.
     */
    fun disconnectFromServer(serverId: String) {
        try {
            dispatchDisconnect(serverId)
        } catch (e: RuntimeException) {
            Log.e(TAG, "Unable to dispatch server disconnection", e)
            _uiState.update { it.copy(connectingServerIds = connectingIds()) }
        }
    }

    private fun retireLocalConnectionAttempt(serverId: String) {
        connectionAttempts.retire(serverId)
        connectionAttemptJobs.remove(serverId)?.cancel()
    }

    private fun dispatchDisconnect(serverId: String, onProcessed: (() -> Unit)? = null) {
        retireLocalConnectionAttempt(serverId)
        connectionCommands.disconnect(serverId, onProcessed)
        _uiState.update {
            it.copy(
                connectedServerIds = it.connectedServerIds - serverId,
                connectingServerIds = it.connectingServerIds - serverId,
                connectionErrors = it.connectionErrors - serverId,
            )
        }
    }

    override fun onCleared() {
        super.onCleared()
        sseObserverJob?.cancel()
        serverSettingsCheckJobs.values.forEach { it.cancel() }
        serverSettingsCheckJobs.clear()
        connectionAttemptJobs.values.toList().forEach { it.cancel() }
        connectionAttemptJobs.clear()
        try {
            AndroidServerConnectionCommands.unbindFromObservation(getApplication(), serviceConnection)
        } catch (e: Exception) {
            // Service might not be bound
        }
    }
}
