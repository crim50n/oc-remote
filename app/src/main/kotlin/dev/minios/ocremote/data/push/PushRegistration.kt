package dev.minios.ocremote.data.push

import android.content.Context
import android.os.Build
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.minios.ocremote.data.push.PushRegistrationResult.ACTIVE
import dev.minios.ocremote.data.push.PushRegistrationResult.INACTIVE
import dev.minios.ocremote.data.push.PushRegistrationResult.RETRY
import dev.minios.ocremote.data.repository.SavedServerRegistry
import dev.minios.ocremote.data.repository.ServerRepository
import dev.minios.ocremote.distribution.DistributionPolicy
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.domain.model.hasSameConnectionIdentity
import dev.minios.ocremote.logging.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

private val RELAY_RENEW_MS = TimeUnit.DAYS.toMillis(3)
private val SERVER_RECHECK_MS = TimeUnit.DAYS.toMillis(1)
private val REGISTRATION_REJECTED = setOf(401, 403, 404, 410)

/** Transport and authenticated receipt only; the caller owns permissions, Firebase and display. */
@Singleton
class PushRegistration internal constructor(
    private val store: PushStore,
    private val transport: PushTransport,
    private val currentServer: suspend (String) -> ServerConfig?,
    profiles: Flow<List<ServerConfig>?>,
    scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val now: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {},
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        servers: ServerRepository,
        json: Json,
    ) : this(
        AndroidPushStore(context, json),
        PushTransport(Build.MODEL?.takeIf(String::isNotBlank) ?: "Android"),
        servers::getServer,
        servers.savedServerRegistry.map { (it as? SavedServerRegistry.Available)?.profiles },
        CoroutineScope(SupervisorJob() + Dispatchers.IO),
        Dispatchers.IO,
        log = { AppLogger.d("PushRegistration", it) },
    )

    private val stateLock = Any()
    private val profileLocks = Array(16) { Mutex() }
    private val invalidation = AtomicLong()
    private val cacheLoaded = CompletableDeferred<Unit>()
    private var observedTokenDigest: String? = null // stateLock; callbacks outrank a stale token read
    @Volatile private var state: PushState? = null
    @Volatile private var knownProfiles: Map<String, ServerConfig> = emptyMap()

    init {
        scope.launch {
            try {
                attempt("Could not observe saved push profiles", Unit) {
                    profiles.collect { available ->
                        knownProfiles = available.orEmpty().groupBy(ServerConfig::id)
                            .mapNotNull { (id, entries) -> entries.singleOrNull()?.let { id to it } }.toMap()
                        if (available != null) attempt("Could not reconcile saved push profiles", Unit) {
                            pruneProfiles()
                        }
                        cacheLoaded.complete(Unit)
                    }
                }
            } finally {
                knownProfiles = emptyMap()
                cacheLoaded.complete(Unit)
            }
        }
    }

    /** False leaves the caller free to fall back to SSE. */
    suspend fun register(server: ServerConfig, token: String, relay: String): Boolean =
        registerForRefresh(server, token, relay) == ACTIVE

    internal suspend fun registerForRefresh(server: ServerConfig, token: String, relay: String): PushRegistrationResult {
        if (!PUSH_TOKEN.matches(token)) return INACTIVE
        val origin = pushRelayOrigin(relay) ?: return INACTIVE
        val target = pushServerUrl(server)?.toString() ?: return INACTIVE
        if (!DistributionPolicy.allowsTransport(target) || server.localConnectionRevision.isNullOrBlank()) return INACTIVE
        val ticket = invalidation.get()
        return withContext(io) {
            attempt("Push registration unavailable", INACTIVE) {
                profileLock(server.id).withLock {
                    if (ticket != invalidation.get() || !isCurrent(server)) {
                        return@withLock INACTIVE
                    }
                    registerCurrent(server, token, origin, target, ticket)
                }
            }
        }
    }

    private suspend fun registerCurrent(
        server: ServerConfig,
        token: String,
        relay: HttpUrl,
        target: String,
        ticket: Long,
    ): PushRegistrationResult {
        val digest = PushCrypto.tokenDigest(token)
        val revision = requireNotNull(server.localConnectionRevision)
        val origin = relay.toString()
        val plan = synchronized(stateLock) {
            if (ticket != invalidation.get() || observedTokenDigest?.let { it != digest } == true) return INACTIVE
            val current = bindToken(digest) ?: return INACTIVE
            val stored = current.devices[server.id]?.takeIf { it.revision == revision && it.target == target }
            // A relay switch retires the old key even if contacting the new relay fails.
            if (stored != null && stored.relayOrigin != origin && stored.privateKey.isNotEmpty()) {
                if (!revoke(current.withDevices(current.devices + (server.id to stored.retired())))) return INACTIVE
            }
            RegistrationPlan(invalidation.get(), current.tokenGeneration, stored?.ref, stored?.takeIf {
                it.tokenGeneration == current.tokenGeneration && it.relayOrigin == origin && it.privateKey.isNotEmpty()
            })
        }
        val probe = transport.offer(server, plan.ref)
        if (!isCurrent(server) || !stillRequested(plan)) return INACTIVE
        val reusable = plan.reusable
        val offer = probe.value
        if (offer == null) {
            if (probe.status?.let(REGISTRATION_REJECTED::contains) == true) retireConfirmation(server.id, reusable)
            return failureStatus(probe.status)
        }
        if (offer.paused) {
            if (reusable != null && !reusable.paused) {
                replaceDevice(server.id, reusable, reusable.withPause(true), revoking = true)
            }
            return INACTIVE
        }
        val lostDevice = !offer.deviceExists && reusable?.sharedKey != null
        val existing = if (lostDevice) retireConfirmation(server.id, reusable) ?: return INACTIVE else reusable
        val time = now()
        if (existing != null && existing.sharedKey != null && time >= existing.verifiedAt &&
            time - existing.verifiedAt < SERVER_RECHECK_MS && reusableCallback(existing.callback, relay, time)
        ) {
            val active = if (!existing.paused) existing else existing.withPause(false).takeIf {
                replaceDevice(server.id, existing, it)
            } ?: return INACTIVE
            return if (ready(server, active)) ACTIVE else INACTIVE
        }

        val ref = plan.ref ?: UUID.randomUUID().toString()
        val callback = existing?.callback?.takeIf { !lostDevice && reusableCallback(it, relay, now()) } ?: run {
            val minted = transport.mint(relay, token, ref)
            if (!isCurrent(server) || !stillRequested(plan)) return INACTIVE
            minted.value?.takeIf { it.expiresAt > now() } ?: return failureStatus(minted.status)
        }
        if (!isCurrent(server) || !stillRequested(plan)) return INACTIVE
        val pending = when {
            existing == null -> {
                val keys = PushCrypto.generate()
                PushDevice(revision, ref, target, plan.tokenGeneration, origin, keys.privateKey, keys.publicKey, callback)
            }
            callback === existing.callback -> existing
            else -> existing.withCallback(callback)
        }
        synchronized(stateLock) {
            if (!stillRequested(plan)) return INACTIVE
            val current = load()
            if (current.devices[server.id] !== pending) {
                save(current.withDevices(current.devices + (server.id to pending)))
            }
        }
        if (!isCurrent(server) || !stillRequested(plan)) return INACTIVE
        val reply = transport.register(server, ref, callback, pending.publicKey)
        if (!isCurrent(server) || !stillRequested(plan)) return INACTIVE
        val publicKey = reply.value
        if (publicKey == null) {
            if (reply.status == 200 || reply.status?.let(REGISTRATION_REJECTED::contains) == true) {
                retireConfirmation(server.id, pending)
            }
            return failureStatus(reply.status)
        }
        val shared = attempt(null, null) { PushCrypto.agree(pending.privateKey, publicKey, ref) }
        if (shared == null) {
            retireConfirmation(server.id, pending)
            return INACTIVE
        }
        if (!isCurrent(server)) return INACTIVE
        return synchronized(stateLock) {
            val current = load()
            val stamp = now()
            if (!stillRequested(plan) || current.devices[server.id] !== pending) return@synchronized INACTIVE
            if (callback.expiresAt <= stamp) return@synchronized RETRY
            save(current.withDevices(current.devices + (server.id to pending.confirmed(shared, stamp))))
            ACTIVE
        }
    }

    private fun failureStatus(status: Int?): PushRegistrationResult = when {
        status == null || status == 408 || status == 429 || status in 500..599 -> RETRY
        else -> INACTIVE
    }

    /**
     * Revokes local delivery even if the DELETE fails or the caller removes the saved profile
     * first. For best-effort remote cleanup, invoke this with the old profile before removing it.
     */
    suspend fun unregister(server: ServerConfig) {
        withContext(io) {
            attempt("Could not remove push registration", Unit) {
                profileLock(server.id).withLock {
                    val device = synchronized(stateLock) {
                        val current = load()
                        val stored = current.devices[server.id]?.takeIf { it.matches(server) } ?: return@withLock
                        revoke(current.withDevices(current.devices - server.id))
                        stored
                    }
                    // Never forward credentials for a stale snapshot to a different profile.
                    val latest = currentServer(server.id)
                    if (latest == null || latest.sameProfile(server)) transport.unregister(server, device.ref)
                }
            }
        }
    }

    /** Accepts only an authenticated data-only v2 envelope bound to the exact saved profile. */
    suspend fun decrypt(data: Map<String, String>): Pair<ServerConfig, JsonObject>? = withContext(io) {
        // Garbage or an invalid tag is an expected untrusted-input failure, not a diagnostic.
        attempt(null, null) {
            val envelope = PushEnvelope.parse(data) ?: return@attempt null
            val current = synchronized(stateLock) { load() }
            val (id, device) = current.devices.entries.singleOrNull { it.value.ref == envelope.ref }
                ?: return@attempt null
            val key = device.sharedKey?.takeIf { current.decryptable(device, now()) } ?: return@attempt null
            val payload = PushCrypto.open(envelope, key) ?: return@attempt null
            if (device.paused && payload.pushString("type") != "clear") return@attempt null
            val server = currentServer(id)?.takeIf { device.matches(it) } ?: return@attempt null
            val latest = state ?: return@attempt null
            if (latest.devices[id] !== device || !latest.decryptable(device, now())) return@attempt null
            server to payload
        }
    }

    /**
     * Token callbacks invalidate all old registrations before returning. The small durable write
     * prevents a process restart from restoring an old token generation.
     */
    fun invalidateToken() {
        synchronized(stateLock) {
            invalidation.incrementAndGet()
            observedTokenDigest = null
            val previous = load()
            if (previous.tokenDigest != null) revoke(previous.withToken(null))
        }
    }

    /**
     * Call from the Firebase token callback, including on first delivery. Unlike unconditional
     * invalidation, this preserves registrations already bound to the same token after a restart.
     */
    internal suspend fun observeToken(token: String) {
        if (!PUSH_TOKEN.matches(token)) return
        val digest = PushCrypto.tokenDigest(token)
        withContext(io) {
            synchronized(stateLock) {
                observedTokenDigest = digest
                bindToken(digest)
            }
        }
    }

    /** Wait only for local storage and the first saved-profile observation, never for network. */
    internal suspend fun awaitCachedRegistrations() = cacheLoaded.await()

    /** In-memory, fail-closed until both the persisted state and saved profiles have been read. */
    fun registered(server: ServerConfig): Boolean {
        if (knownProfiles[server.id]?.sameProfile(server) != true) return false
        val current = state ?: return false
        val device = current.devices[server.id]?.takeIf { it.matches(server) } ?: return false
        return current.active(device, now())
    }

    private fun bindToken(digest: String): PushState? {
        val previous = load()
        if (previous.tokenDigest == digest) return previous
        if (previous.tokenDigest != null) invalidation.incrementAndGet()
        val next = previous.withToken(digest)
        return next.takeIf { revoke(it) }
    }

    private suspend fun isCurrent(server: ServerConfig): Boolean = currentServer(server.id)?.sameProfile(server) == true

    private fun ready(server: ServerConfig, device: PushDevice): Boolean {
        val current = state ?: return false
        return current.devices[server.id] === device && current.active(device, now())
    }

    private fun PushState.active(device: PushDevice, time: Long): Boolean =
        !device.paused && decryptable(device, time)

    private fun PushState.decryptable(device: PushDevice, time: Long): Boolean =
        tokenDigest != null && device.tokenGeneration == tokenGeneration && device.sharedKey != null &&
            device.callback.expiresAt > time

    private fun PushDevice.matches(server: ServerConfig): Boolean =
        revision == server.localConnectionRevision && target == pushServerUrl(server)?.toString()

    private fun ServerConfig.sameProfile(other: ServerConfig): Boolean =
        !localConnectionRevision.isNullOrBlank() && localConnectionRevision == other.localConnectionRevision &&
            hasSameConnectionIdentity(other)

    private fun reusableCallback(callback: PushCallback, relay: HttpUrl, time: Long): Boolean =
        callback.expiresAt > time + RELAY_RENEW_MS && isPushCallback(callback.url, relay)

    private fun stillRequested(plan: RegistrationPlan): Boolean =
        plan.ticket == invalidation.get() && state?.tokenGeneration == plan.tokenGeneration

    private fun retireConfirmation(id: String, device: PushDevice?): PushDevice? {
        if (device?.sharedKey == null) return device
        return device.withCallback(device.callback).takeIf { replaceDevice(id, device, it, revoking = true) }
    }

    private fun replaceDevice(id: String, expected: PushDevice, next: PushDevice, revoking: Boolean = false): Boolean =
        synchronized(stateLock) {
            val current = load()
            if (current.devices[id] !== expected) return@synchronized false
            val updated = current.withDevices(current.devices + (id to next))
            if (revoking) revoke(updated) else {
                save(updated)
                true
            }
        }

    private suspend fun pruneProfiles() {
        val candidates = synchronized(stateLock) { load().devices }
            .filter { (id, device) -> knownProfiles[id]?.let { device.matches(it) } != true }
        val stale = candidates.filter { (id, device) -> currentServer(id)?.let { device.matches(it) } != true }
        if (stale.isEmpty()) return
        synchronized(stateLock) {
            val current = load()
            val kept = current.devices.filterNot { (id, device) -> stale[id] === device }
            if (kept.size != current.devices.size) revoke(current.withDevices(kept))
        }
    }

    private fun profileLock(id: String): Mutex = profileLocks[(id.hashCode() and Int.MAX_VALUE) % profileLocks.size]

    // Called with stateLock, never across a suspension. Publish registrations only after disk success.
    private fun load(): PushState = state ?: attempt("Could not read the encrypted push store", PushState()) {
        store.load()
    }.also { state = it }

    private fun save(value: PushState) {
        store.save(value)
        state = value
    }

    private fun revoke(value: PushState): Boolean {
        state = value
        return try {
            store.save(value)
            true
        } catch (_: Exception) {
            // If durable revocation cannot be committed, shred the old wrap key and drop all registrations.
            log("Could not persist push revocation")
            state = PushState()
            attempt("Could not clear the encrypted push store", Unit) { store.clear() }
            false
        }
    }

    private inline fun <T> attempt(message: String?, fallback: T, operation: () -> T): T = try {
        operation()
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        if (message != null) log(message)
        fallback
    }

    private class RegistrationPlan(
        val ticket: Long,
        val tokenGeneration: String,
        val ref: String?,
        val reusable: PushDevice?,
    )
}
