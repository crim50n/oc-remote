package dev.minios.ocremote.service

import android.content.Context
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailabilityLight
import com.google.firebase.messaging.FirebaseMessaging
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.minios.ocremote.R
import dev.minios.ocremote.data.push.PushRegistration
import dev.minios.ocremote.data.push.PushRegistrationResult
import dev.minios.ocremote.data.repository.BackgroundDelivery
import dev.minios.ocremote.data.repository.ServerRepository
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

data class PushStatus(val registered: Int, val total: Int)

internal fun isPushTarget(context: Context, serverId: String, revision: String): Boolean =
    revision.isNotBlank() && !hasUserDisconnected(context, serverId) &&
        context.getSharedPreferences("push_targets", Context.MODE_PRIVATE).getString(serverId, null) == revision

internal fun backgroundPushServers(
    mode: BackgroundDelivery,
    configured: Boolean,
    connected: Set<String>,
    registered: Set<String>,
): Set<String> = when {
    !configured || mode == BackgroundDelivery.PERSISTENT -> emptySet()
    mode == BackgroundDelivery.PUSH -> connected
    else -> connected.intersect(registered)
}

@Singleton
class PushTransport @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: SettingsRepository,
    private val servers: ServerRepository,
    private val registrations: dagger.Lazy<PushRegistration>,
) : DefaultLifecycleObserver {
    private val registration get() = registrations.get()
    private val relay = context.getString(R.string.oc_push_relay)
    val configured = relay.startsWith("https://")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val changes = Channel<Unit>(Channel.CONFLATED)
    private val registrationLock = Mutex()
    private val targets = context.getSharedPreferences("push_targets", Context.MODE_PRIVATE)
    private val _ready = MutableStateFlow<Set<String>>(emptySet())
    val ready = _ready.asStateFlow()
    private val _status = MutableStateFlow(PushStatus(0, 0))
    val status = _status.asStateFlow()
    @Volatile private var foreground = false
    @Volatile private var registered = emptySet<String>()

    fun start() {
        if (!configured && targets.all.isEmpty()) return
        ProcessLifecycleOwner.get().lifecycle.addObserver(this)
        scope.launch {
            for (change in changes) {
                try {
                    if (!reconcile()) PushRefreshWorker.retryLater(context)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e("PushTransport", "Unable to update background delivery: ${e.javaClass.simpleName}")
                    PushRefreshWorker.retryLater(context)
                }
            }
        }
        scope.launch {
            // A cold push should only decrypt and post. The first UI start, connection
            // command or scheduled renewal triggers network registration separately.
            settings.backgroundDelivery.distinctUntilChanged().drop(1).collect { refresh() }
        }
        scope.launch {
            servers.observedServers.map { profiles -> profiles.associate { it.id to it.localConnectionRevision } }
                .distinctUntilChanged().drop(1).collect { revisions ->
                    val obsolete = targets.all.filter { (id, value) -> revisions[id] != value }.keys
                    if (obsolete.isNotEmpty()) {
                        _ready.update { it - obsolete }
                        obsolete.forEach { SessionNotificationCoordinator.clearServerPushCards(context, it) }
                        refresh()
                    }
                }
        }
    }

    override fun onStart(owner: LifecycleOwner) {
        foreground = true
        refresh()
    }

    override fun onStop(owner: LifecycleOwner) {
        foreground = false
    }

    fun acceptsPush(serverId: String) = !foreground && serverId in registered && serverId in ready.value

    fun refresh() {
        changes.trySend(Unit)
    }

    internal suspend fun tokenChanged(token: String) {
        registration.observeToken(token)
        refresh()
    }

    // Only explicitly connected profiles enroll. A cold FCM process has no service binder.
    suspend fun sync(server: ServerConfig) {
        if (!configured) return
        val revision = server.localConnectionRevision ?: return
        if (servers.getServer(server.id)?.localConnectionRevision != revision) return
        targets.edit().putString(server.id, revision).apply()
        refresh()
    }

    suspend fun disconnect(serverId: String) {
        targets.edit().remove(serverId).apply()
        _ready.update { it - serverId }
        SessionNotificationCoordinator.clearServerPushCards(context, serverId)
        refresh()
    }

    private fun selected(server: ServerConfig) = server.localConnectionRevision?.let {
        isPushTarget(context, server.id, it)
    } == true

    internal suspend fun reconcile(): Boolean = registrationLock.withLock {
        var retry = false
        val mode = settings.backgroundDelivery.first()
        val profiles = servers.servers.first()
        registration.awaitCachedRegistrations()
        val connected = profiles.filter(::selected)
        val enabled = configured && mode != BackgroundDelivery.PERSISTENT &&
            NotificationManagerCompat.from(context).areNotificationsEnabled() &&
            GoogleApiAvailabilityLight.getInstance().isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS
        val unavailable = mutableSetOf<String>()
        fun publish() {
            val active = connected.filter(::selected)
            val ids = active.mapTo(mutableSetOf()) { it.id }
            registered = if (enabled) active.filter {
                it.id !in unavailable && registration.registered(it)
            }.mapTo(mutableSetOf()) { it.id } else emptySet()
            _ready.value = backgroundPushServers(mode, configured, ids, registered)
            _status.value = PushStatus(registered.size, ids.size)
        }
        publish()
        PushRefreshWorker.schedule(context, enabled && connected.isNotEmpty())
        val token = if (enabled && connected.isNotEmpty()) {
            try {
                withTimeoutOrNull(8_000) { FirebaseMessaging.getInstance().token.await() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("PushTransport", "FCM token unavailable: ${e.javaClass.simpleName}")
                null
            }
        } else null
        for (server in profiles) {
            try {
                if (!enabled || !selected(server)) {
                    registration.unregister(server)
                } else {
                    if (token.isNullOrBlank()) {
                        unavailable += server.id
                        retry = true
                    } else {
                        // A VPN outage can prevent a new negotiation without invalidating
                        // an unexpired registration that still receives encrypted messages.
                        when (registration.registerForRefresh(server, token, relay)) {
                            PushRegistrationResult.ACTIVE -> Unit
                            PushRegistrationResult.INACTIVE -> unavailable += server.id
                            PushRegistrationResult.RETRY -> retry = true
                        }
                    }
                    if (!selected(server)) registration.unregister(server)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                unavailable += server.id
                retry = true
                Log.e("PushTransport", "Push registration update failed: ${e.javaClass.simpleName}")
            }
            publish()
        }
        !retry
    }

    internal suspend fun receive(data: Map<String, String>, alerts: PushAlerts) {
        if (!configured || settings.backgroundDelivery.first() == BackgroundDelivery.PERSISTENT) return
        val (server, message) = registration.decrypt(data) ?: return
        if (!selected(server)) return
        // The shared SSE/push ledger decides ownership. An activity starting does
        // not imply that its stream is connected or has replayed the missing turn.
        alerts.handle(server, message)
    }
}
