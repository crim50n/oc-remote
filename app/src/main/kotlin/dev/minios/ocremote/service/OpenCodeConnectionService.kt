package dev.minios.ocremote.service

import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.ResultReceiver
import android.os.SystemClock
import dev.minios.ocremote.logging.AppLogger as Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import dev.minios.ocremote.BuildConfig
import dev.minios.ocremote.MainActivity
import dev.minios.ocremote.R
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocol
import dev.minios.ocremote.data.api.ServerProtocolRegistry
import dev.minios.ocremote.data.api.SseClient
import dev.minios.ocremote.data.repository.AssistantReply
import dev.minios.ocremote.data.repository.BackgroundDelivery
import dev.minios.ocremote.data.repository.ServerAuthenticationAttempt
import dev.minios.ocremote.data.repository.ServerEventStore
import dev.minios.ocremote.data.repository.ServerRepository
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.data.repository.SessionUnreadRepository
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.data.repository.isPortableSyncServerUrl
import dev.minios.ocremote.domain.model.SessionStatus
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.SseEvent
import dev.minios.ocremote.ui.screens.chat.ServerTerminalRegistry
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import java.io.IOException
import java.util.Collections
import java.util.Locale
import java.util.UUID
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject

private const val TAG = "OpenCodeService"
private const val NOTIFICATION_CHANNEL_ID = "opencode_connection"
private const val NOTIFICATION_CHANNEL_TASKS_ID = "opencode_tasks"
private const val NOTIFICATION_CHANNEL_TASKS_SILENT_ID = "opencode_tasks_silent"
private const val NOTIFICATION_CHANNEL_PERMISSIONS_ID = "opencode_permissions"
private const val PERSISTENT_NOTIFICATION_ID = 1001
private const val WAKELOCK_TAG = "OpenCodeRemote::SSEConnection"
private const val REQUIRES_USER_CONNECT = "requires_user_connect"
private const val CONNECTION_REQUEST_PREFIX = "requested:"

// Reconnect timing
private const val RECONNECT_BASE_DELAY_MS = 1_000L   // 1 second
private const val RECONNECT_MAX_DELAY_MS = 30_000L   // 30 seconds
private const val RECONNECT_BACKOFF_FACTOR = 2.0
private const val RECOVERY_DEBOUNCE_MS = 5_000L
private const val MAX_RECONCILED_MESSAGE_SESSIONS = 20
internal const val FAILED_CONNECTION_TIMEOUT_MS = 15 * 60 * 1000L

internal fun hasFailedConnectionTimedOut(failureStartedAt: Long, now: Long): Boolean {
    return now - failureStartedAt >= FAILED_CONNECTION_TIMEOUT_MS
}

internal fun sessionsNeedingMessageReconciliation(
    localSessions: Map<String, Session>,
    remoteSessions: List<Session>,
    limit: Int = MAX_RECONCILED_MESSAGE_SESSIONS,
): List<Session> = remoteSessions
    .asSequence()
    .filter { remote ->
        val local = localSessions[remote.id]
        local == null || remote.time.updated > local.time.updated
    }
    .sortedByDescending { it.time.updated }
    .take(limit)
    .toList()

/** Duplicate saved IDs are ambiguous even when their connection details happen to agree. */
internal fun unambiguousSavedProfiles(servers: List<ServerConfig>): Map<String, ServerConfig> =
    servers.groupBy(ServerConfig::id).mapNotNull { (id, matches) ->
        matches.singleOrNull()?.let { id to it }
    }.toMap()

/** Reconciliation is owned by one currently installed SSE job, not just its server ID. */
internal class ServerReconciliationJobs(
    private val scope: CoroutineScope,
    private val lock: Any,
    private val currentSseJob: (String) -> Job?,
) {
    private val jobs = ConcurrentHashMap<String, Job>()

    fun start(serverId: String, expectedSseJob: Job, reconcile: suspend () -> Unit) {
        synchronized(lock) {
            if (currentSseJob(serverId) !== expectedSseJob || !expectedSseJob.isActive) return
            // Register before starting so disconnect can always cancel admitted work.
            val job = scope.launch(start = CoroutineStart.LAZY) { reconcile() }
            jobs.put(serverId, job)?.cancel()
            job.invokeOnCompletion { jobs.remove(serverId, job) }
            job.start()
        }
    }

    fun cancel(serverId: String) = synchronized(lock) { jobs.remove(serverId)?.cancel() }

    fun cancelAll() = synchronized(lock) {
        jobs.values.forEach { it.cancel() }
        jobs.clear()
    }
}

/**
 * Per-server connection state held by the service.
 */
private data class ServerConnectionState(
    val config: ServerConfig,
    val conn: ServerConnection,
    val sseJob: Job,
    val authenticationAttempt: ServerAuthenticationAttempt?,
    val isConnected: Boolean = false,
    val turnAlerts: TurnAlerts = TurnAlerts(),
)

/**
 * Owns OpenCode SSE connections for visible clients and background notification fallback.
 *
 * This service:
 * - Maintains persistent SSE connections to one or more servers simultaneously
 * - Processes events via EventReducer (with serverId tracking)
 * - Shows notifications for task completion and permission requests
 * - Auto-reconnects with exponential backoff on disconnection/error
 * - Optionally holds a single partial WakeLock while any server is connected
 * - Shows an InboxStyle persistent notification summarising connected servers
 * - Groups event notifications by server
 *
 * A push-ready profile keeps its connection intent while backgrounded without
 * keeping its SSE stream or requiring a foreground-service notification.
 */
@AndroidEntryPoint
class OpenCodeConnectionService : Service() {

    override fun attachBaseContext(newBase: Context) {
        val languageCode = SettingsRepository.getStoredLanguage(newBase)
        if (languageCode.isNotEmpty()) {
            val locale = MainActivity.parseLocale(languageCode)
            Locale.setDefault(locale)
            val config = newBase.resources.configuration
            config.setLocale(locale)
            super.attachBaseContext(newBase.createConfigurationContext(config))
        } else {
            super.attachBaseContext(newBase)
        }
    }

    @Inject
    lateinit var api: OpenCodeApi

    @Inject
    lateinit var sseClient: SseClient

    @Inject
    lateinit var eventReducer: ServerEventStore

    @Inject
    lateinit var settingsRepository: SettingsRepository

    @Inject
    lateinit var serverRepository: ServerRepository

    @Inject
    lateinit var serverConnectionStateRepository: ServerConnectionStateRepository

    @Inject
    lateinit var permissionNotifications: PermissionNotifications

    @Inject lateinit var pushTransport: PushTransport
    @Inject lateinit var sessionUnread: SessionUnreadRepository
    @Inject internal lateinit var pushOperations: ConnectionPushOperations
    @Inject internal lateinit var pushAlertsLedger: PushAlertsLedgerStore
    @Inject internal lateinit var sharedAlertCards: SharedAlertCards

