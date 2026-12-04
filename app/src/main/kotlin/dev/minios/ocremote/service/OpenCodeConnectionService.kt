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
import dev.minios.ocremote.BuildConfig
import dev.minios.ocremote.MainActivity
import dev.minios.ocremote.R
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.SseClient
import dev.minios.ocremote.data.repository.ServerAuthenticationAttempt
import dev.minios.ocremote.data.repository.ServerEventStore
import dev.minios.ocremote.data.repository.ServerRepository
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.domain.model.Message
import dev.minios.ocremote.domain.model.Part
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
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject

private const val TAG = "OpenCodeService"
private const val NOTIFICATION_CHANNEL_ID = "opencode_connection"
private const val NOTIFICATION_CHANNEL_TASKS_ID = "opencode_tasks"
private const val NOTIFICATION_CHANNEL_TASKS_SILENT_ID = "opencode_tasks_silent"
private const val NOTIFICATION_CHANNEL_PERMISSIONS_ID = "opencode_permissions"
private const val PERSISTENT_NOTIFICATION_ID = 1001
private const val WAKELOCK_TAG = "OpenCodeRemote::SSEConnection"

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
    val isConnected: Boolean = false
)

/**
 * Foreground Service for maintaining OpenCode SSE connections to multiple servers.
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
 * The connections stay alive until the user explicitly disconnects each server
 * (or uses "Disconnect All").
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

    @Inject lateinit var voiceCalls: dev.minios.ocremote.data.voice.VoiceCallRuntime

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var timedOut = false
    private val timeoutPreferences by lazy { getSharedPreferences("connection_lifecycle", Context.MODE_PRIVATE) }
    private val configurationsReady = kotlinx.coroutines.CompletableDeferred<Unit>()
    private var acceptedConfigurations: Map<String, ServerConfig> = emptyMap()
    private val acceptedConnectionRevisions = MutableStateFlow<Map<String, String?>>(emptyMap())
    private val foregroundStarts by lazy {
        ForegroundConnectionStarts(serviceScope, this,
            acknowledge = ::ensureForegroundStarted,
            awaitConfigurations = { configurationsReady.await() },
            accept = { requested ->
                exactSavedConnectionOwner(requested, acceptedConfigurations.values)?.let { server ->
                    timedOut = false
                    timeoutPreferences.edit().putBoolean("requires_user_connect", false).apply()
                    explicitlyDisconnectedServerIds.remove(server.id)
                    connectInternal(server)
                }
            },
            stopIfIdle = {
                if (connections.isEmpty()) {
                    releaseWakeLock()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    notificationManager.cancel(PERSISTENT_NOTIFICATION_ID)
                    lastPersistentNotificationState = null
                    foregroundStarted = false
                    stopSelf()
                }
            },
            onFailure = { Log.e(TAG, "Connection start could not resolve configuration", it) },
        )
    }

    /** All active/pending server connections keyed by serverId. */
    private val connections = ConcurrentHashMap<String, ServerConnectionState>()

    private var autoConnectJob: Job? = null
    @Volatile
    private var recoveryJob: Job? = null
    private val reconciliationJobs = ServerReconciliationJobs(serviceScope, this) { connections[it]?.sseJob }
    private val explicitlyDisconnectedServerIds = ConcurrentHashMap.newKeySet<String>()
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

    /** Dedup response-ready notifications per session by last assistant message ID. */
    private val lastNotifiedAssistantMessageBySession = ConcurrentHashMap<String, String>()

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

        autoConnectJob = serviceScope.launch {
            autoConnectConfiguredServers()
        }
        serviceScope.launch {
            settingsRepository.backgroundWakeLock.collect { enabled ->
                if (backgroundWakeLockEnabled == enabled) return@collect
                backgroundWakeLockEnabled = enabled
                if (enabled && connections.isNotEmpty()) {
                    acquireWakeLock()
                } else if (!enabled) {
                    releaseWakeLock()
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
                    acceptedConfigurations = currentConfigurations
                    serverConnectionStateRepository.updateConfigurations(acceptedConfigurations.values.toList())
                    connections.values.toList().forEach { state ->
                        val current = acceptedConfigurations[state.config.id]
                        if (current == null || current.localConnectionRevision != state.config.localConnectionRevision ||
                            ServerConnection.from(current.url, current.username, current.password) != state.conn
                        ) {
                            permissionNotifications.configurationChanged(state.config.id)
                            disconnect(state.config.id)
                            eventReducer.clearForServer(state.config.id)
                        }
                    }
                    acceptedConnectionRevisions.value = acceptedConfigurations.mapValues { it.value.localConnectionRevision }
                }
                configurationsReady.complete(Unit)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        val serverId = when (action) {
            ACTION_CONNECT, ACTION_DISCONNECT -> intent?.getStringExtra(EXTRA_SERVER_ID)
            else -> null
        }
        if (timedOut && action != ACTION_CONNECT && (action != ACTION_DISCONNECT || serverId == null)) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (BuildConfig.DEBUG) Log.d(TAG, "Service started, action=$action")
        // Every foreground start is acknowledged before configuration IO, including rejected IDs.
        ensureForegroundStarted()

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
                disconnectAll()
            }
            ACTION_DISCONNECT -> {
                if (serverId != null) {
                    Log.i(TAG, "Disconnect requested for server $serverId")
                    disconnect(serverId)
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
                        connections[serverId]?.config?.localConnectionRevision == revision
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
            // A restart without a command lets auto-connect settle before removing an orphan FGS.
            null -> foregroundStarts.start(null) { autoConnectJob?.join() }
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
            timeoutPreferences.edit().putBoolean("requires_user_connect", true).commit()
            autoConnectJob?.cancel()
            recoveryJob?.cancel()
            disconnectAllInternal(stopService = true)
            serverConnectionStateRepository.updateConnectedServerIds(emptySet())
            serverConnectionStateRepository.updateConnectingServerIds(emptySet())
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        synchronized(this) {
            serviceScope.cancel()
            disconnectAllInternal(stopService = false)
        }
        serverConnectionStateRepository.updateConnectedServerIds(emptySet())
        unregisterReceiver(notificationDismissalReceiver)
        unregisterReceiver(wakeReceiver)
        connectivityManager.unregisterNetworkCallback(networkCallback)
        super.onDestroy()
        if (BuildConfig.DEBUG) Log.d(TAG, "Service destroyed")
    }

    // ============ Connection ownership ============

    @Synchronized
    private fun connectInternal(requested: ServerConfig) {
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
                sseJob = startSseConnection(server, conn),
                authenticationAttempt = serverConnectionStateRepository.beginAuthenticationAttempt(server),
                isConnected = false,
            ).also { replacement = it }
        }
        val state = replacement
        if (state == null) {
            if (BuildConfig.DEBUG) Log.d(TAG, "Already connected to server ${server.id}, skipping")
            return
        }
        replaced?.let {
            it.sseJob.cancel()
            reconciliationJobs.cancel(server.id)
            ServerTerminalRegistry.connectionStopped(it.config, it.sseJob)
        }
        ServerTerminalRegistry.connectionStarted(state.config, state.sseJob)

        if (BuildConfig.DEBUG) Log.d(TAG, "Connecting to configured server")

        ensureForegroundStarted()
        acquireWakeLock()
        _connectingServerIds.update { it + server.id }
        updatePersistentNotification()
        state.sseJob.start()
    }

    /**
     * Disconnect from a single server.
     */
    @Synchronized
    private fun disconnect(serverId: String) {
        if (BuildConfig.DEBUG) Log.d(TAG, "Disconnecting server $serverId")

        explicitlyDisconnectedServerIds.add(serverId)
        foregroundStarts.cancelPending(serverId)
        serverConnectionStateRepository.retireAuthentication(serverId)
        val state = connections.remove(serverId)
        if (state == null) {
            foregroundStarts.finishIfIdle()
            return
        }
        state.sseJob.cancel()
        reconciliationJobs.cancel(serverId)

        _connectedServerIds.update { it - serverId }
        _connectingServerIds.update { it - serverId }

        clearConnectionTransientState(state)

        if (connections.isEmpty()) {
            foregroundStarts.finishIfIdle()
        } else {
            updatePersistentNotification()
        }
    }

    /**
     * Disconnect from all servers and stop the service.
     */
    private fun disconnectAll() {
        disconnectAllInternal(stopService = true)
    }

    @Synchronized
    private fun disconnectAllInternal(stopService: Boolean) {
        if (BuildConfig.DEBUG) Log.d(TAG, "Disconnecting all servers")
        if (stopService) {
            autoConnectJob?.cancel()
            foregroundStarts.cancelPending()
        }

        val states = connections.values.toList()
        for (state in states) {
            state.sseJob.cancel()
        }
        reconciliationJobs.cancelAll()
        connections.clear()

        _connectedServerIds.value = emptySet()
        _connectingServerIds.value = emptySet()

        for (state in states) {
            serverConnectionStateRepository.retireAuthentication(state.config.id)
            clearConnectionTransientState(state)
        }

        releaseWakeLock()

        if (stopService) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            lastPersistentNotificationState = null
            foregroundStarted = false
            stopSelf()
        }
    }

    private suspend fun autoConnectConfiguredServers() {
        if (timeoutPreferences.getBoolean("requires_user_connect", false)) return
        configurationsReady.await()
        try {
            val autoConnectServers = unambiguousSavedProfiles(serverRepository.servers.first())
                .values.filter { it.autoConnect }
            if (autoConnectServers.isEmpty()) return
            Log.i(TAG, "Auto-connecting ${autoConnectServers.size} server(s)")
            autoConnectServers.forEach { server ->
                if (server.id !in explicitlyDisconnectedServerIds) connectInternal(server)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to auto-connect servers", e)
        }
    }

    @Synchronized
    private fun ensureForegroundStarted() {
        if (foregroundStarted) return
        startForeground(PERSISTENT_NOTIFICATION_ID, createPersistentNotification())
        lastPersistentNotificationState = connections.values
            .map { Triple(it.config.id, it.config.displayName, it.isConnected) }
            .sortedBy { it.first }
        foregroundStarted = true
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
        if (!recoverConnectionOnWake(backgroundWakeLockEnabled, voiceCalls.hasForegroundLease) || connections.isEmpty()) return
        if (recoveryJob?.isActive == true) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastRecoveryAt < RECOVERY_DEBOUNCE_MS) return
        lastRecoveryAt = now

        recoveryJob = serviceScope.launch {
            synchronized(this@OpenCodeConnectionService) {
            val states = connections.values.toList()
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
                    sseClient.connectToGlobalEvents(
                        conn = conn,
                        onOpen = {
                            if (connections[server.id]?.sseJob === currentJob) {
                                api.notifyServerCatalogChanged(conn)
                                updateServerConnected(server.id, true, currentJob)
                                attempt = 0
                                failureStartedAt = null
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
                            processEvent(server, event, scoped.directory, scoped.workspaceId)
                            if (event is SseEvent.ServerConnected) {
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
                publish { eventReducer.setSessions(server.id, sessions) }
                changedSessions.forEach { session ->
                    try {
                        val messages = api.listMessages(conn, session.id, limit = 50, directory = directory)
                        publish { eventReducer.mergeMessages(session.id, messages) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "[${server.displayName}] Message reconciliation failed for ${session.id}", e)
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
        serverConnectionStateRepository.finishAuthenticationAttempt(state.authenticationAttempt, authenticationRejected)
        reconciliationJobs.cancel(serverId)

        _connectedServerIds.update { it - serverId }
        _connectingServerIds.update { it - serverId }
        clearConnectionTransientState(state)

        if (connections.isEmpty()) {
            releaseWakeLock()
            stopForeground(STOP_FOREGROUND_REMOVE)
            lastPersistentNotificationState = null
            foregroundStarted = false
            stopSelf()
        } else {
            updatePersistentNotification()
        }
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

    /**
     * Check if a session is a child/sub-agent session (has parentID set).
     * Child sessions should not trigger user-facing notifications,
     * matching the behavior of the official opencode WebUI and TUI.
     */
    private fun isChildSession(serverId: String, sessionId: String): Boolean {
        val session = eventReducer.forServer(serverId).sessions.value.find { it.id == sessionId }
        return session?.parentId != null
    }

    private fun processEvent(server: ServerConfig, event: SseEvent, directory: String?, workspaceId: String?) {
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
            is SseEvent.SessionIdle -> {
                if (isChildSession(server.id, event.sessionId)) return
                serviceScope.launch {
                    if (!settingsRepository.notificationsEnabled.first()) return@launch

                    // Give reducer a brief moment to receive trailing message/part events.
                    delay(250)
                    if (!connections.containsKey(server.id)) return@launch

                    val assistantMessageId = latestNotifiableAssistantMessageId(server.id, event.sessionId)
                    if (assistantMessageId == null) {
                        if (BuildConfig.DEBUG) {
                            Log.d(TAG, "[${server.displayName}] Skip response-ready: no assistant text output (${event.sessionId})")
                        }
                        return@launch
                    }

                    val previousNotified = lastNotifiedAssistantMessageBySession.put(
                        "${server.id}:${event.sessionId}",
                        assistantMessageId,
                    )
                    if (previousNotified == assistantMessageId) {
                        if (BuildConfig.DEBUG) {
                            Log.d(TAG, "[${server.displayName}] Skip duplicate response-ready (${event.sessionId}, msg=$assistantMessageId)")
                        }
                        return@launch
                    }

                    Log.i(TAG, "[${server.displayName}] Session idle -> Response ready for ${event.sessionId}")
                        showTaskCompleteNotification(server, event.sessionId)
                }
            }
            is SseEvent.PermissionAsked -> {
                if (isChildSession(server.id, event.sessionId)) return
                showPermissionNotification(server, event, directory, workspaceId)
            }
            is SseEvent.PermissionReplied -> permissionNotifications.resolved(server.id, event.sessionId, event.requestId)
            is SseEvent.SessionMoved -> permissionNotifications.resolved(server.id, event.sessionId)
            is SseEvent.SessionDeleted -> permissionNotifications.resolved(server.id, event.info.id)
            is SseEvent.QuestionAsked -> {
                if (isChildSession(server.id, event.sessionId)) return
                Log.i(TAG, "[${server.displayName}] Question asked for session ${event.sessionId}")
                val questionText = event.questions.firstOrNull()?.question ?: getString(R.string.notification_has_question, getString(R.string.notification_new_session))
                showQuestionNotification(server, event.sessionId, questionText)
            }
            is SseEvent.SessionError -> {
                if (event.sessionId != null && isChildSession(server.id, event.sessionId)) return
                Log.i(TAG, "[${server.displayName}] Session error: ${event.error.message}")
                showErrorNotification(server, event.sessionId, event.error.message)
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

    private fun latestNotifiableAssistantMessageId(serverId: String, sessionId: String): String? {
        val eventReducer = this.eventReducer.forServer(serverId)
        val sessionMessages = eventReducer.messages.value[sessionId] ?: return null
        val latestAssistant = sessionMessages
            .asReversed()
            .firstOrNull { it is Message.Assistant } as? Message.Assistant ?: return null

        if (!latestAssistant.error?.message.isNullOrBlank()) return latestAssistant.id

        val parts = eventReducer.parts.value[latestAssistant.id] ?: return null
        val hasTextOutput = parts.any { part ->
            when (part) {
                is Part.Text -> part.text.isNotBlank()
                is Part.Reasoning -> part.text.isNotBlank()
                else -> false
            }
        }
        return if (hasTextOutput) latestAssistant.id else null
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
        const val EXTRA_SERVER_ID = "server_id"
        const val EXTRA_SESSION_ID = "sessionId"
        internal const val EXTRA_COMMAND_COMPLETED = "connection_admission_completed"
        internal const val EXTRA_CONNECTION_REVISION = "expected_connection_revision"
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

        val visibleConnections = connections.values.sortedBy { it.config.id }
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
            connections.values.none { it.sseJob.isActive }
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
        if (connections.isEmpty()) {
            if (foregroundStarted) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                foregroundStarted = false
            }
            notificationManager.cancel(PERSISTENT_NOTIFICATION_ID)
            lastPersistentNotificationState = null
            return
        }
        val state = connections.values
            .map { Triple(it.config.id, it.config.displayName, it.isConnected) }
            .sortedBy { it.first }
        if (!restoreDismissed && state == lastPersistentNotificationState) return
        lastPersistentNotificationState = state
        val notification = createPersistentNotification()
        notificationManager.notify(PERSISTENT_NOTIFICATION_ID, notification)
    }

    // ============ Event Notifications (grouped by server) ============

    private suspend fun showTaskCompleteNotification(server: ServerConfig, sessionId: String) {
        val (sessionTitle, _) = getSessionInfo(server.id, sessionId)
        val body = sessionTitle?.takeIf { it.isNotBlank() } ?: getString(R.string.notification_new_session)

        val pendingIntent = createSessionPendingIntent(server.id, sessionId, eventNotificationId(server.id, sessionId, 0))

        val silent = settingsRepository.silentNotifications.first()
        val channelId = if (silent) NOTIFICATION_CHANNEL_TASKS_SILENT_ID else NOTIFICATION_CHANNEL_TASKS_ID

        val notifId = eventNotificationId(server.id, sessionId, 0)
        val builder = NotificationCompat.Builder(this, channelId)
            .setContentTitle(getString(R.string.notification_response_ready))
            .setContentText(body)
            .setSubText(server.displayName)
            .setSmallIcon(R.drawable.ic_oc_remote_notification)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setPriority(if (silent) NotificationCompat.PRIORITY_LOW else NotificationCompat.PRIORITY_HIGH)
            .setGroup("server_${server.id}")

        if (!silent) {
            builder.setDefaults(NotificationCompat.DEFAULT_ALL)
                .setVibrate(longArrayOf(0, 500, 200, 500))
        }

        postEventNotification(server, sessionId, notifId, builder.build())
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

    private fun showQuestionNotification(server: ServerConfig, sessionId: String, questionText: String) {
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

        postEventNotification(server, sessionId, notifId, notification)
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
