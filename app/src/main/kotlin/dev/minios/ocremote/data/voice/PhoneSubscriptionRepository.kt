package dev.minios.ocremote.data.voice

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import dev.minios.ocremote.logging.AppLogger as Log

/** Process-wide refresh/storage owner shared by settings and foreground call leases. */
@Singleton
class PhoneSubscriptionRepository internal constructor(
    private val store: PhoneSubscriptionPersistence,
    private val auth: PhoneSubscriptionAuth,
    private val now: () -> Long = System::currentTimeMillis,
) {
    @Inject constructor(@ApplicationContext context: Context, json: Json, proxy: VoiceProxyRepository) : this(
        PhoneSubscriptionStore(context, json), subscriptionNetworkAuth(json, proxy),
    )

    private val mutex = Mutex()
    private var records: PhoneSubscriptionRecords? = null
    @Volatile private var generation = 0L
    private var authJob: Job? = null
    private val operations = ConcurrentHashMap<Job, String>()
    private val blocked = ConcurrentHashMap.newKeySet<String>()
    private val _state = MutableStateFlow(PhoneSubscriptionState())
    val state = _state.asStateFlow()

    private fun loadLocked(): PhoneSubscriptionRecords = records ?: (store.read()
        ?: PhoneSubscriptionRecords(hostId = "urn:uuid:${UUID.randomUUID()}").also(store::write))
        .also { records = it; publish() }

    private fun publish() {
        _state.update { status -> status.copy(accounts = records?.accounts.orEmpty().map { account ->
            val tokens = account.tokens
            PhoneSubscriptionAccountLabel(account.key, "${account.email ?: "ChatGPT"} · ${account.key.take(8)}",
                tokens != null && account.key !in blocked && tokens.refreshExpiresAt > now(),
                tokens != null && DIRECT_SCOPE in tokens.scopes,
                tokens != null || account.pendingRefresh != null || account.revocationUnconfirmed,
                account.revocationUnconfirmed)
        } + records?.pending.orEmpty().map { pending ->
            PhoneSubscriptionAccountLabel(pending.key, "ChatGPT · ${pending.key.take(8)}", false, false)
        }) }
    }

    suspend fun inspect() = withContext(Dispatchers.IO) {
        try { mutex.withLock { loadLocked(); publish() } }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { problem(PhoneSubscriptionFailure.Kind.STORAGE) }
    }

    /** Does not select an account, reasoning source or model. New identity is committed only after validation. */
    internal suspend fun signIn(key: String?, page: PhoneSubscriptionPage = PhoneSubscriptionPage(), openBrowser: suspend (String) -> Unit) = coroutineScope {
        val job = currentCoroutineContext().job
        authJob?.cancel()
        authJob = job
        val token = ++generation
        _state.update { it.copy(busy = true, error = null, errorAccount = null) }
        var ownedListener: PhoneSubscriptionLoopback? = null
        try {
            val pair = withContext(Dispatchers.IO) { mutex.withLock {
                val saved = loadLocked()
                saved.hostId to key?.let { id -> saved.accounts.singleOrNull { it.key == id } }
            } }
            val pending = withContext(Dispatchers.IO) { mutex.withLock {
                loadLocked().pending.singleOrNull { it.key == key }
            } }
            require(key == null || pair.second != null || pending != null)
            val listener = withContext(Dispatchers.IO) { PhoneSubscriptionLoopback().also { ownedListener = it } }
            listener.use {
                val previous = pair.second
                val attempt = PhoneSubscriptionAttempt(subscriptionRandom(), subscriptionRandom(), subscriptionRandom(),
                    listener.redirect, previous?.clientId ?: pending?.clientId)
                openBrowser(attempt.authorizationUrl(pair.first, previous))
                listener.receive(attempt, page) { (issued, code) ->
                    // Retain a newly issued registration even if code redemption requires a fresh OAuth attempt.
                    val registrationKey = previous?.key ?: pending?.key ?: UUID.randomUUID().toString()
                    withContext(Dispatchers.IO) { mutex.withLock {
                        ensureActive()
                        check(token == generation)
                        val current = loadLocked()
                        if (current.accounts.none { account -> account.clientId == issued } &&
                            current.pending.none { registration -> registration.clientId == issued }) {
                            val updated = PhoneSubscriptionRecords(hostId = current.hostId, accounts = current.accounts,
                                pending = current.pending + PhoneSubscriptionPending(registrationKey, issued))
                            require(updated.accounts.size + updated.pending.size <= 32)
                            store.write(updated)
                            records = updated
                            publish()
                        }
                    } }
                    val tokens = auth.exchange(issued, code, attempt).withNonce(attempt.nonce)
                    val identity = auth.identity(tokens.id, issued, attempt.nonce)
                    if (previous != null && (identity.issuer != previous.issuer || identity.subject != previous.subject))
                        throw PhoneSubscriptionFailure(PhoneSubscriptionFailure.Kind.IDENTITY)
                    withContext(Dispatchers.IO) { mutex.withLock {
                        ensureActive()
                        check(token == generation)
                        val current = loadLocked()
                        val collision = current.accounts.singleOrNull { it.clientId == issued }
                        if (collision != null && (collision.subject != identity.subject || collision.issuer != identity.issuer))
                            throw PhoneSubscriptionFailure(PhoneSubscriptionFailure.Kind.IDENTITY)
                        val account = PhoneSubscriptionAccount(previous?.key ?: collision?.key ?: registrationKey,
                            issued, identity.issuer, identity.subject, identity.email, tokens,
                            previous?.welcomed ?: collision?.welcomed ?: false)
                        val updated = PhoneSubscriptionRecords(hostId = current.hostId,
                            accounts = current.accounts.filterNot { it.key == account.key } + account,
                            pending = current.pending.filterNot { it.clientId == issued })
                        require(updated.accounts.size <= 32)
                        store.write(updated)
                        store.allow(account.key)
                        records = updated
                        blocked.remove(account.key)
                        publish()
                        _state.update {
                            if (it.revocationAccount == account.key) it.copy(remoteRevocationUnconfirmed = false, revocationAccount = null)
                            else it
                        }
                        if (!account.welcomed && DIRECT_SCOPE in tokens.scopes)
                            _state.update { it.copy(welcomeAccount = account.key) }
                        if (DIRECT_SCOPE !in tokens.scopes) problem(PhoneSubscriptionFailure.Kind.PLAN_DISABLED)
                    } }
                    true
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            Log.e("PhoneSubscription", "Phone sign-in failed (details redacted)")
            if (token == generation) problem((e as? PhoneSubscriptionFailure)?.kind
                ?: PhoneSubscriptionFailure.Kind.AUTHORIZATION)
        } finally {
            ownedListener?.close()
            if (token == generation) _state.update { it.copy(busy = false) }
            if (authJob === job) authJob = null
        }
    }

    fun cancelSignIn() { generation++; authJob?.cancel(); authJob = null; _state.update { it.copy(busy = false) } }

    suspend fun welcomeDismissed(key: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val current = loadLocked()
            val updated = PhoneSubscriptionRecords(hostId = current.hostId, accounts = current.accounts.map {
                if (it.key != key) it else PhoneSubscriptionAccount(it.key, it.clientId, it.issuer, it.subject, it.email,
                    it.tokens, true, it.pendingRefresh, it.revocationUnconfirmed)
            }, pending = current.pending)
            store.write(updated)
            records = updated
            _state.update { it.copy(welcomeAccount = null) }
        }
    }

    /** Every request gets its own cancelable child. Logout cancels catalog, refresh and inference immediately. */
    suspend fun <T> withAccess(key: String, block: suspend (String) -> T): T = coroutineScope {
        val job = currentCoroutineContext().job
        operations[job] = key
        try {
            check(key !in blocked)
            val access = withContext(Dispatchers.IO) { mutex.withLock {
                ensureActive()
                check(key !in blocked)
                val current = loadLocked()
                var account = current.accounts.single { it.key == key }
                var tokens = account.tokens ?: throw PhoneSubscriptionFailure(PhoneSubscriptionFailure.Kind.AUTHORIZATION)
                if (DIRECT_SCOPE !in tokens.scopes) throw PhoneSubscriptionFailure(PhoneSubscriptionFailure.Kind.PLAN_DISABLED)
                if (tokens.refreshExpiresAt <= now()) {
                    clearLocked(account)
                    throw PhoneSubscriptionFailure(PhoneSubscriptionFailure.Kind.REFRESH)
                }
                if (tokens.expiresAt <= now() + 60_000 &&
                    (tokens.earliestRefreshAt == null || tokens.earliestRefreshAt <= now())) {
                    tokens = rotateLocked(account)
                }
                if (tokens.expiresAt <= now()) throw PhoneSubscriptionFailure(PhoneSubscriptionFailure.Kind.REFRESH)
                if (DIRECT_SCOPE !in tokens.scopes) throw PhoneSubscriptionFailure(PhoneSubscriptionFailure.Kind.PLAN_DISABLED)
                tokens.access
            } }
            ensureActive()
            check(key !in blocked)
            val result = block(access)
            _state.update { if (it.errorAccount == key) it.copy(error = null, errorAccount = null) else it }
            result
        } catch (e: PhoneSubscriptionFailure) {
            Log.e("PhoneSubscription", "Direct request failed kind=${e.kind} status=${e.status}" +
                " code=${e.code} param=${e.errorParam} shape=${e.bodyShape} request=${e.requestId}" +
                " stage=${e.stage} ${e.diagnostic.orEmpty()}")
            _state.update { it.copy(error = e.code ?: e.kind.name, errorAccount = key) }
            throw e
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            val kind = if (e is java.io.IOException) PhoneSubscriptionFailure.Kind.NETWORK
                else PhoneSubscriptionFailure.Kind.PROTOCOL
            Log.e("PhoneSubscription", "Direct request failed kind=$kind ${subscriptionExceptionFields(e)}")
            problem(kind)
            _state.update { it.copy(errorAccount = key) }
            throw PhoneSubscriptionFailure(kind)
        } finally { operations.remove(job) }
    }

    suspend fun catalog(key: String): List<PhoneSubscriptionModel> = withAccess(key) { access ->
        val root = auth.modelCatalog(access)
        subscriptionAtStage(PhoneSubscriptionStage.CATALOG_DECODE, 200) { decodeModels(root) }
            .also { Log.i("PhoneSubscription", "Catalog loaded models=${it.size}") }
    }

    suspend fun signOut(key: String) {
        blocked.add(key)
        cancelSignIn()
        operations.forEach { (job, account) -> if (account == key) job.cancel() }
        // Local cleanup must finish even if UI detaches while revocation is pending.
        withContext(NonCancellable + Dispatchers.IO) {
            mutex.withLock {
                val account = loadLocked().accounts.single { it.key == key }
                val refresh = account.pendingRefresh ?: account.tokens?.refresh
                var confirmed = refresh == null && !account.revocationUnconfirmed
                try {
                    if (refresh != null) confirmed = withTimeout(8000) { auth.revoke(account, refresh) }
                } catch (_: Exception) { Log.e("PhoneSubscription", "Remote session revocation not confirmed") }
                finally {
                    clearLocked(account, unconfirmed = !confirmed)
                    _state.update { it.copy(remoteRevocationUnconfirmed = !confirmed, revocationAccount = key) }
                }
            }
        }
    }

    /** The write-ahead barrier makes the old set unusable after restart even if later writes fail.
     * Quarantine holds ONLY the replacement refresh token for explicit logout, never its access/ID token.
     */
    private suspend fun rotateLocked(account: PhoneSubscriptionAccount): PhoneSubscriptionTokens = withContext(NonCancellable) {
        // Do not begin a consuming network grant if the rollback barrier cannot be made durable.
        try { store.beginRotation(account.key) }
        catch (_: Exception) { throw PhoneSubscriptionFailure(PhoneSubscriptionFailure.Kind.STORAGE) }
        var replacement: PhoneSubscriptionTokens? = null
        try {
            withTimeout(30_000) {
                val renewed = auth.refresh(account).withNonce(account.tokens?.nonce)
                replacement = renewed
                quarantineRotationLocked(account, renewed.refresh)
                val identity = auth.identity(renewed.id, account.clientId, account.tokens?.nonce, requireNonce = false)
                if (identity.issuer != account.issuer || identity.subject != account.subject)
                    throw PhoneSubscriptionFailure(PhoneSubscriptionFailure.Kind.IDENTITY)
                val current = requireNotNull(records)
                val updated = PhoneSubscriptionRecords(hostId = current.hostId, pending = current.pending,
                    accounts = current.accounts.map { if (it.key == account.key) account.withTokens(renewed) else it })
                store.write(updated)
                store.allow(account.key)
                records = updated
                publish()
                renewed
            }
        } catch (e: Exception) {
            val received = replacement
            if (received != null) {
                // Neither downstream validation nor persistence failure can reinstall the consumed old set.
                runCatching { quarantineRotationLocked(account, received.refresh) }.onFailure {
                    problem(PhoneSubscriptionFailure.Kind.STORAGE)
                }
                publish()
            } else if (e is PhoneSubscriptionFailure && e.kind == PhoneSubscriptionFailure.Kind.HTTP &&
                e.code !in TERMINAL_REFRESH_CODES) {
                // An explicit unsuccessful grant did not return a replacement. Preserve the original grant.
                try { store.allow(account.key) }
                catch (_: Exception) {
                    runCatching { quarantineRotationLocked(account, null) }
                    publish()
                    throw PhoneSubscriptionFailure(PhoneSubscriptionFailure.Kind.STORAGE)
                }
            } else {
                // Missing/uncertain response or terminal grant error: no stale refresh/revocation guess.
                runCatching { quarantineRotationLocked(account, null) }.onFailure {
                    problem(PhoneSubscriptionFailure.Kind.STORAGE)
                }
                publish()
            }
            throw e
        }
    }

    private fun quarantineRotationLocked(account: PhoneSubscriptionAccount, refresh: String?) {
        val current = requireNotNull(records)
        val updated = PhoneSubscriptionRecords(hostId = current.hostId, pending = current.pending,
            accounts = current.accounts.map { if (it.key == account.key) account.quarantined(refresh) else it })
        records = updated
        store.write(updated)
    }

    private fun clearLocked(account: PhoneSubscriptionAccount, unconfirmed: Boolean = account.revocationUnconfirmed) {
        val current = requireNotNull(records)
        val updated = PhoneSubscriptionRecords(hostId = current.hostId, accounts = current.accounts.map {
            if (it.key == account.key) it.cleared(unconfirmed) else it
        }, pending = current.pending)
        records = updated
        val barrier = runCatching { store.forget(account.key) }.isSuccess
        val cleared = runCatching { store.write(updated) }.isSuccess
        if (!barrier || !cleared) {
            // Selected-account barrier prevents resurrection without deleting other accounts/host mappings.
            problem(PhoneSubscriptionFailure.Kind.STORAGE)
        }
        _state.update { status -> status.copy(
            welcomeAccount = status.welcomeAccount.takeUnless { it == account.key },
            error = status.error.takeUnless { status.errorAccount == account.key },
            errorAccount = status.errorAccount.takeUnless { it == account.key },
        ) }
        publish()
        if (!barrier && !cleared) throw PhoneSubscriptionFailure(PhoneSubscriptionFailure.Kind.STORAGE)
    }

    private fun problem(kind: PhoneSubscriptionFailure.Kind) {
        _state.update { it.copy(error = kind.name, errorAccount = null) }
    }

    internal companion object {
        val TERMINAL_REFRESH_CODES = setOf("invalid_grant", "invalid_refresh_token", "token_expired",
            "refresh_token_expired", "refresh_token_invalidated", "refresh_token_reused")

        fun decodeModels(root: JsonObject): List<PhoneSubscriptionModel> {
            val models = root["models"] as? JsonArray ?: throw PhoneSubscriptionFailure(PhoneSubscriptionFailure.Kind.PROTOCOL)
            require(models.size <= 2048)
            return models.map { it.jsonObject }.filter { it.subscriptionString("visibility") == "list" }.map {
                PhoneSubscriptionModel(requireNotNull(it.subscriptionString("slug")).also { slug ->
                    require(slug.length in 1..256 && slug.none(Char::isISOControl))
                }, requireNotNull(it.subscriptionString("display_name")).also { name ->
                    require(name.length in 1..256 && name.none(Char::isISOControl))
                })
            }.also { require(it.map { model -> model.slug }.distinct().size == it.size) }
        }
    }
}