    @Inject lateinit var voiceCalls: dev.minios.ocremote.data.voice.VoiceCallRuntime

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var timedOut = false
    private val lifecyclePreferences by lazy { getSharedPreferences(CONNECTION_LIFECYCLE_PREFERENCES, Context.MODE_PRIVATE) }
    private val configurationsReady = CompletableDeferred<Unit>()
    private var acceptedConfigurations: Map<String, ServerConfig> = emptyMap()
    private val acceptedConnectionRevisions = MutableStateFlow<Map<String, String?>>(emptyMap())
    /** Desired profiles include suspended streams, but never a retired saved revision. */
    private val requestedConnections = mutableMapOf<String, ServerConfig>()
    private val requestEpochs = mutableMapOf<String, Any>()
    private val suspendedStreams = mutableSetOf<String>()
    private val intentionallySuspendedJobs = Collections.newSetFromMap(WeakHashMap<Job, Boolean>())
    private val failedStreams = mutableSetOf<String>()
    /** A readiness snapshot by ID must not be used by a replacement before the old target is dropped. */
    private val pendingPushRetirements = mutableMapOf<String, Any>()
    private var appVisible = false
    @Volatile private var backgroundDelivery = BackgroundDelivery.AUTO
    private var latestStartId: Int? = null
    private var keepAliveRequested = false
    private val processLifecycleObserver = object : DefaultLifecycleObserver {
        override fun onStart(owner: LifecycleOwner) = setAppVisible(true)

        override fun onStop(owner: LifecycleOwner) {
            // STOP observers run in reverse order. Let the push observer switch its delivery gate
            // before stopping SSE, and read the current state in case the UI already returned.
            serviceScope.launch(Dispatchers.Main) {
                setAppVisible(owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
            }
        }
    }
    private val foregroundStarts by lazy {
        ForegroundConnectionStarts(serviceScope, this,
            // Only onStartCommand knows which calls used startForegroundService.
            acknowledge = {},
            awaitConfigurations = { configurationsReady.await() },
            accept = { requested ->
                exactSavedConnectionOwner(requested, acceptedConfigurations.values)?.let { server ->
                    timedOut = false
                    lifecyclePreferences.edit().putBoolean(REQUIRES_USER_CONNECT, false)
                        .remove(DISCONNECT_REQUEST_PREFIX + server.id)
                        .apply {
                            if (isPortableSyncServerUrl(server.url) && !server.localConnectionRevision.isNullOrBlank()) {
                                putString(CONNECTION_REQUEST_PREFIX + server.id, server.localConnectionRevision)
                            }
                        }
                        .apply()
                    requestConnection(server)
                    reconcileTransports()
                }
            },
            stopIfIdle = ::settleServiceLifetime,
            onFailure = { Log.e(TAG, "Connection start could not resolve configuration", it) },
        )
    }

    /** All active/pending server connections keyed by serverId. */
    private val connections = ConcurrentHashMap<String, ServerConnectionState>()

    @Volatile
    private var recoveryJob: Job? = null
    private val reconciliationJobs = ServerReconciliationJobs(serviceScope, this) { connections[it]?.sseJob }
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile
    private var backgroundWakeLockEnabled = false
    @Volatile
    private var lastRecoveryAt = 0L
    @Volatile
    private var lastDefaultNetwork: Network? = null
    private lateinit var connectivityManager: ConnectivityManager
    @Volatile
    private var lastPersistentNotificationState: List<Triple<String, String, Boolean>>? = null

    // A delayed dismissal must not reach a replacement service instance or start one.
    private val notificationDismissalAction =
        "dev.minios.ocremote.CONNECTION_NOTIFICATION_DISMISSED.${UUID.randomUUID()}"
    private val notificationDismissalIntent by lazy {
        PendingIntent.getBroadcast(
            this, 0, Intent(notificationDismissalAction).setPackage(packageName)
                .addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY or Intent.FLAG_RECEIVER_FOREGROUND),
            PendingIntent.FLAG_IMMUTABLE,
        )
    }
    private val notificationDismissalReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == notificationDismissalAction) restorePersistentNotification()
        }
    }

    private val wakeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED) {
                val powerManager = getSystemService(POWER_SERVICE) as PowerManager
                if (powerManager.isDeviceIdleMode) return
            }
            recoverConnectionsWithoutWakeLock("device wake")
        }
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val previous = lastDefaultNetwork
            lastDefaultNetwork = network
            if (previous != null && previous != network) {
                recoverConnectionsWithoutWakeLock("default network changed")
            }
        }
    }

    private lateinit var notificationManager: NotificationManager
    private var foregroundStarted: Boolean = false

    /** Observable set of server IDs that are actually connected (SSE stream active). */
    private val _connectedServerIds = MutableStateFlow<Set<String>>(emptySet())
    val connectedServerIds: StateFlow<Set<String>> = _connectedServerIds.asStateFlow()

    /** Observable set of server IDs that are attempting to connect (SSE not yet established or reconnecting). */
    private val _connectingServerIds = MutableStateFlow<Set<String>>(emptySet())
    val connectingServerIds: StateFlow<Set<String>> = _connectingServerIds.asStateFlow()

    inner class LocalBinder : Binder() {
        fun getService(): OpenCodeConnectionService = this@OpenCodeConnectionService
    }

    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.DEBUG) Log.d(TAG, "Service created")

        notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        connectivityManager = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        createNotificationChannels()
        ContextCompat.registerReceiver(
            this, notificationDismissalReceiver, IntentFilter(notificationDismissalAction),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )

        val wakeFilter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(wakeReceiver, wakeFilter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(wakeReceiver, wakeFilter)
        }
        connectivityManager.registerDefaultNetworkCallback(networkCallback)

        timedOut = lifecyclePreferences.getBoolean(REQUIRES_USER_CONNECT, false)
        val processLifecycle = ProcessLifecycleOwner.get().lifecycle
        appVisible = processLifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        processLifecycle.addObserver(processLifecycleObserver)
        serviceScope.launch {
            pushTransport.ready.collect {
                synchronized(this@OpenCodeConnectionService) { reconcileTransports() }
            }
        }
        serviceScope.launch {
            settingsRepository.backgroundDelivery.collect { backgroundDelivery = it }
        }
        serviceScope.launch {
            settingsRepository.backgroundWakeLock.collect { enabled ->
                synchronized(this@OpenCodeConnectionService) {
                    if (backgroundWakeLockEnabled == enabled) return@collect
                    backgroundWakeLockEnabled = enabled
                    updateWakeLock()
                }
                Log.i(TAG, "Background WakeLock ${if (enabled) "enabled" else "disabled"}")
            }
        }
        serviceScope.launch {
            connectedServerIds.collect {
                synchronized(this@OpenCodeConnectionService) {
                    serverConnectionStateRepository.updateConnectedServerIds(_connectedServerIds.value)
                }
            }
        }
        serviceScope.launch {
            connectingServerIds.collect {
                synchronized(this@OpenCodeConnectionService) {
                    serverConnectionStateRepository.updateConnectingServerIds(_connectingServerIds.value)
                }
            }
        }
        serviceScope.launch {
            serverRepository.observedServers.collect { servers ->
                synchronized(this@OpenCodeConnectionService) {
                    val currentConfigurations = unambiguousSavedProfiles(servers)
                    ServerTerminalRegistry.retireChangedProfiles(
                        acceptedConfigurations.values, currentConfigurations.values,
                    )
                    val previousConfigurations = acceptedConfigurations
                    acceptedConfigurations = currentConfigurations
                    serverConnectionStateRepository.updateConfigurations(acceptedConfigurations.values.toList())
                    previousConfigurations.values.forEach { previous ->
                        if (exactSavedConnectionOwner(previous, currentConfigurations.values) == null) {
                            retireConfiguration(previous.id)
                        }
                    }
                    if (!configurationsReady.isCompleted && !timedOut) {
                        acceptedConfigurations.values.filter { server ->
                            restoresConnectionIntent(
                                server,
                                lifecyclePreferences.getString(CONNECTION_REQUEST_PREFIX + server.id, null),
                                lifecyclePreferences.getBoolean(DISCONNECT_REQUEST_PREFIX + server.id, false),
                            )
                        }.forEach(::requestConnection)
                    }
                    acceptedConnectionRevisions.value = acceptedConfigurations.mapValues { it.value.localConnectionRevision }
                    configurationsReady.complete(Unit)
                    reconcileTransports()
                }
            }
        }
    }

    @Synchronized
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        val action = intent?.action
        if (action == ACTION_KEEP_ALIVE) keepAliveRequested = false
        val serverId = when (action) {
            ACTION_CONNECT, ACTION_DISCONNECT -> intent?.getStringExtra(EXTRA_SERVER_ID)
            else -> null
        }
        // A startForegroundService call must be acknowledged even if this command is rejected.
        if (intent?.getBooleanExtra(EXTRA_FOREGROUND_START, false) == true) {
            try {
                ensureForegroundStarted()
            } catch (e: IllegalStateException) {
                // Promotion can still be denied if the app loses its exemption before delivery.
                if (stopSelfResult(startId)) latestStartId = null
                Log.w(TAG, "Unable to acknowledge foreground service start", e)
            }
        }
        if (timedOut && action != ACTION_CONNECT && action != ACTION_DISCONNECT && action != ACTION_EXIT) {
            foregroundStarts.finishIfIdle()
            return START_NOT_STICKY
        }
        if (BuildConfig.DEBUG) Log.d(TAG, "Service started, action=$action")

        @Suppress("DEPRECATION")
        val completion = when (action) {
            ACTION_CONNECT, ACTION_DISCONNECT -> intent?.getParcelableExtra<ResultReceiver>(EXTRA_COMMAND_COMPLETED)
            else -> null
        }
        when (action) {
            ACTION_EXIT -> {
                Log.i(TAG, "Exit requested via notification")
                voiceCalls.state.value?.id?.let(voiceCalls::end)
                notificationManager.cancelAll()
                sendBroadcast(Intent(ACTION_APP_EXIT).setPackage(packageName))
                exitConnections()
            }
            ACTION_DISCONNECT -> {
                if (serverId != null) {
                    Log.i(TAG, "Disconnect requested for server $serverId")
                    disconnectExplicitly(serverId)
                }
                foregroundStarts.finishIfIdle()
                completion?.send(0, null)
            }
            ACTION_CONNECT -> {
                val revision = intent?.getStringExtra(EXTRA_CONNECTION_REVISION)
                // A user-initiated connection can wake a registry observer that failed to read
                // its first snapshot while another observer was able to display the Home list.
                if (!configurationsReady.isCompleted) serverRepository.retrySavedServerRead()
                foregroundStarts.startSaved(serverId.orEmpty(), onFinished = {
                    val admitted = revision != null && serverId != null && synchronized(this) {
                        requestedConnections[serverId]?.localConnectionRevision == revision
                    }
                    completion?.send(if (admitted) RESULT_CONNECTION_ADMITTED else 0, null)
                }) { id ->
                    // Read DataStore again for a warm service; the in-memory collector may still have
                    // an old configuration. Admission also checks the snapshot under the service lock.
                    val saved = exactSavedConnectionById(id, serverRepository.servers.first())
                    if (revision == null) saved else if (saved?.localConnectionRevision != revision) null else {
                        // An explicit local Start can just have committed generated V2 credentials.
                        // Wait for the service observer to process that revision before admission.
                        acceptedConnectionRevisions.first { it[id] == revision }
                        exactSavedConnectionById(id, serverRepository.servers.first())
                            ?.takeIf { it.localConnectionRevision == revision }
                    }
                }
            }
            // Wait for the initial registry on a restart, or finish a requested started lease.
            null -> foregroundStarts.start(null)
            ACTION_KEEP_ALIVE -> reconcileTransports()
            else -> foregroundStarts.finishIfIdle()
        }

        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder {
        return binder
    }

    /** Android 15+ dataSync budget exhausted. A later explicit Connect is required to resume. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        synchronized(this) {
            timedOut = true
            foregroundStarts.cancelPending()
            lifecyclePreferences.edit().putBoolean(REQUIRES_USER_CONNECT, true).commit()
            recoveryJob?.cancel()
            failedStreams.addAll(requestedConnections.keys)
            clearSseStreams()
            serverConnectionStateRepository.updateConnectedServerIds(emptySet())
            serverConnectionStateRepository.updateConnectingServerIds(emptySet())
            stopForegroundLease()
            stopSelf()
            latestStartId = null
            keepAliveRequested = false
        }
    }

    override fun onDestroy() {
        ProcessLifecycleOwner.get().lifecycle.removeObserver(processLifecycleObserver)
        synchronized(this) {
            serviceScope.cancel()
            clearSseStreams()
            stopForegroundLease()
        }
        serverConnectionStateRepository.updateConnectedServerIds(emptySet())
        serverConnectionStateRepository.updateConnectingServerIds(emptySet())
        unregisterReceiver(notificationDismissalReceiver)
        unregisterReceiver(wakeReceiver)
        connectivityManager.unregisterNetworkCallback(networkCallback)
        super.onDestroy()
        if (BuildConfig.DEBUG) Log.d(TAG, "Service destroyed")
    }

    // ============ Connection ownership ============

    @Synchronized
    private fun setAppVisible(visible: Boolean) {
        if (appVisible == visible) return
        appVisible = visible
        reconcileTransports()
    }

    /** Called under the service lock; selecting a transport never changes connection intent. */
    private fun reconcileTransports() {
        if (!timedOut && serviceScope.isActive) {
            val ready = pushReadyServerIds()
            for (server in requestedConnections.values) {
                if (server.id in failedStreams) continue
                if (connectionTransport(server, appVisible, ready) == ConnectionTransport.PUSH) {
                    connections[server.id]?.let {
                        suspendedStreams.add(server.id)
                        intentionallySuspendedJobs.add(it.sseJob)
                    }
                    stopSseStream(server.id)
                } else {
                    connectInternal(server, preload = server.id !in suspendedStreams)
                    suspendedStreams.remove(server.id)
                }
            }
        }
        // Promote a newly admitted fallback immediately, even if another command is still pending.
        if (backgroundSseConnections().isNotEmpty()) {
            startForegroundLease()
        } else {
            foregroundStarts.finishIfIdle()
        }
        updatePersistentNotification()
        updateWakeLock()
    }

    private fun requestConnection(requested: ServerConfig) {
        val server = exactSavedConnectionOwner(requested, acceptedConfigurations.values) ?: return
        requestedConnections[server.id] = server
        requestEpochs.getOrPut(server.id, ::Any)
        failedStreams.remove(server.id)
        if (isPortableSyncServerUrl(server.url)) pushOperations.sync(server)
    }

    @Synchronized
    private fun connectInternal(requested: ServerConfig, preload: Boolean) {
        if (timedOut || !serviceScope.isActive) return
        val server = exactSavedConnectionOwner(requested, acceptedConfigurations.values) ?: return
        // Each saved profile owns its stream and reducer even if it shares another profile's URL.
        val conn = ServerConnection.from(server.url, server.username, server.password)
        var replacement: ServerConnectionState? = null
        var replaced: ServerConnectionState? = null
        connections.compute(server.id) { _, existing ->
            if (existing != null && !existing.sseJob.isCompleted && existing.conn == conn &&
                existing.config.localConnectionRevision == server.localConnectionRevision
            ) return@compute existing
            replaced = existing
            ServerConnectionState(
                config = server,
                conn = conn,
                sseJob = startSseConnection(server, conn, preload),
                authenticationAttempt = serverConnectionStateRepository.beginAuthenticationAttempt(server),
                isConnected = false,
            ).also { replacement = it }
        }
        val state = replacement
        if (state == null) return
        replaced?.let {
            it.sseJob.cancel()
            reconciliationJobs.cancel(server.id)
            ServerTerminalRegistry.connectionStopped(it.config, it.sseJob)
        }
        ServerTerminalRegistry.connectionStarted(state.config, state.sseJob)

        if (BuildConfig.DEBUG) Log.d(TAG, "Connecting to configured server")

        _connectingServerIds.update { it + server.id }
        state.sseJob.start()
    }

    private fun disconnectExplicitly(serverId: String) {
        lifecyclePreferences.edit().remove(CONNECTION_REQUEST_PREFIX + serverId)
            .putBoolean(DISCONNECT_REQUEST_PREFIX + serverId, true).apply()
        retireConnectionIntent(serverId)
        foregroundStarts.cancelPending(serverId)
        dropPushTarget(serverId)
    }

    private fun retireConfiguration(serverId: String) {
        lifecyclePreferences.edit().remove(CONNECTION_REQUEST_PREFIX + serverId).apply()
        retireConnectionIntent(serverId)
        // Do not cancel a pending revision-scoped Connect for the replacement profile.
        dropPushTarget(serverId)
        permissionNotifications.configurationChanged(serverId)
        eventReducer.clearForServer(serverId)
    }

    private fun retireConnectionIntent(serverId: String) {
        requestedConnections.remove(serverId)
        requestEpochs.remove(serverId)
        suspendedStreams.remove(serverId)
        failedStreams.remove(serverId)
        serverConnectionStateRepository.retireAuthentication(serverId)
        stopSseStream(serverId)
        eventReducer.clearTransientForServer(serverId)
    }

    private fun dropPushTarget(serverId: String) {
        val retirement = Any()
        pendingPushRetirements[serverId] = retirement
        pushOperations.disconnect(serverId) {
            synchronized(this) {
                if (pendingPushRetirements.remove(serverId, retirement) && serviceScope.isActive) {
                    reconcileTransports()
                }
            }
        }
    }

    private fun stopSseStream(serverId: String) {
        val state = connections.remove(serverId) ?: return
        state.sseJob.cancel()
        reconciliationJobs.cancel(serverId)
        serverConnectionStateRepository.retireAuthentication(serverId)
        _connectedServerIds.update { it - serverId }
        _connectingServerIds.update { it - serverId }
        ServerTerminalRegistry.connectionStopped(state.config, state.sseJob)
    }

    private fun exitConnections() {
        // Include push-suspended profiles and saved auto-connects, not just live streams.
        val ids = requestedConnections.keys.toSet() + acceptedConfigurations.values
            .filter(ServerConfig::autoConnect).map(ServerConfig::id)
        foregroundStarts.cancelPending()
        ids.forEach(::disconnectExplicitly)
        clearSseStreams()
        foregroundStarts.finishIfIdle()
    }

    private fun clearSseStreams() {
        connections.keys.toList().forEach { id ->
            stopSseStream(id)
            eventReducer.clearTransientForServer(id)
        }
        reconciliationJobs.cancelAll()
        releaseWakeLock()
    }

    private fun pushReadyServerIds(): Set<String> = pushTransport.ready.value - pendingPushRetirements.keys

    private fun backgroundSseConnections(): List<ServerConnectionState> {
        val ready = pushReadyServerIds()
        return connections.values.filter {
            connectionTransport(it.config, appVisible, ready) == ConnectionTransport.BACKGROUND_SSE
        }
    }

    private fun settleServiceLifetime() {
        if (backgroundSseConnections().isNotEmpty()) {
            startForegroundLease()
            updatePersistentNotification()
            updateWakeLock()
            return
        }
        stopForegroundLease()
        releaseWakeLock()
        if (connections.isEmpty() && !keepAliveRequested) {
            latestStartId?.let { if (stopSelfResult(it)) latestStartId = null }
        }
    }

    private fun startForegroundLease() {
        try {
            // A bound-only service can be destroyed on the last unbind, even if promoted.
            if (latestStartId == null && !keepAliveRequested) {
                startService(Intent(this, OpenCodeConnectionService::class.java).setAction(ACTION_KEEP_ALIVE))
                keepAliveRequested = true
            }
            ensureForegroundStarted()
        } catch (e: IllegalStateException) {
            // E.g. push registration expired after the process went to the background.
            // Android can deny promotion then; retry when the app returns to the foreground.
            Log.w(TAG, "Foreground connection service not allowed in current app state", e)
        }
    }

    private fun ensureForegroundStarted() {
        if (foregroundStarted) return
        startForeground(PERSISTENT_NOTIFICATION_ID, createPersistentNotification())
        lastPersistentNotificationState = backgroundSseConnections()
            .map { Triple(it.config.id, it.config.displayName, it.isConnected) }
            .sortedBy { it.first }
        foregroundStarted = true
    }

    private fun stopForegroundLease() {
        if (!foregroundStarted) return
        stopForeground(STOP_FOREGROUND_REMOVE)
        foregroundStarted = false
        lastPersistentNotificationState = null
    }

    /**
     * Check if a specific server is connected.
     */
    fun isConnected(serverId: String): Boolean {
        return connections[serverId]?.sseJob?.isActive == true
    }

    /** Includes a connecting stream, but never one owned by a retired saved revision. */
    internal fun hasActiveStreamFor(profile: ServerConfig): Boolean =
        connections[profile.id]?.let { state ->
            !state.sseJob.isCompleted && state.config.localConnectionRevision == profile.localConnectionRevision &&
                state.conn == ServerConnection.from(profile.url, profile.username, profile.password)
        } == true

    // ============ WakeLock ============

    private fun updateWakeLock() {
        if (foregroundStarted && backgroundWakeLockEnabled && backgroundSseConnections().isNotEmpty()) {
            acquireWakeLock()
        } else {
            releaseWakeLock()
        }
    }

    private fun acquireWakeLock() {
        if (!backgroundWakeLockEnabled) return
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKELOCK_TAG).apply {
            acquire()
        }
        if (BuildConfig.DEBUG) Log.d(TAG, "WakeLock acquired")
    }

    private fun releaseWakeLock() {
        wakeLock?.let {
            if (it.isHeld) {
                it.release()
                if (BuildConfig.DEBUG) Log.d(TAG, "WakeLock released")
            }
        }
        wakeLock = null
    }

    /**
     * Without a WakeLock Android may suspend a healthy-looking socket during Doze. Replacing each SSE job after
     * wake/network recovery forces a fresh stream and the normal server-state reconciliation.
     */
    @Synchronized
    private fun recoverConnectionsWithoutWakeLock(reason: String) {
        if (timedOut) return
        // Unlocking the screen must not reset a healthy SSE epoch and invalidate an active call.
        // VoiceCallService already holds the CPU awake; actual stream failures still reconnect.
        if (!recoverConnectionOnWake(backgroundWakeLockEnabled, voiceCalls.hasForegroundLease) ||
            backgroundSseConnections().isEmpty()
        ) return
        if (recoveryJob?.isActive == true) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastRecoveryAt < RECOVERY_DEBOUNCE_MS) return
        lastRecoveryAt = now

        recoveryJob = serviceScope.launch {
            synchronized(this@OpenCodeConnectionService) {
            val states = backgroundSseConnections()
            if (states.isEmpty() || !recoverConnectionOnWake(backgroundWakeLockEnabled, voiceCalls.hasForegroundLease)) return@launch
            Log.i(TAG, "Recovering ${states.size} connection(s) after $reason")
            for (state in states) {
                val job = startSseConnection(state.config, state.conn, preload = false)
                val replacement = state.copy(
                    sseJob = job,
                    isConnected = false,
                    authenticationAttempt = serverConnectionStateRepository.beginAuthenticationAttempt(state.config),
                )
                if (!connections.replace(state.config.id, state, replacement)) {
                    job.cancel()
                    continue
                }
                state.sseJob.cancel()
                reconciliationJobs.cancel(state.config.id)
                ServerTerminalRegistry.connectionStarted(replacement.config, job)
                _connectedServerIds.update { it - state.config.id }
                _connectingServerIds.update { it + state.config.id }
                job.start()
            }
            updatePersistentNotification()
            }
        }
    }

    // ============ SSE Connection with Auto-Reconnect ============

    private fun startSseConnection(
        server: ServerConfig,
        conn: ServerConnection,
        preload: Boolean = true,
    ): Job {
        return serviceScope.launch(start = CoroutineStart.LAZY) {
            val currentJob = coroutineContext[Job]!!
            var attempt = 0
            var failureStartedAt: Long? = SystemClock.elapsedRealtime()
            var preloaded = !preload

            while (isActive) {
                failureStartedAt?.let { failedSince ->
                    if (hasFailedConnectionTimedOut(failedSince, SystemClock.elapsedRealtime())) {
                        Log.w(TAG, "[${server.displayName}] Stopping reconnect after 15 minutes without a connection")
                        cleanupTerminatedConnection(server.id, currentJob)
                        return@launch
                    }
                }
                attempt++
                Log.i(TAG, "[${server.displayName}] SSE connection attempt #$attempt")

                if (!preloaded) {
                    preloaded = true
                    // Pre-load once. Reconciliation refreshes state after a successful reconnect.
                    try {
                        val projects = api.listProjects(conn)
                        for (directory in api.sessionListDirectories(conn, projects)) {
                            try {
                                val sessions = api.listSessions(conn, directory)
                                synchronized(this@OpenCodeConnectionService) {
                                    if (currentJob.isActive && connections[server.id]?.sseJob === currentJob) {
                                        eventReducer.setSessions(server.id, sessions)
                                    }
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Log.e(TAG, "[${server.displayName}] Failed to pre-load checkout $directory", e)
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "[${server.displayName}] Failed to pre-load sessions: ${e.message}")
                    }
                }

                try {
                    var replies = SessionReplyStream(System.currentTimeMillis())
                    sseClient.connectToGlobalEvents(
                        conn = conn,
                        onOpen = {
                            replies = SessionReplyStream(System.currentTimeMillis())
                            if (connections[server.id]?.sseJob === currentJob) {
                                api.notifyServerCatalogChanged(conn)
                                updateServerConnected(server.id, true, currentJob)
                                attempt = 0
                                failureStartedAt = null
                                if (!preload || ServerProtocolRegistry.knownProtocol(conn) == ServerProtocol.V2) {
                                    // Returning from push or reconnecting V2 needs a fresh snapshot
                                    // even if the server doesn't emit a separate server.connected.
                                    reconciliationJobs.start(server.id, currentJob) { reconcileServerState(server, conn) }
                                }
                            }
                        },
                    )
                        .collect { scoped ->
                            if (connections[server.id]?.sseJob !== currentJob) return@collect
                            val event = scoped.event
                            if (connections[server.id]?.isConnected != true) {
                                updateServerConnected(server.id, true, currentJob)
                                attempt = 0
                                failureStartedAt = null
                            }
                            processEvent(server, event, scoped.directory, scoped.workspaceId, currentJob)
                            trackUnreadEvent(server, conn, currentJob, replies, event)
                            if (preload && event is SseEvent.ServerConnected &&
                                ServerProtocolRegistry.knownProtocol(conn) != ServerProtocol.V2
                            ) {
                                reconciliationJobs.start(server.id, currentJob) { reconcileServerState(server, conn) }
                            }
                        }

                    if (!isActive || connections[server.id]?.sseJob !== currentJob) return@launch
                    // Flow completed normally (server closed connection).
                    Log.w(TAG, "[${server.displayName}] SSE stream completed")
                    updateServerConnected(server.id, false, currentJob)
                } catch (e: CancellationException) {
                    if (BuildConfig.DEBUG) Log.d(TAG, "[${server.displayName}] SSE job cancelled, not reconnecting")
                    throw e
                } catch (e: dev.minios.ocremote.data.api.SseAuthException) {
                    if (!isActive || connections[server.id]?.sseJob !== currentJob) return@launch
                    Log.e(TAG, "[${server.displayName}] Authentication failed; automatic reconnect stopped", e)
                    // Do not publish a late rejection while the configuration observer catches up to a save.
                    val latest = try {
                        serverRepository.getServer(server.id)
                    } catch (error: IOException) {
                        Log.w(TAG, "Could not confirm the saved profile for authentication recovery")
                        null
                    }
                    val matches = latest != null && exactSavedConnectionOwner(server, listOf(latest)) != null
                    cleanupTerminatedConnection(server.id, currentJob, authenticationRejected = matches)
                    break
                } catch (e: dev.minios.ocremote.data.api.SseConnectionException) {
                    if (!isActive || connections[server.id]?.sseJob !== currentJob) return@launch
                    Log.e(TAG, "[${server.displayName}] SSE connection failed: ${e.message ?: e.javaClass.simpleName}", e)
                    updateServerConnected(server.id, false, currentJob)
                    if (!e.retryable) {
                        cleanupTerminatedConnection(server.id, currentJob)
                        break
                    }
                } catch (e: Exception) {
                    if (!isActive || connections[server.id]?.sseJob !== currentJob) return@launch
                    Log.e(TAG, "[${server.displayName}] SSE connection failed: ${e.message ?: e.javaClass.simpleName}", e)
                    updateServerConnected(server.id, false, currentJob)
                }

                // If this server was removed from connections, stop the loop
                if (!connections.containsKey(server.id)) break

                val now = SystemClock.elapsedRealtime()
                val failedSince = failureStartedAt ?: now.also { failureStartedAt = it }
                val delayMs = calculateBackoff(attempt)
                Log.i(TAG, "[${server.displayName}] Reconnecting in ${delayMs}ms (attempt #$attempt)")
                val remainingMs = FAILED_CONNECTION_TIMEOUT_MS - (now - failedSince)
                delay(minOf(delayMs, remainingMs.coerceAtLeast(1L)))
            }
        }
    }

    private suspend fun reconcileServerState(server: ServerConfig, conn: ServerConnection) {
        val eventReducer = this.eventReducer.forServer(server.id)
        val reconciliationContext = currentCoroutineContext()
        // Use the same lock as retirement. A canceled read must not repopulate a retired reducer.
        fun publish(update: () -> Unit) = synchronized(this@OpenCodeConnectionService) {
            reconciliationContext.ensureActive()
            update()
        }

        val directories = try {
            api.sessionListDirectories(conn, api.listProjects(conn))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "[${server.displayName}] Reconciliation project lookup failed", e)
            return
        }

        val revision = eventReducer.pendingSnapshotRevision()
        val permissions = mutableListOf<SseEvent.PermissionAsked>()
        val questions = mutableListOf<SseEvent.QuestionAsked>()
        var complete = true
        for (directory in directories) {
            try {
                val localSessions = eventReducer.sessions.value.associateBy { it.id }
                val sessions = api.listSessions(conn, directory)
                val changedSessions = sessionsNeedingMessageReconciliation(localSessions, sessions)
                val modern = ServerProtocolRegistry.knownProtocol(conn) == ServerProtocol.V2
                val recovery = if (modern) sessionUnread.v2RecoveryCandidates(server, sessions) else emptyList()
                val recoverIds = recovery.mapTo(hashSetOf()) { it.id }
                publish { eventReducer.setSessions(server.id, sessions) }
                val recovered = mutableMapOf<String, AssistantReply?>()
                (recovery + changedSessions).distinctBy(Session::id).take(MAX_RECONCILED_MESSAGE_SESSIONS).forEach { session ->
                    try {
                        val messages = if (modern) {
                            api.listMessagesPage(conn, session.id, limit = 50, directory = directory,
                                workspaceId = session.workspaceId).messages
                        } else api.listMessages(conn, session.id, limit = 50, directory = directory)
                        if (session.id in recoverIds) {
                            val current = eventReducer.sessions.value.firstOrNull { it.id == session.id }
                            if (current != null && (current.time.busy ?: 0) <= (session.time.idle ?: 0)) {
                                recovered[session.id] = session.recoveredAssistantReply(messages)
                            }
                        }
                        publish { eventReducer.mergeMessages(session.id, messages) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "[${server.displayName}] Message reconciliation failed for ${session.id}", e)
                    }
                }
                if (modern) {
                    sessionUnread.reconcileV2Sessions(server, sessions, recovered, deferRecovery = true) {
                        reconciliationContext.isActive
                    }
                }
                val statuses = api.listSessionStatuses(conn, directory)
                val serverSessionIds = eventReducer.serverSessions.value[server.id].orEmpty()
                val directorySessionIds = eventReducer.sessions.value
                    .asSequence()
                    .filter { it.id in serverSessionIds }
                    .filter { directory == null || it.directory == directory }
                    .map { it.id }
                    .toSet()
                publish { eventReducer.replaceSessionStatuses(server.id, directorySessionIds, statuses) }
                permissions += api.listPendingPermissions(conn, directory).map { request ->
                    SseEvent.PermissionAsked(
                        id = request.id,
                        sessionId = request.sessionId,
                        permission = request.permission,
                        patterns = request.patterns,
                        always = request.always,
                        metadata = request.metadata,
                        tool = request.tool,
                    )
                }
                questions += api.listPendingQuestions(conn, directory).map { request ->
                    SseEvent.QuestionAsked(
                        id = request.id,
                        sessionId = request.sessionId,
                        nativeForm = request.nativeForm,
                        questions = request.questions.map { question ->
                            SseEvent.QuestionAsked.Question(
                                header = question.header,
                                question = question.question,
                                multiple = question.multiple,
                                custom = question.custom,
                                options = question.options.map { option ->
                                    SseEvent.QuestionAsked.Option(option.label, option.description)
                                },
                            )
                        },
                        tool = request.tool,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                complete = false
                Log.w(TAG, "[${server.displayName}] Reconciliation failed for project", e)
            }
        }
        if (complete) {
            publish { eventReducer.replacePendingRequests(server.id, permissions, questions, revision) }
        }
    }

    @Synchronized
    private fun cleanupTerminatedConnection(serverId: String, job: Job, authenticationRejected: Boolean = false) {
        val state = connections[serverId] ?: return
        if (!job.isActive || state.sseJob !== job || !connections.remove(serverId, state)) return
        // Suspension is reversible, but an exhausted/terminal SSE attempt still needs an
        // explicit retry in this process, like it did before push transport was available.
        failedStreams.add(serverId)
        serverConnectionStateRepository.finishAuthenticationAttempt(state.authenticationAttempt, authenticationRejected)
        reconciliationJobs.cancel(serverId)

        _connectedServerIds.update { it - serverId }
        _connectingServerIds.update { it - serverId }
        clearConnectionTransientState(state)

        foregroundStarts.finishIfIdle()
        updatePersistentNotification()
        updateWakeLock()
    }

    @Synchronized
    private fun updateServerConnected(serverId: String, connected: Boolean, expectedJob: Job) {
        val state = connections[serverId] ?: return
        if (state.sseJob !== expectedJob || !expectedJob.isActive || state.isConnected == connected) return
        connections[serverId] = state.copy(isConnected = connected)
        ServerTerminalRegistry.setServerAvailable(state.config, expectedJob, connected)
        if (connected) {
            _connectingServerIds.update { it - serverId }
            _connectedServerIds.update { it + serverId }
        } else {
            _connectedServerIds.update { it - serverId }
            _connectingServerIds.update { it + serverId }
        }
        updatePersistentNotification()
    }

    private fun clearConnectionTransientState(state: ServerConnectionState) {
        ServerTerminalRegistry.connectionStopped(state.config, state.sseJob)
        eventReducer.clearTransientForServer(state.config.id)
    }

    private suspend fun calculateBackoff(attempt: Int): Long {
        val maxDelay = when (settingsRepository.reconnectMode.first()) {
            "aggressive" -> 5_000L
            "conservative" -> 60_000L
            else -> RECONNECT_MAX_DELAY_MS // normal: 30s
        }
        val delay = (RECONNECT_BASE_DELAY_MS * Math.pow(RECONNECT_BACKOFF_FACTOR, (attempt - 1).coerceAtLeast(0).toDouble())).toLong()
        return delay.coerceAtMost(maxDelay)
    }

    // ============ Event Processing ============

    private suspend fun trackUnreadEvent(
        server: ServerConfig,
        conn: ServerConnection,
        owner: Job,
        stream: SessionReplyStream,
        event: SseEvent,
    ) {
        fun current() = owner.isActive && connections[server.id]?.sseJob === owner
        if (!current()) return
        val reducer = eventReducer.forServer(server.id)
        fun session(sessionId: String) = reducer.sessions.value.firstOrNull { it.id == sessionId }
        val v2 = ServerProtocolRegistry.knownProtocol(conn) == ServerProtocol.V2
        val reply = stream.receive(
            event, v2, ::session, { reducer.messages.value[it].orEmpty() }, { reducer.parts.value[it].orEmpty() },
        )
        if (event is SseEvent.SessionDeleted) {
            sessionUnread.forgetSession(server, event.info.id, ::current)
            return
        }
        if (v2) {
            val observedSession = when (event) {
                is SseEvent.SessionCreated -> session(event.info.id)
                is SseEvent.SessionUpdated -> session(event.info.id)
                is SseEvent.SessionIdle -> if (event.outcome != null) session(event.sessionId) else null
                is SseEvent.SessionError -> event.sessionId?.let(::session)
                else -> null
            }
            if (observedSession != null) {
                sessionUnread.reconcileV2Sessions(
                    server, listOf(observedSession), deferRecovery = event is SseEvent.SessionUpdated, current = ::current,
                )
            } else if (event is SseEvent.SessionIdle && event.timestamp != null && event.outcome != null) {
                sessionUnread.noteV2Terminal(server, event.sessionId, event.timestamp, event.outcome, ::current)
            } else if (event is SseEvent.SessionError && event.sessionId != null && event.timestamp != null) {
                sessionUnread.noteV2Terminal(server, event.sessionId, event.timestamp, "failed", ::current)
            }
        }
        if (reply != null) sessionUnread.recordReply(server, reply, ::current)
    }

    /**
     * Check if a session is a child/sub-agent session (has parentID set).
     * Child sessions should not trigger user-facing notifications,
     * matching the behavior of the official opencode WebUI and TUI.
     */
    private fun isChildSession(serverId: String, sessionId: String): Boolean {
        val session = eventReducer.forServer(serverId).sessions.value.find { it.id == sessionId }
        return session?.parentId != null
    }

    @Synchronized
    private fun processEvent(server: ServerConfig, event: SseEvent, directory: String?, workspaceId: String?, owner: Job) {
        val connection = connections[server.id]?.takeIf { it.sseJob === owner } ?: return
        eventReducer.processEvent(event, server.id, directory, workspaceId)
        if (event is SseEvent.ServerCatalogChanged) getServerConnection(server)?.let { conn ->
            serviceScope.launch {
                try {
                    if (api.serverProtocol(conn) == dev.minios.ocremote.data.api.ServerProtocol.V2) api.invalidateProviderCatalog(conn, directory)
                    else api.notifyServerCatalogChanged(conn)
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { Log.e(TAG, "Unable to invalidate changed server catalog", e) }
            }
        }

        when (event) {
            is SseEvent.SessionStatus -> if (event.status != SessionStatus.Idle &&
                eventReducer.forServer(server.id).sessionStatuses.value[event.sessionId] == event.status
            ) connection.turnAlerts.reset(event.sessionId)
            is SseEvent.NextStepStarted -> connection.turnAlerts.reset(event.sessionId)
            is SseEvent.SessionIdle -> scheduleTurnAlert(connection, event.sessionId, directory, workspaceId, idle = event)
            is SseEvent.PermissionAsked -> {
                if (isChildSession(server.id, event.sessionId)) return
                postSseAttention(connection, event.sessionId, event.id) {
                    showPermissionNotification(server, event, directory, workspaceId)
                }
            }
            is SseEvent.PermissionReplied -> {
                permissionNotifications.resolved(server.id, event.sessionId, event.requestId)
                clearSseAttention(connection, event.requestId)
            }
            is SseEvent.SessionMoved -> permissionNotifications.resolved(server.id, event.sessionId)
            is SseEvent.SessionDeleted -> {
                connection.turnAlerts.reset(event.info.id)
                permissionNotifications.resolved(server.id, event.info.id)
            }
            is SseEvent.QuestionAsked -> {
                if (isChildSession(server.id, event.sessionId)) return
                Log.i(TAG, "[${server.displayName}] Question asked for session ${event.sessionId}")
                val questionText = event.questions.firstOrNull()?.question ?: getString(R.string.notification_has_question, getString(R.string.notification_new_session))
                postSseAttention(connection, event.sessionId, event.id) { marker ->
                    showQuestionNotification(server, event.sessionId, questionText, marker)
                }
            }
            is SseEvent.QuestionReplied -> clearSseAttention(connection, event.requestId)
            is SseEvent.QuestionRejected -> clearSseAttention(connection, event.requestId)
            is SseEvent.SessionError -> {
                if (event.sessionId != null) scheduleTurnAlert(connection, event.sessionId, directory, workspaceId, failure = event)
                else showErrorNotification(server, null, event.error.message)
            }
            else -> { }
        }
    }

    // ============ Helpers ============

    private fun getServerConnection(server: ServerConfig): ServerConnection? {
        return connections[server.id]?.conn
    }

    private fun getSessionInfo(serverId: String, sessionId: String): Pair<String?, String?> {
        val session = eventReducer.forServer(serverId).sessions.value.find { it.id == sessionId }
        return Pair(session?.title, session?.directory)
    }

    private fun getProjectName(directory: String?): String? {
        if (directory.isNullOrBlank()) return null
        return directory.trimEnd('/').substringAfterLast('/')
    }

    private fun createSessionPendingIntent(serverId: String, sessionId: String?, requestCode: Int): PendingIntent {
        return PendingIntent.getActivity(
            this,
            requestCode,
            sessionNotificationIntent(this, serverId, sessionId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    companion object {
        const val ACTION_OPEN_SESSION = "dev.minios.ocremote.OPEN_SESSION"
        const val ACTION_CONNECT = "dev.minios.ocremote.CONNECT"
        const val ACTION_DISCONNECT = "dev.minios.ocremote.DISCONNECT"
        const val ACTION_EXIT = "dev.minios.ocremote.EXIT"
        const val ACTION_APP_EXIT = "dev.minios.ocremote.APP_EXIT"
        private const val ACTION_KEEP_ALIVE = "dev.minios.ocremote.CONNECTION_KEEP_ALIVE"
        const val EXTRA_SERVER_ID = "server_id"
        const val EXTRA_SESSION_ID = "sessionId"
        internal const val EXTRA_COMMAND_COMPLETED = "connection_admission_completed"
        internal const val EXTRA_CONNECTION_REVISION = "expected_connection_revision"
        internal const val EXTRA_FOREGROUND_START = "started_as_foreground"
        internal const val RESULT_CONNECTION_ADMITTED = 1

        internal fun sessionNotificationIntent(context: Context, serverId: String, sessionId: String?): Intent =
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                if (sessionId != null) {
                    action = ACTION_OPEN_SESSION
                    // Extras do not distinguish PendingIntents with colliding request codes.
                    data = Uri.Builder().scheme("ocremote-notification").authority("session")
                        .appendPath(serverId).appendPath(sessionId).build()
                    putExtra(EXTRA_SERVER_ID, serverId)
                    putExtra(EXTRA_SESSION_ID, sessionId)
                }
            }
    }

    // ============ Notification Channels ============

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val connectionChannel = NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                getString(R.string.notification_channel_connection),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_connection_desc)
                setShowBadge(false)
            }

            val tasksChannel = NotificationChannel(
                NOTIFICATION_CHANNEL_TASKS_ID,
                getString(R.string.notification_channel_tasks),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = getString(R.string.notification_channel_tasks_desc)
                setShowBadge(true)
                enableVibration(true)
                enableLights(true)
            }

            val tasksSilentChannel = NotificationChannel(
                NOTIFICATION_CHANNEL_TASKS_SILENT_ID,
                getString(R.string.notification_channel_tasks_silent),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_tasks_silent_desc)
                setShowBadge(true)
                enableVibration(false)
                enableLights(false)
                setSound(null, null)
            }

            val permissionsChannel = NotificationChannel(
                NOTIFICATION_CHANNEL_PERMISSIONS_ID,
                getString(R.string.notification_channel_permissions),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = getString(R.string.notification_channel_permissions_desc)
                setShowBadge(true)
                enableVibration(true)
                enableLights(true)
            }

            notificationManager.createNotificationChannel(connectionChannel)
            notificationManager.createNotificationChannel(tasksChannel)
            notificationManager.createNotificationChannel(tasksSilentChannel)
            notificationManager.createNotificationChannel(permissionsChannel)
        }
    }

    // ============ Persistent Notification (InboxStyle, multi-server) ============

    private fun createPersistentNotification(): Notification {
        val tapIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val tapPendingIntent = PendingIntent.getActivity(
            this, 0, tapIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val exitIntent = Intent(this, OpenCodeConnectionService::class.java).apply {
            action = ACTION_EXIT
        }
        val exitPendingIntent = PendingIntent.getService(
            this, 1, exitIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val visibleConnections = backgroundSseConnections().sortedBy { it.config.id }
        val serverCount = visibleConnections.size
        val connectedCount = visibleConnections.count { it.isConnected }

        val title = if (serverCount == 0) {
            getString(R.string.app_name)
        } else if (serverCount == 1) {
            val server = visibleConnections.first()
            if (server.isConnected) getString(R.string.notification_connected, server.config.displayName)
            else getString(R.string.notification_connecting, server.config.displayName)
        } else {
            getString(R.string.notification_connected_count, connectedCount, serverCount)
        }

        val builder = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(title)
            .setSmallIcon(R.drawable.ic_oc_remote_notification)
            .setContentIntent(tapPendingIntent)
            .setDeleteIntent(notificationDismissalIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            // Compat silences fresh posts via group alert behavior; keep this card in its own group.
            .setGroup(NOTIFICATION_CHANNEL_ID)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)

        if (serverCount > 0) {
            builder.addAction(
                R.drawable.ic_oc_remote_notification,
                getString(R.string.notification_exit),
                exitPendingIntent,
            )
        }

        // InboxStyle when multiple servers
        if (serverCount > 1) {
            val inboxStyle = NotificationCompat.InboxStyle()
                .setBigContentTitle(getString(R.string.notification_inbox_title, connectedCount, serverCount))
            for (state in visibleConnections) {
                val status = if (state.isConnected) getString(R.string.notification_status_connected) else getString(R.string.notification_status_connecting)
                inboxStyle.addLine("${state.config.displayName}: $status")
            }
            builder.setStyle(inboxStyle)
        }

        return builder.build()
    }

    @Synchronized
    private fun restorePersistentNotification() {
        // Android 14+ can remove the card without ending the FGS. Recheck under the same
        // lock as teardown. Android associates the same untagged ID with this existing FGS,
        // so republishing via notify() neither starts the service nor re-enters foreground.
        if (!foregroundStarted || timedOut || !serviceScope.isActive ||
            backgroundSseConnections().none { it.sseJob.isActive }
        ) return
        if (!notificationManager.areNotificationsEnabled()) return
        val channel = notificationManager.getNotificationChannel(NOTIFICATION_CHANNEL_ID) ?: return
        if (channel.importance == NotificationManager.IMPORTANCE_NONE) return
        if (notificationManager.activeNotifications.any {
                it.id == PERSISTENT_NOTIFICATION_ID && it.tag == null &&
                    it.notification.channelId == NOTIFICATION_CHANNEL_ID
            }
        ) return
        updatePersistentNotification(restoreDismissed = true)
    }

    @Synchronized
    private fun updatePersistentNotification(restoreDismissed: Boolean = false) {
        if (!foregroundStarted) return
        val state = backgroundSseConnections()
            .map { Triple(it.config.id, it.config.displayName, it.isConnected) }
            .sortedBy { it.first }
        if (!restoreDismissed && state == lastPersistentNotificationState) return
        lastPersistentNotificationState = state
        val notification = createPersistentNotification()
        notificationManager.notify(PERSISTENT_NOTIFICATION_ID, notification)
    }

    // ============ Event Notifications (grouped by server) ============

    private fun sharedSseRevision(connection: ServerConnectionState): String? =
        connection.config.localConnectionRevision?.takeIf {
            pushTransport.configured && backgroundDelivery != BackgroundDelivery.PERSISTENT &&
                isPortableSyncServerUrl(connection.config.url) &&
                ServerProtocolRegistry.knownProtocol(connection.conn) == dev.minios.ocremote.data.api.ServerProtocol.V2
        }

    private fun postSseAttention(
        connection: ServerConnectionState,
        sessionId: String,
        requestId: String,
        post: (PushAlertMarker?) -> Unit,
    ) {
        val revision = sharedSseRevision(connection)
        if (revision == null || requestId.isBlank()) {
            post(null)
            return
        }
        val serverId = connection.config.id
        val key = pushAlertKey(serverId, revision, requestId)
        val now = System.currentTimeMillis()
        try {
            pushAlertsLedger.show(SharedAlertKey(key, attention = true), now, now) {
                post(PushAlertMarker(key, now, serverId, sessionId))
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to publish shared SSE attention: ${e.javaClass.simpleName}")
        }
    }

    private fun clearSseAttention(connection: ServerConnectionState, requestId: String) {
        val revision = sharedSseRevision(connection) ?: return
        if (requestId.isBlank()) return
        val server = connection.config
        val key = pushAlertKey(server.id, revision, requestId)
        val now = System.currentTimeMillis()
        try {
            pushAlertsLedger.clear(setOf(key), now, now, forceAttention = true) {
                sharedAlertCards.clear(server, revision, it)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to clear shared SSE attention: ${e.javaClass.simpleName}")
        }
    }

    private fun scheduleTurnAlert(
        connection: ServerConnectionState,
        sessionId: String,
        directory: String?,
        workspaceId: String?,
        idle: SseEvent.SessionIdle? = null,
        failure: SseEvent.SessionError? = null,
    ) {
        val server = connection.config
        val reducer = eventReducer.forServer(server.id)
        val timestamp = (idle?.timestamp ?: failure?.timestamp)?.takeIf { it > 0 }
        val known = reducer.sessions.value.firstOrNull { it.id == sessionId }
        if (sessionId.isBlank() || known?.parentId != null || known?.isArchived == true) return
        if (known != null && timestamp != null && known.time.idle != timestamp) return
        val token = connection.turnAlerts.reserve(sessionId, failure != null || idle?.outcome != null) ?: return
        if (idle?.outcome == "interrupted" || failure?.error?.name in setOf("MessageAbortedError", "AbortError")) return
        val rev = sharedSseRevision(connection)
        val now = System.currentTimeMillis()
        val marker = timestamp?.takeIf { rev != null && timelyPush(it, now) && validPushSessionId(sessionId) }?.let {
            PushAlertMarker(pushAlertKey(server.id, checkNotNull(rev), sessionId), it, server.id, sessionId)
        }
        val requestEpoch = requestEpochs[server.id]
        fun canPublish(): Boolean =
            connections[server.id]?.sseJob === connection.sseJob && connection.sseJob.isActive ||
                marker != null && requestEpoch != null && requestEpochs[server.id] === requestEpoch &&
                connection.sseJob in intentionallySuspendedJobs && !timedOut && server.id !in failedStreams
        fun consumeIfSeen(viewed: Boolean): Boolean {
            if (marker == null) return viewed
            return try {
                pushAlertsLedger.consumeIf(SharedAlertKey(marker.key), marker.time, System.currentTimeMillis()) {
                    viewed || !SessionNotificationCoordinator.postUnlessActive(server.id, sessionId) {}
                }
            } catch (e: Exception) {
                Log.w(TAG, "Unable to remember SSE turn visibility: ${e.javaClass.simpleName}")
                viewed
            }
        }
        if (marker != null && consumeIfSeen((known?.time?.viewed ?: 0) >= marker.time)) return
        serviceScope.launch {
            // Text and part events can arrive just after the terminal execution event.
            delay(250)
            if (!settingsRepository.notificationsEnabled.first()) return@launch
            val silent = settingsRepository.silentNotifications.first()
            if (!synchronized(this@OpenCodeConnectionService) { canPublish() }) return@launch
            // A partial preload must not turn an unknown subagent into a public-facing root.
            val session = reducer.sessions.value.firstOrNull { it.id == sessionId } ?: try {
                withTimeoutOrNull(4_000) { api.getSession(connection.conn, sessionId, directory, workspaceId) }
                    ?: return@launch
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Cannot verify notification session", e)
                return@launch
            }
            if (session.id != sessionId || session.parentId != null || session.isArchived) return@launch
            if (timestamp != null && ((session.time.idle ?: 0) > timestamp || (session.time.busy ?: 0) > timestamp)) return@launch
            if (timestamp != null && (session.time.viewed ?: 0) >= timestamp) {
                synchronized(this@OpenCodeConnectionService) {
                    if (canPublish()) consumeIfSeen(viewed = true)
                }
                return@launch
            }
            val status = reducer.sessionStatuses.value[sessionId]
            val messages = reducer.messages.value[sessionId].orEmpty()
            val turn = if (idle != null) {
                if (reducer.pendingInteractions.value.any { it.sessionId == sessionId }) return@launch
                completedTurn(idle, session, status, messages, reducer.parts.value) ?: return@launch
            } else {
                if (failure == null || status != SessionStatus.Idle || reducer.sessionErrors.value[sessionId] != failure.error) return@launch
                val label = getString(R.string.notification_session_error)
                val reason = turnPreview(failure.error.message)
                val text = reason?.let { "$label: ${it.text}" } ?: label
                CompletedTurn("error:${timestamp ?: messages.lastOrNull()?.id}:${failure.error.hashCode()}",
                    TurnPreview(text, reason?.let { "$label\n${it.expanded}" } ?: label))
            }
            val text = turn.preview?.text ?: getString(R.string.notification_task_complete)
            val path = session.directory.ifBlank { directory }
            val source = listOfNotNull(server.displayName, getProjectName(path)?.ifBlank { null }).distinct().joinToString(" · ")
            val group = turnGroup(server.id, path)
            val reply = if (session.directory.isBlank() || settingsRepository.confirmBeforeSend.first()) null else
                ServerProtocolRegistry.knownProtocol(connection.conn)?.let { protocol ->
                    turnReplyTarget(server.id, sessionId, path, session.workspaceId, connection.conn, protocol)
                }
            val notification = buildTurnNotification(
                this@OpenCodeConnectionService, if (silent) NOTIFICATION_CHANNEL_TASKS_SILENT_ID else NOTIFICATION_CHANNEL_TASKS_ID,
                session.title?.takeIf { it.isNotBlank() } ?: getString(R.string.notification_new_session),
                source, text, turn.preview?.expanded ?: text, failure != null, silent, group,
                createSessionPendingIntent(server.id, sessionId, eventNotificationId(server.id, sessionId, 0)),
                reply = reply,
            )
            synchronized(this@OpenCodeConnectionService) {
                if (!canPublish() || !connection.turnAlerts.claim(sessionId, token, turn.identity)) return@launch
                val post: () -> Unit = {
                    SessionNotificationCoordinator.postUnlessActive(server.id, sessionId) {
                        if (marker != null) {
                            SessionNotificationCoordinator.clearPushCards(
                                this@OpenCodeConnectionService, setOf(pushAlertTag(marker.key)),
                            )
                            marker.attach(notification)
                        }
                        sharedAlertCards.trackSseTurn(turnTag(server.id, sessionId), marker)
                        postTurnNotification(notificationManager, server.id, sessionId, group, notification) {
                            NotificationCompat.Builder(this@OpenCodeConnectionService, NOTIFICATION_CHANNEL_TASKS_SILENT_ID)
                                .setSmallIcon(R.drawable.ic_oc_remote_notification)
                                .setContentTitle(source)
                                .setContentText(getString(R.string.notification_group_summary))
                                .setGroup(group)
                                .setGroupSummary(true)
                                .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
                                .setVisibility(NotificationCompat.VISIBILITY_SECRET)
                                .setSilent(true)
                                .build()
                        }
                    }
                }
                if (marker == null) post()
                else try {
                    pushAlertsLedger.show(SharedAlertKey(marker.key), marker.time, System.currentTimeMillis(), publish = post)
                } catch (e: Exception) {
                    Log.w(TAG, "Unable to publish shared SSE turn: ${e.javaClass.simpleName}")
                }
            }
        }
    }

    private fun showPermissionNotification(
        server: ServerConfig,
        event: SseEvent.PermissionAsked,
        eventDirectory: String?,
        eventWorkspaceId: String?,
    ) {
        val session = eventReducer.forServer(server.id).sessions.value.firstOrNull { it.id == event.sessionId }
        val directory = session?.directory?.takeIf { it.isNotBlank() } ?: eventDirectory?.takeIf { it.isNotBlank() }
        val sessionTitle = session?.title
        val displayTitle = sessionTitle ?: getString(R.string.notification_new_session)
        val projectName = getProjectName(directory)
        val body = if (projectName != null) {
            getString(R.string.notification_needs_permission_project, displayTitle, projectName)
        } else {
            getString(R.string.notification_needs_permission, displayTitle)
        }

        if (permissionNotifications.post(server, event, directory, session?.workspaceId ?: eventWorkspaceId, body)) {
            showServerGroupSummary(server, displayName = server.name ?: server.host)
        }
    }

    private fun showQuestionNotification(server: ServerConfig, sessionId: String, questionText: String, marker: PushAlertMarker?) {
        val (sessionTitle, directory) = getSessionInfo(server.id, sessionId)
        val displayTitle = sessionTitle ?: getString(R.string.notification_new_session)
        val projectName = getProjectName(directory)
        val body = if (projectName != null) {
            getString(R.string.notification_has_question_project, displayTitle, projectName)
        } else {
            getString(R.string.notification_has_question, displayTitle)
        }

        val notifId = eventNotificationId(server.id, sessionId, 2000)
        val pendingIntent = createSessionPendingIntent(server.id, sessionId, notifId)

        val notification = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_PERMISSIONS_ID)
            .setContentTitle(getString(R.string.notification_question))
            .setContentText(body)
            .setSubText(server.displayName)
            .setSmallIcon(R.drawable.ic_oc_remote_notification)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setVibrate(longArrayOf(0, 300, 100, 300))
            .setGroup("server_${server.id}")
            .build()

        if (marker == null) {
            postEventNotification(server, sessionId, notifId, notification)
        } else {
            SessionNotificationCoordinator.postUnlessActive(server.id, sessionId) {
                marker.attach(notification)
                val tag = pushAlertTag(marker.key)
                notificationManager.notify(tag, TURN_ID, notification)
                SessionNotificationCoordinator.trackPushCard(tag, server.id, sessionId)
            }
        }
    }

    private fun showErrorNotification(server: ServerConfig, sessionId: String?, error: String) {
        val body = if (sessionId != null) {
            val (sessionTitle, _) = getSessionInfo(server.id, sessionId)
            sessionTitle ?: error.ifBlank { getString(R.string.error_unknown) }
        } else {
            error.ifBlank { getString(R.string.error_unknown) }
        }

        val notifId = eventNotificationId(server.id, sessionId ?: "error", 3000)
        val pendingIntent = createSessionPendingIntent(server.id, sessionId, notifId)

        val notification = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_TASKS_ID)
            .setContentTitle(getString(R.string.notification_session_error))
            .setContentText(body)
            .setSubText(server.displayName)
            .setSmallIcon(R.drawable.ic_oc_remote_notification)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setGroup("server_${server.id}")
            .build()

        postEventNotification(server, sessionId, notifId, notification)
    }

    private fun postEventNotification(
        server: ServerConfig,
        sessionId: String?,
        notificationId: Int,
        notification: Notification,
    ) {
        val post = {
            notificationManager.notify(notificationId, notification)
            showServerGroupSummary(server)
        }
        if (sessionId == null) {
            post()
        } else {
            SessionNotificationCoordinator.postUnlessActive(server.id, sessionId, post)
        }
    }

    /**
     * Post a group summary notification for a server so Android bundles
     * event notifications from the same server together.
     */
    private fun showServerGroupSummary(server: ServerConfig, displayName: String = server.displayName) {
        val summaryId = serverGroupSummaryNotificationId(server.id)
        val summary = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_TASKS_SILENT_ID)
            .setContentTitle(displayName)
            .setContentText(getString(R.string.notification_group_summary))
            .setSmallIcon(R.drawable.ic_oc_remote_notification)
            .setGroup("server_${server.id}")
            .setGroupSummary(true)
            .setAutoCancel(true)
            .build()

        notificationManager.notify(summaryId, summary)
    }
}
