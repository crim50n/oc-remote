package dev.minios.ocremote.data.repository

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.minios.ocremote.data.sync.DocumentSyncTransport
import dev.minios.ocremote.data.sync.GistSyncTransport
import dev.minios.ocremote.data.sync.LocalSyncSecretStore
import dev.minios.ocremote.data.sync.PasswordSecrets
import dev.minios.ocremote.data.sync.RemoteSyncFile
import dev.minios.ocremote.data.sync.SyncDecision
import dev.minios.ocremote.data.sync.SyncConflictNotifier
import dev.minios.ocremote.data.sync.SyncConflictSummary
import dev.minios.ocremote.data.sync.SyncConflictPreference
import dev.minios.ocremote.data.sync.SemanticSyncData
import dev.minios.ocremote.data.sync.SyncPayload
import dev.minios.ocremote.data.sync.SyncTransport
import dev.minios.ocremote.data.sync.canonicalizeSyncData
import dev.minios.ocremote.data.sync.mergeSyncData
import dev.minios.ocremote.data.sync.mergeSyncApiKeys
import dev.minios.ocremote.data.sync.preserveOpaqueCredentials
import dev.minios.ocremote.data.sync.SyncConflictArea
import dev.minios.ocremote.data.sync.WebDavSyncTransport
import dev.minios.ocremote.data.sync.decideSync
import dev.minios.ocremote.data.sync.decodeSyncPayload
import dev.minios.ocremote.data.sync.decryptSyncSecrets
import dev.minios.ocremote.data.sync.encryptSyncSecrets
import dev.minios.ocremote.data.sync.buildSyncConflictSummary
import dev.minios.ocremote.data.sync.sameSyncDestination
import dev.minios.ocremote.data.sync.verifySyncPassphraseChange
import dev.minios.ocremote.data.voice.PhoneApiKeyRecord
import dev.minios.ocremote.data.voice.PhoneApiKeyStorage
import io.ktor.client.HttpClient
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.MessageDigest
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

enum class SyncBackend { NONE, GIST, WEBDAV, DOCUMENT }
enum class SyncStatus { DISCONNECTED, IDLE, SYNCING, CONFLICT, PARTIAL, ERROR }
enum class BackendSyncStatus { DISABLED, IDLE, SYNCING, CONFLICT, DIVERGED, ERROR }

data class SyncTargetConfig(
    val enabled: Boolean = false,
    val endpoint: String = "",
    val username: String = "",
)

data class SyncConfig(
    val primaryBackend: SyncBackend = SyncBackend.NONE,
    val gist: SyncTargetConfig = SyncTargetConfig(),
    val webDav: SyncTargetConfig = SyncTargetConfig(),
    val document: SyncTargetConfig = SyncTargetConfig(),
    val autoSync: Boolean = false,
    val includeEncryptedPasswords: Boolean = false,
) {
    fun target(backend: SyncBackend): SyncTargetConfig = when (backend) {
        SyncBackend.GIST -> gist
        SyncBackend.WEBDAV -> webDav
        SyncBackend.DOCUMENT -> document
        SyncBackend.NONE -> SyncTargetConfig()
    }

    val enabledBackends: List<SyncBackend>
        get() = buildList {
            if (gist.enabled) add(SyncBackend.GIST)
            if (webDav.enabled) add(SyncBackend.WEBDAV)
            if (document.enabled) add(SyncBackend.DOCUMENT)
        }
}

data class BackendSyncState(
    val status: BackendSyncStatus = BackendSyncStatus.DISABLED,
    val remoteRevision: String? = null,
    val acknowledgedContentHash: String? = null,
    val lastSyncTimestamp: Long? = null,
    val error: String? = null,
)

data class SyncState(
    val config: SyncConfig = SyncConfig(),
    val hasGithubToken: Boolean = false,
    val hasWebDavPassword: Boolean = false,
    val hasSyncPassphrase: Boolean = false,
    val gistState: BackendSyncState = BackendSyncState(),
    val webDavState: BackendSyncState = BackendSyncState(),
    val documentState: BackendSyncState = BackendSyncState(),
    val lastLocalPayloadHash: String? = null,
    val generation: Long = 0,
    val lastSyncTimestamp: Long? = null,
    val status: SyncStatus = SyncStatus.DISCONNECTED,
    val error: String? = null,
    val conflictSummary: SyncConflictSummary? = null,
    /** Process-local operation ownership; the stored last status is not a lease. */
    val isSyncRunning: Boolean = false,
) {
    fun backendState(backend: SyncBackend): BackendSyncState = when (backend) {
        SyncBackend.GIST -> gistState
        SyncBackend.WEBDAV -> webDavState
        SyncBackend.DOCUMENT -> documentState
        SyncBackend.NONE -> BackendSyncState()
    }
}

internal fun SyncState.withLiveSyncStatus(running: Boolean): SyncState {
    fun BackendSyncState.recover(): BackendSyncState = if (!running && status == BackendSyncStatus.SYNCING) {
        copy(status = if (conflictSummary != null) BackendSyncStatus.CONFLICT else BackendSyncStatus.IDLE)
    } else this
    val visibleStatus = when {
        running -> SyncStatus.SYNCING
        status != SyncStatus.SYNCING -> status
        config.primaryBackend == SyncBackend.NONE -> SyncStatus.DISCONNECTED
        conflictSummary != null -> SyncStatus.CONFLICT
        else -> SyncStatus.IDLE
    }
    return copy(
        gistState = gistState.recover(),
        webDavState = webDavState.recover(),
        documentState = documentState.recover(),
        status = visibleStatus,
        isSyncRunning = running,
    )
}

internal fun migrateSingleBackendSyncConfig(
    backend: SyncBackend,
    endpoint: String,
    username: String,
    autoSync: Boolean,
    includeEncryptedPasswords: Boolean,
): SyncConfig = SyncConfig(
    primaryBackend = backend,
    gist = SyncTargetConfig(
        enabled = backend == SyncBackend.GIST,
        endpoint = endpoint.takeIf { backend == SyncBackend.GIST }.orEmpty(),
    ),
    webDav = SyncTargetConfig(
        enabled = backend == SyncBackend.WEBDAV,
        endpoint = endpoint.takeIf { backend == SyncBackend.WEBDAV }.orEmpty(),
        username = username.takeIf { backend == SyncBackend.WEBDAV }.orEmpty(),
    ),
    autoSync = autoSync,
    includeEncryptedPasswords = includeEncryptedPasswords,
)

internal fun requireSingleSyncStorage(config: SyncConfig) {
    require(config.primaryBackend != SyncBackend.NONE) { "Choose a sync storage" }
    require(config.enabledBackends.size == 1 && config.target(config.primaryBackend).enabled) {
        "Choose exactly one sync storage"
    }
}

internal fun requireActiveSyncRestoreSource(active: SyncBackend, requested: SyncBackend?): SyncBackend {
    require(active != SyncBackend.NONE && (requested == null || requested == active)) {
        "The selected sync storage is not enabled"
    }
    return active
}

@Singleton
class SyncRepository @Inject constructor(
    private val dataStore: DataStore<Preferences>,
    private val settingsRepository: SettingsRepository,
    private val serverRepository: ServerRepository,
    private val diagnosticLogRepository: DiagnosticLogRepository,
    private val secretStore: LocalSyncSecretStore,
    private val client: HttpClient,
    private val json: Json,
    private val conflictNotifier: SyncConflictNotifier,
    @ApplicationContext private val context: Context,
) {
    private val syncMutex = Mutex()
    private val syncRunning = MutableStateFlow(false)
    private val phoneApiKeys by lazy { PhoneApiKeyStorage(context) }

    val state: Flow<SyncState> = combine(dataStore.data, syncRunning) { preferences, running ->
        stateFrom(preferences).withLiveSyncStatus(running)
    }

    private suspend fun <T> withSyncOperation(block: suspend () -> T): T = syncMutex.withLock {
        syncRunning.value = true
        try {
            block()
        } finally {
            syncRunning.value = false
        }
    }

    suspend fun setAutomaticSync(enabled: Boolean) = syncMutex.withLock {
        // Finish persistence and scheduling together even if the settings screen is closed.
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            val preferences = dataStore.edit { it[AUTO_SYNC] = enabled }
            val config = stateFrom(preferences).config
            dev.minios.ocremote.data.sync.SyncWorkScheduler.update(context, config.autoSync, config.primaryBackend)
        }
    }

    suspend fun configure(
        config: SyncConfig,
        githubToken: String? = null,
        webDavPassword: String? = null,
        syncPassphrase: String? = null,
    ) = syncMutex.withLock {
        requireSingleSyncStorage(config)
        val previousPreferences = dataStore.data.first()
        val previous = configFrom(previousPreferences)
        val backend = config.primaryBackend
        val requestedTarget = config.target(backend)
        val target = requestedTarget.copy(
            endpoint = requestedTarget.endpoint.trim(),
            username = requestedTarget.username.trim(),
        )
        val previousTarget = previous.target(backend)
        val sameEndpoint = sameSyncDestination(backend, previousTarget.endpoint, target.endpoint)
        val targetChanged = !sameEndpoint || previousTarget.username != target.username
        val destinationChanged = previous.primaryBackend != backend || targetChanged
        val transportSecretKey = when (backend) {
            SyncBackend.GIST -> LocalSyncSecretStore.SecretKey.GITHUB_TOKEN
            SyncBackend.WEBDAV -> LocalSyncSecretStore.SecretKey.WEBDAV_PASSWORD
            else -> null
        }
        val proposedTransportSecret = when (backend) {
            SyncBackend.GIST -> githubToken
            SyncBackend.WEBDAV -> webDavPassword
            else -> null
        }?.takeIf(String::isNotBlank)
        if (backend == SyncBackend.GIST) {
            require(target.endpoint.isBlank() || GistSyncTransport.parseGistId(target.endpoint) != null) {
                "Enter a valid Gist ID or URL"
            }
            require(proposedTransportSecret != null || hasSecret(LocalSyncSecretStore.SecretKey.GITHUB_TOKEN)) {
                "GitHub token is required"
            }
        }
        if (backend == SyncBackend.WEBDAV) {
            require(target.endpoint.isNotBlank()) { "A WebDAV file URL is required" }
            require(proposedTransportSecret != null || hasSecret(LocalSyncSecretStore.SecretKey.WEBDAV_PASSWORD)) {
                "WebDAV password is required"
            }
        }
        if (backend == SyncBackend.DOCUMENT) {
            val uri = Uri.parse(target.endpoint)
            require(uri.scheme == CONTENT_RESOLVER_SCHEME) { "Choose a sync file through the system file picker" }
            val permission = context.contentResolver.persistedUriPermissions.firstOrNull { it.uri == uri }
            require(permission?.isReadPermission == true && permission.isWritePermission) {
                DocumentSyncTransport.PERMISSION_ERROR
            }
        }
        val storedPassphrase = secretStore.get(LocalSyncSecretStore.SecretKey.SYNC_PASSPHRASE)
        if (config.includeEncryptedPasswords) {
            require(!syncPassphrase.isNullOrBlank() || !storedPassphrase.isNullOrBlank()) {
                "A sync passphrase is required to include credentials"
            }
        }
        val newPassphrase = syncPassphrase?.takeIf {
            config.includeEncryptedPasswords && it.isNotBlank() && it != storedPassphrase
        }
        val keepBaseline = if (newPassphrase != null) {
            val sameDestination = previous.primaryBackend == backend && sameEndpoint
            val baseline = previousPreferences[BASELINE_PAYLOAD].takeIf { sameDestination }
            val allowMissingRemote = when (backend) {
                SyncBackend.GIST -> target.endpoint.isBlank() // A 404 for an explicit Gist can mean no access.
                SyncBackend.WEBDAV -> !sameEndpoint // Do not infer that a remembered file is empty from a 404.
                SyncBackend.DOCUMENT -> true // Null means a provider returned an empty document.
                SyncBackend.NONE -> false
            }
            // Verify before writing any supplied secret or changing the last good baseline.
            withContext(Dispatchers.Default) {
                json.verifySyncPassphraseChange(
                    proposedPassphrase = newPassphrase,
                    replacesStoredPassphrase = !storedPassphrase.isNullOrBlank(),
                    baselineContent = baseline,
                    allowMissingRemote = allowMissingRemote,
                ) {
                    transport(backend, target, proposedTransportSecret).read()?.content
                }
            }
        } else {
            false
        }
        currentCoroutineContext().ensureActive()
        if (transportSecretKey != null && proposedTransportSecret != null) {
            secretStore.put(transportSecretKey, proposedTransportSecret)
        }
        if (!config.includeEncryptedPasswords) {
            secretStore.put(LocalSyncSecretStore.SecretKey.SYNC_PASSPHRASE, null)
        } else if (newPassphrase != null) {
            secretStore.put(LocalSyncSecretStore.SecretKey.SYNC_PASSPHRASE, newPassphrase)
        }

        dataStore.edit { preferences ->
            if (preferences[PRIMARY_BACKEND] == null) {
                val legacyBackend = previous.primaryBackend
                if (legacyBackend != SyncBackend.NONE) {
                    // Remember the legacy destination even if the first save activates a different backend.
                    writeTargetAddress(preferences, legacyBackend, previous.target(legacyBackend))
                    preferences[LEGACY_REVISION]?.let {
                        preferences[backendRevisionKey(legacyBackend)] = it
                    }
                    preferences[LEGACY_LAST_SYNC]?.let {
                        preferences[backendLastSyncKey(legacyBackend)] = it
                    }
                }
                preferences[LEGACY_LOCAL_HASH]?.let { preferences[LOCAL_HASH] = it }
                preferences[LEGACY_LAST_SYNC]?.let { preferences[LAST_SYNC] = it }
            }
            preferences[PRIMARY_BACKEND] = backend.name
            SyncBackend.entries.filterNot { it == SyncBackend.NONE }.forEach {
                preferences[targetEnabledKey(it)] = it == backend
            }
            writeTargetAddress(preferences, backend, target)
            preferences[AUTO_SYNC] = config.autoSync
            preferences[INCLUDE_PASSWORDS] = config.includeEncryptedPasswords
            if (targetChanged) clearBackendMetadata(preferences, backend)
            if (destinationChanged) {
                preferences[backendStatusKey(backend)] = BackendSyncStatus.IDLE.name
                preferences.remove(backendErrorKey(backend))
                preferences.remove(CONFLICT_SUMMARY)
            }
            val overallStatus = configuredOverallStatus(preferences, backend)
            preferences[STATUS] = overallStatus.name
            if (overallStatus == SyncStatus.IDLE) {
                preferences.remove(ERROR)
            }
            if (destinationChanged || (newPassphrase != null && !keepBaseline)) {
                preferences.remove(LOCAL_HASH)
                preferences.remove(BASELINE_PAYLOAD)
            }
            removeLegacyConfig(preferences)
        }
        if (destinationChanged) conflictNotifier.cancel()
        if (backend == SyncBackend.DOCUMENT && previousTarget.endpoint.isNotBlank() && !sameEndpoint) {
            releaseDocumentPermission(Uri.parse(previousTarget.endpoint))
        }
    }

    suspend fun syncNow(): SyncDecision = withSyncOperation {
        val current = configuredState()
        val primary = current.config.primaryBackend
        saveStatus(SyncStatus.SYNCING)
        saveBackendStatus(primary, BackendSyncStatus.SYNCING)
        try {
            val includePasswords = current.config.includeEncryptedPasswords
            val localKeys = snapshotApiKeys(includePasswords)
            val localData = localSemanticData(includePasswords, localKeys)
            val localHash = semanticHash(localData, includePasswords)
            val primaryTransport = transport(primary, current.config.target(primary))
            val remote = primaryTransport.read()
            val primaryState = current.backendState(primary)
            val remoteContentHash = remote?.content?.let(::contentHash)
            val storedMarker = primaryState.remoteRevision ?: primaryState.acknowledgedContentHash
            val remoteMarker = remote?.revision ?: remoteContentHash
            val baselineData = loadBaseline(includePasswords)
            val decision: SyncDecision
            val canonical: CanonicalSync
            if (remote == null) {
                decision = SyncDecision.MISSING_UPLOAD
                val recovered = localData.copy(apiKeys = mergeSyncApiKeys(
                    baselineData?.apiKeys.orEmpty(), localData.apiKeys, emptyMap(),
                ).keys)
                canonical = uploadSemantic(current, primaryTransport, null, recovered, includePasswords)
                if (recovered != localData) {
                    applySemanticPreservingConcurrent(localData, recovered, includePasswords, localKeys)
                }
            } else {
                val remotePayload = decodePayload(remote.content)
                val remoteData = semanticData(
                    remotePayload,
                    fallback = baselineData ?: localData,
                    includePasswords = includePasswords,
                )
                val resolvedData = if (baselineData == null) {
                    val keys = mergeSyncApiKeys(emptyMap(), localData.apiKeys, remoteData.apiKeys)
                    val regularDecision = if (
                        localData.copy(apiKeys = emptyMap()) == remoteData.copy(apiKeys = emptyMap())
                    ) {
                        SyncDecision.UP_TO_DATE
                    } else {
                        decideSync(
                            remoteExists = true,
                            storedRevision = storedMarker,
                            remoteRevision = remoteMarker,
                            storedLocalHash = current.lastLocalPayloadHash,
                            localHash = localPayloadHash(localData, includePasswords),
                        )
                    }
                    if (regularDecision == SyncDecision.CONFLICT || keys.conflictCount > 0) {
                        saveSyncConflict(
                            current = current,
                            primary = primary,
                            local = localData,
                            remote = remoteData,
                            remotePayload = remotePayload,
                            localHash = localHash,
                            remoteMarker = remoteMarker,
                            storedMarker = storedMarker,
                            noBaselineKeyConflicts = keys.conflictCount,
                        )
                        return@withSyncOperation SyncDecision.CONFLICT
                    }
                    val chosen = if (regularDecision == SyncDecision.PUSH_LOCAL) localData else remoteData
                    chosen.copy(apiKeys = keys.keys)
                } else {
                    val merged = mergeSyncData(baselineData, localData, remoteData, json)
                    if (merged.hasConflicts) {
                        saveSyncConflict(
                            current = current,
                            primary = primary,
                            local = localData,
                            remote = remoteData,
                            remotePayload = remotePayload,
                            localHash = localHash,
                            remoteMarker = remoteMarker,
                            storedMarker = storedMarker,
                            conflictCounts = merged.conflictCounts,
                        )
                        return@withSyncOperation SyncDecision.CONFLICT
                    }
                    merged.data
                }
                if (resolvedData == remoteData) {
                    decision = if (localData == resolvedData) SyncDecision.UP_TO_DATE else SyncDecision.PULL_REMOTE
                    if (localData != resolvedData) {
                        applySemanticPreservingConcurrent(localData, resolvedData, includePasswords, localKeys)
                    }
                    canonical = acceptRemote(
                        current, primaryTransport, remote, remotePayload, resolvedData, includePasswords,
                    )
                } else {
                    decision = SyncDecision.PUSH_LOCAL
                    canonical = uploadSemantic(current, primaryTransport, remote, resolvedData, includePasswords)
                    if (localData != resolvedData) {
                        applySemanticPreservingConcurrent(localData, resolvedData, includePasswords, localKeys)
                    }
                }
            }
            saveCanonical(primary, canonical)
            saveStatus(SyncStatus.IDLE)
            decision
        } catch (e: Exception) {
            if (current.conflictSummary != null) {
                saveBackendStatus(primary, BackendSyncStatus.CONFLICT, e.message ?: "Sync failed")
                saveStatus(SyncStatus.CONFLICT, e.message ?: "Sync failed")
            } else {
                saveBackendStatus(primary, BackendSyncStatus.ERROR, e.message ?: "Sync failed")
                saveStatus(SyncStatus.ERROR, e.message ?: "Sync failed")
            }
            throw e
        }
    }

    suspend fun forceUpload() = withSyncOperation {
        val current = configuredState()
        val primary = current.config.primaryBackend
        saveStatus(SyncStatus.SYNCING)
        saveBackendStatus(primary, BackendSyncStatus.SYNCING)
        try {
            val includePasswords = current.config.includeEncryptedPasswords
            val localKeys = snapshotApiKeys(includePasswords)
            val localData = localSemanticData(includePasswords, localKeys)
            val transport = transport(primary, current.config.target(primary))
            val remote = transport.read()
            val baselineData = loadBaseline(includePasswords)
            val remoteData = remote?.let {
                val payload = decodePayload(it.content)
                // A legacy password-only file can be explicitly replaced after changing the
                // passphrase. Never overwrite unreadable version-2 API key records this way.
                if (baselineData == null && payload.version == SyncPayload.VERSION) null
                else semanticData(payload, baselineData, includePasswords)
            }
            val resolvedData = if (remoteData != null && baselineData != null) {
                mergeSyncData(
                    baselineData,
                    localData,
                    remoteData,
                    json,
                    SyncConflictPreference.LOCAL,
                ).data
            } else {
                localData.copy(apiKeys = mergeSyncApiKeys(
                    baselineData?.apiKeys.orEmpty(),
                    localData.apiKeys,
                    remoteData?.apiKeys.orEmpty(),
                    SyncConflictPreference.LOCAL,
                ).keys)
            }
            val canonical = uploadSemantic(current, transport, remote, resolvedData, includePasswords)
            if (resolvedData != localData) {
                applySemanticPreservingConcurrent(localData, resolvedData, includePasswords, localKeys)
            }
            saveCanonical(primary, canonical)
            saveStatus(SyncStatus.IDLE)
        } catch (e: Exception) {
            if (current.conflictSummary != null) {
                saveBackendStatus(primary, BackendSyncStatus.CONFLICT, e.message ?: "Sync failed")
                saveStatus(SyncStatus.CONFLICT, e.message ?: "Sync failed")
            } else {
                saveBackendStatus(primary, BackendSyncStatus.ERROR, e.message ?: "Sync failed")
                saveStatus(SyncStatus.ERROR, e.message ?: "Sync failed")
            }
            throw e
        }
    }

    suspend fun forceDownload(source: SyncBackend? = null) = withSyncOperation {
        val current = configuredState()
        val selected = requireActiveSyncRestoreSource(current.config.primaryBackend, source)
        saveStatus(SyncStatus.SYNCING)
        saveBackendStatus(selected, BackendSyncStatus.SYNCING)
        try {
            val sourceTransport = transport(selected, current.config.target(selected))
            val remote = sourceTransport.read() ?: throw IllegalStateException("No remote sync file exists")
            val includePasswords = current.config.includeEncryptedPasswords
            val localKeys = snapshotApiKeys(includePasswords)
            val localData = localSemanticData(includePasswords, localKeys)
            val remotePayload = decodePayload(remote.content)
            val baselineData = loadBaseline(includePasswords)
            val remoteData = semanticData(remotePayload, baselineData ?: localData, includePasswords)
            val resolvedData = if (baselineData != null) {
                mergeSyncData(
                    baselineData,
                    localData,
                    remoteData,
                    json,
                    SyncConflictPreference.REMOTE,
                ).data
            } else {
                remoteData.copy(apiKeys = mergeSyncApiKeys(
                    emptyMap(), localData.apiKeys, remoteData.apiKeys, SyncConflictPreference.REMOTE,
                ).keys)
            }
            val canonical = if (resolvedData == remoteData) {
                acceptRemote(
                    current,
                    sourceTransport,
                    remote,
                    remotePayload,
                    resolvedData,
                    includePasswords,
                )
            } else {
                uploadSemantic(current, sourceTransport, remote, resolvedData, includePasswords)
            }
            applySemanticPreservingConcurrent(localData, resolvedData, includePasswords, localKeys)
            saveCanonical(selected, canonical)
            saveStatus(SyncStatus.IDLE)
        } catch (e: Exception) {
            if (current.conflictSummary != null) {
                saveBackendStatus(selected, BackendSyncStatus.CONFLICT, e.message ?: "Sync failed")
                saveStatus(SyncStatus.CONFLICT, e.message ?: "Sync failed")
            } else {
                saveBackendStatus(selected, BackendSyncStatus.ERROR, e.message ?: "Sync failed")
                saveStatus(SyncStatus.ERROR, e.message ?: "Sync failed")
            }
            throw e
        }
    }

    suspend fun disconnect() = syncMutex.withLock {
        val documentUri = state.first().config.document.endpoint.takeIf(String::isNotBlank)?.let(Uri::parse)
        secretStore.clearAll()
        dataStore.edit { preferences ->
            preferences.remove(PRIMARY_BACKEND)
            preferences.remove(AUTO_SYNC)
            preferences.remove(INCLUDE_PASSWORDS)
            preferences.remove(LOCAL_HASH)
            preferences.remove(GENERATION)
            preferences.remove(DEVICE_ID)
            preferences.remove(LAST_SYNC)
            preferences.remove(STATUS)
            preferences.remove(ERROR)
            preferences.remove(CONFLICT_SUMMARY)
            preferences.remove(BASELINE_PAYLOAD)
            SyncBackend.entries.filterNot { it == SyncBackend.NONE }.forEach { backend ->
                preferences.remove(targetEnabledKey(backend))
                preferences.remove(targetEndpointKey(backend))
                preferences.remove(targetUsernameKey(backend))
                clearBackendMetadata(preferences, backend)
            }
            removeLegacyConfig(preferences)
            preferences[STATUS] = SyncStatus.DISCONNECTED.name
        }
        documentUri?.let { uri ->
            releaseDocumentPermission(uri)
        }
        conflictNotifier.cancel()
    }

    private suspend fun uploadSemantic(
        current: SyncState,
        transport: SyncTransport,
        remote: RemoteSyncFile?,
        data: SemanticSyncData,
        includePasswords: Boolean,
    ): CanonicalSync {
        val previousPayload = remote?.content?.let(::decodePayload)
        val remoteGeneration = previousPayload?.generation ?: 0
        val generation = maxOf(current.generation, remoteGeneration) + 1
        val payload = encodeSemanticPayload(
            data = data,
            generation = generation,
            parentGeneration = remoteGeneration.takeIf { it > 0 } ?: current.generation.takeIf { it > 0 },
            updatedAt = System.currentTimeMillis(),
            writerDeviceId = ensureDeviceId(),
            includePasswords = includePasswords,
            previousPayload = previousPayload,
        )
        val content = json.encodeToString(payload)
        val verified = writeAndVerify(transport, content, remote)
        return CanonicalSync(
            localHash = semanticHash(data, includePasswords),
            generation = generation,
            remote = verified,
            baselineContent = content,
        )
    }

    private fun canonicalFromRemote(
        remote: RemoteSyncFile,
        remotePayload: SyncPayload,
        data: SemanticSyncData,
        includePasswords: Boolean,
    ): CanonicalSync {
        val baselinePayload = encodeSemanticPayload(
            data = data,
            generation = remotePayload.generation,
            parentGeneration = remotePayload.parentGeneration,
            updatedAt = remotePayload.updatedAt,
            writerDeviceId = remotePayload.writerDeviceId,
            includePasswords = includePasswords,
            previousPayload = remotePayload,
        )
        return CanonicalSync(
            localHash = semanticHash(data, includePasswords),
            generation = remotePayload.generation,
            remote = remote,
            baselineContent = json.encodeToString(baselinePayload),
        )
    }

    private suspend fun acceptRemote(
        current: SyncState,
        transport: SyncTransport,
        remote: RemoteSyncFile,
        remotePayload: SyncPayload,
        data: SemanticSyncData,
        includePasswords: Boolean,
    ): CanonicalSync = if (requiresMaterialization(remotePayload, includePasswords)) {
        uploadSemantic(current, transport, remote, data, includePasswords)
    } else {
        canonicalFromRemote(remote, remotePayload, data, includePasswords)
    }

    private fun requiresMaterialization(payload: SyncPayload, includePasswords: Boolean): Boolean =
        payload.favoriteSessionIds == null ||
            payload.crossServerFavoriteOrder == null ||
            payload.favoriteSessionSnapshots == null ||
            payload.hiddenModels == null ||
            payload.settings.hideToolDetails == null ||
            payload.settings.showLocalRuntime == null ||
            payload.settings.diagnosticLogLevel == null ||
            payload.settings.showTerminalPanelHint == null ||
            (includePasswords && payload.passwordsIncluded != true)

    private suspend fun applySemanticPreservingConcurrent(
        expectedLocal: SemanticSyncData,
        accepted: SemanticSyncData,
        includePasswords: Boolean,
        localKeys: Map<String, PhoneApiKeyRecord>,
    ) {
        val expectedSettings = expectedLocal.copy(apiKeys = emptyMap())
        val acceptedSettings = accepted.copy(apiKeys = emptyMap())
        if (expectedSettings != acceptedSettings) {
            lateinit var applied: SemanticSyncData
            dataStore.edit { preferences ->
                val current = semanticSnapshotFrom(preferences, includePasswords)
                applied = if (current == expectedSettings) {
                    acceptedSettings
                } else {
                    mergeSyncData(
                        expectedSettings,
                        current,
                        acceptedSettings,
                        json,
                        SyncConflictPreference.LOCAL,
                    ).data
                }
                applySemanticTo(preferences, applied, includePasswords)
            }
            settingsRepository.updateSynchronousLocale(applied.payload.settings.appLanguage)
        }
        if (includePasswords) phoneApiKeys.apply(localKeys, accepted.apiKeys)
    }

    private fun applySemanticTo(
        preferences: androidx.datastore.preferences.core.MutablePreferences,
        data: SemanticSyncData,
        includePasswords: Boolean,
    ) {
        val serverIdMapping = serverRepository.replaceSyncServersTo(
            preferences,
            data.payload.servers,
            data.passwords,
            passwordsAuthoritative = includePasswords,
        )
        settingsRepository.applySyncSettingsTo(
            preferences,
            data.payload.settings,
            data.payload.sessionCategories,
        )
        settingsRepository.applySyncSessionCategoryAssignmentsTo(
            preferences,
            data.payload.servers.associate { server ->
                server.id to data.payload.sessionCategoryAssignments[server.id].orEmpty()
            },
            serverIdMapping,
        )
        settingsRepository.applySyncSessionCollectionsTo(
            preferences = preferences,
            favoriteSessionIds = data.payload.favoriteSessionIds,
            crossServerFavoriteOrder = data.payload.crossServerFavoriteOrder,
            favoriteSessionSnapshots = data.payload.favoriteSessionSnapshots,
            hiddenModels = data.payload.hiddenModels,
            serverIdMapping = serverIdMapping,
        )
        diagnosticLogRepository.applyLogLevelTo(preferences, data.payload.settings.diagnosticLogLevel)
    }

    private fun semanticData(
        payload: SyncPayload,
        fallback: SemanticSyncData?,
        includePasswords: Boolean,
    ): SemanticSyncData {
        val secrets = if (includePasswords && payload.encryptedSecrets != null) {
            withSyncPassphrase { json.decryptSyncSecrets(payload.encryptedSecrets, it) }
        } else {
            PasswordSecrets(emptyMap())
        }
        if (includePasswords && payload.version == SyncPayload.API_KEYS_VERSION) {
            require(secrets.apiKeys.isNotEmpty()) { "Invalid encrypted API key records" }
        }
        return canonicalizeSyncData(
            payload,
            secrets.passwords,
            fallback,
            apiKeys = if (payload.version == SyncPayload.API_KEYS_VERSION) secrets.apiKeys else emptyMap(),
        )
    }

    private fun encodeSemanticPayload(
        data: SemanticSyncData,
        generation: Long,
        parentGeneration: Long?,
        updatedAt: Long,
        writerDeviceId: String,
        includePasswords: Boolean,
        previousPayload: SyncPayload?,
    ): SyncPayload {
        val encrypted = if (includePasswords) {
            withSyncPassphrase {
                json.encryptSyncSecrets(PasswordSecrets(data.passwords, data.apiKeys), it)
            }
        } else {
            null
        }
        val payload = data.payload.copy(
            version = if (includePasswords && data.apiKeys.isNotEmpty()) {
                SyncPayload.API_KEYS_VERSION
            } else {
                SyncPayload.VERSION
            },
            generation = generation,
            parentGeneration = parentGeneration,
            updatedAt = updatedAt,
            writerDeviceId = writerDeviceId,
            passwordsIncluded = includePasswords,
            encryptedSecrets = encrypted,
        )
        return if (includePasswords) payload else payload.preserveOpaqueCredentials(previousPayload)
    }

    private fun <T> withSyncPassphrase(block: (CharArray) -> T): T {
        val passphrase = secretStore.get(LocalSyncSecretStore.SecretKey.SYNC_PASSPHRASE)
            ?: throw IllegalStateException("A sync passphrase is required to sync encrypted credentials")
        val chars = passphrase.toCharArray()
        return try {
            block(chars)
        } finally {
            chars.fill('\u0000')
        }
    }

    private suspend fun loadBaseline(includePasswords: Boolean): SemanticSyncData? {
        val content = dataStore.data.first()[BASELINE_PAYLOAD] ?: return null
        return runCatching {
            semanticData(decodePayload(content), fallback = null, includePasswords = includePasswords)
        }.getOrNull()
    }

    private suspend fun saveSyncConflict(
        current: SyncState,
        primary: SyncBackend,
        local: SemanticSyncData,
        remote: SemanticSyncData,
        remotePayload: SyncPayload,
        localHash: String,
        remoteMarker: String?,
        storedMarker: String?,
        conflictCounts: Map<SyncConflictArea, Int>? = null,
        noBaselineKeyConflicts: Int = 0,
    ) {
        val summaryTimestamp = System.currentTimeMillis()
        val summary = buildSyncConflictSummary(
            local = local.payload.copy(generation = current.generation, updatedAt = summaryTimestamp),
            remote = remote.payload.copy(
                generation = remotePayload.generation,
                updatedAt = remotePayload.updatedAt,
                encryptedSecrets = remotePayload.encryptedSecrets,
            ),
            identity = "$primary\u0000$localHash\u0000${remoteMarker.orEmpty()}\u0000${storedMarker.orEmpty()}",
            json = json,
            now = summaryTimestamp,
            conflictCounts = conflictCounts,
            noBaselineKeyConflicts = noBaselineKeyConflicts,
        )
        saveConflict(primary, summary)
        if (current.conflictSummary?.id != summary.id) conflictNotifier.notifyConflict()
    }

    private suspend fun writeAndVerify(
        transport: SyncTransport,
        content: String,
        expectedRemote: RemoteSyncFile?,
    ): RemoteSyncFile {
        transport.write(content, expectedRemote?.revision, create = expectedRemote == null)
        val verified = transport.read() ?: throw IllegalStateException("Sync file disappeared after upload")
        require(verified.content == content) { "Uploaded sync data could not be verified" }
        return verified
    }

    private suspend fun snapshotApiKeys(includePasswords: Boolean): Map<String, PhoneApiKeyRecord> =
        if (includePasswords) phoneApiKeys.snapshot() else emptyMap()

    private suspend fun localSemanticData(
        includePasswords: Boolean,
        localKeys: Map<String, PhoneApiKeyRecord>,
    ): SemanticSyncData = semanticSnapshotFrom(dataStore.data.first(), includePasswords)
        .copy(apiKeys = localKeys.mapValues { it.value.key })

    private fun semanticSnapshotFrom(
        preferences: Preferences,
        includePasswords: Boolean,
    ): SemanticSyncData {
        val servers = serverRepository.syncServersSnapshotFrom(preferences)
        val serverIds = servers.map { it.id }
        val passwords = if (includePasswords) {
            serverRepository.serverConfigsFrom(preferences).filter { it.id in serverIds }.mapNotNull { server ->
                server.password?.let { server.id to it }
            }.toMap()
        } else {
            emptyMap()
        }
        val payload = SyncPayload(
            settings = settingsRepository.syncSettingsSnapshotFrom(preferences).copy(
                diagnosticLogLevel = diagnosticLogRepository.logLevelFrom(preferences),
            ),
            sessionCategories = settingsRepository.syncSessionCategoriesFrom(preferences),
            sessionCategoryAssignments = settingsRepository.syncSessionCategoryAssignmentsSnapshotFrom(
                preferences,
                serverIds,
            ),
            favoriteSessionIds = settingsRepository.syncFavoriteSessionIdsFrom(preferences, serverIds),
            crossServerFavoriteOrder = settingsRepository.syncCrossServerFavoriteOrderFrom(preferences, serverIds),
            favoriteSessionSnapshots = settingsRepository.syncFavoriteSessionSnapshotsFrom(preferences, serverIds),
            hiddenModels = settingsRepository.syncHiddenModelsFrom(preferences, serverIds),
            servers = servers,
            passwordsIncluded = includePasswords,
        )
        return canonicalizeSyncData(payload, passwords)
    }

    private fun decodePayload(content: String): SyncPayload {
        return json.decodeSyncPayload(content)
    }

    private fun transport(
        backend: SyncBackend,
        target: SyncTargetConfig,
        proposedSecret: String? = null,
    ): SyncTransport = when (backend) {
        SyncBackend.GIST -> GistSyncTransport(
            client,
            json,
            proposedSecret ?: secretStore.get(LocalSyncSecretStore.SecretKey.GITHUB_TOKEN)
                ?: error("GitHub token is missing"),
            target.endpoint,
        )

        SyncBackend.WEBDAV -> WebDavSyncTransport(
            client,
            target.endpoint,
            target.username,
            proposedSecret ?: secretStore.get(LocalSyncSecretStore.SecretKey.WEBDAV_PASSWORD)
                ?: error("WebDAV password is missing"),
        )

        SyncBackend.DOCUMENT -> DocumentSyncTransport(context.contentResolver, Uri.parse(target.endpoint))

        SyncBackend.NONE -> error("Sync is not configured")
    }

    private suspend fun configuredState(): SyncState = state.first().also {
        check(it.config.primaryBackend != SyncBackend.NONE) { "Sync is not configured" }
    }

    private suspend fun saveCanonical(backend: SyncBackend, canonical: CanonicalSync) {
        dataStore.edit { preferences ->
            writeBackendSuccess(preferences, backend, canonical.remote)
            preferences[LOCAL_HASH] = canonical.localHash
            preferences[BASELINE_PAYLOAD] = canonical.baselineContent
            preferences[GENERATION] = canonical.generation
            preferences[LAST_SYNC] = System.currentTimeMillis()
            preferences.remove(ERROR)
            preferences.remove(CONFLICT_SUMMARY)
        }
        conflictNotifier.cancel()
    }

    private suspend fun saveConflict(backend: SyncBackend, summary: SyncConflictSummary) {
        dataStore.edit { preferences ->
            preferences[backendStatusKey(backend)] = BackendSyncStatus.CONFLICT.name
            preferences.remove(backendErrorKey(backend))
            preferences[STATUS] = SyncStatus.CONFLICT.name
            preferences[ERROR] = "Local and primary sync data both need a choice"
            preferences[CONFLICT_SUMMARY] = json.encodeToString(SyncConflictSummary.serializer(), summary)
        }
    }

    private fun writeBackendSuccess(
        preferences: androidx.datastore.preferences.core.MutablePreferences,
        backend: SyncBackend,
        remote: RemoteSyncFile,
    ) {
        preferences[backendStatusKey(backend)] = BackendSyncStatus.IDLE.name
        remote.revision?.let { preferences[backendRevisionKey(backend)] = it }
            ?: preferences.remove(backendRevisionKey(backend))
        preferences[backendContentHashKey(backend)] = contentHash(remote.content)
        preferences[backendLastSyncKey(backend)] = System.currentTimeMillis()
        remote.resolvedEndpoint?.let { preferences[targetEndpointKey(backend)] = it }
        preferences.remove(backendErrorKey(backend))
    }

    private suspend fun saveBackendStatus(
        backend: SyncBackend,
        status: BackendSyncStatus,
        error: String? = null,
    ) = dataStore.edit { preferences ->
        preferences[backendStatusKey(backend)] = status.name
        error?.let { preferences[backendErrorKey(backend)] = it }
            ?: preferences.remove(backendErrorKey(backend))
    }

    private suspend fun saveStatus(status: SyncStatus, error: String? = null) = dataStore.edit { preferences ->
        preferences[STATUS] = status.name
        error?.let { preferences[ERROR] = it } ?: preferences.remove(ERROR)
    }

    private suspend fun ensureDeviceId(): String {
        val existing = dataStore.data.first()[DEVICE_ID]
        if (!existing.isNullOrBlank()) return existing
        val generated = UUID.randomUUID().toString()
        dataStore.edit { preferences ->
            if (preferences[DEVICE_ID].isNullOrBlank()) preferences[DEVICE_ID] = generated
        }
        return dataStore.data.first()[DEVICE_ID] ?: generated
    }

    // Keep the legacy settings marker compatible; API keys are compared only in the decrypted
    // three-way baseline and must not leave a standalone fingerprint in preferences or summaries.
    private fun localPayloadHash(data: SemanticSyncData, includePasswords: Boolean): String {
        val passwordFingerprint = if (includePasswords) {
            data.passwords
                .toSortedMap()
                .entries
                .joinToString("\u0001") { (id, password) -> "$id\u0000$password" }
        } else {
            "excluded"
        }
        val canonical = json.encodeToString(
            data.payload.copy(passwordsIncluded = includePasswords),
        ) + "\u0002passwords=$includePasswords\u0002" + passwordFingerprint
        return contentHash(canonical)
    }

    private fun semanticHash(data: SemanticSyncData, includePasswords: Boolean): String {
        val passwordFingerprint = if (includePasswords) {
            data.passwords.toSortedMap().entries.joinToString("\u0001") { (id, password) -> "$id\u0000$password" }
        } else {
            "excluded"
        }
        return contentHash(
            json.encodeToString(data.payload.copy(encryptedSecrets = null)) +
                "\u0002passwords=$includePasswords\u0002$passwordFingerprint",
        )
    }

    private fun contentHash(content: String): String = MessageDigest.getInstance("SHA-256")
        .digest(content.toByteArray())
        .joinToString("") { "%02x".format(it) }

    private fun hasSecret(key: LocalSyncSecretStore.SecretKey): Boolean = !secretStore.get(key).isNullOrBlank()

    private fun releaseDocumentPermission(uri: Uri) {
        runCatching {
            context.contentResolver.releasePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }
    }

    private fun legacyBackendFrom(preferences: Preferences): SyncBackend =
        runCatching {
            SyncBackend.valueOf(preferences[LEGACY_BACKEND] ?: SyncBackend.NONE.name)
        }.getOrDefault(SyncBackend.NONE)

    private fun configFrom(
        preferences: Preferences,
        legacyBackend: SyncBackend = legacyBackendFrom(preferences),
    ): SyncConfig {
        val primary = preferences[PRIMARY_BACKEND]
        if (primary == null) {
            return migrateSingleBackendSyncConfig(
                backend = legacyBackend,
                endpoint = preferences[LEGACY_ENDPOINT].orEmpty(),
                username = preferences[LEGACY_USERNAME].orEmpty(),
                autoSync = preferences[AUTO_SYNC] ?: false,
                includeEncryptedPasswords = preferences[INCLUDE_PASSWORDS] ?: false,
            )
        }
        val active = runCatching { SyncBackend.valueOf(primary) }.getOrDefault(SyncBackend.NONE)
        return SyncConfig(
            primaryBackend = active,
            gist = readTargetConfig(preferences, SyncBackend.GIST, active),
            webDav = readTargetConfig(preferences, SyncBackend.WEBDAV, active),
            document = readTargetConfig(preferences, SyncBackend.DOCUMENT, active),
            autoSync = preferences[AUTO_SYNC] ?: false,
            includeEncryptedPasswords = preferences[INCLUDE_PASSWORDS] ?: false,
        )
    }

    private fun stateFrom(preferences: Preferences): SyncState {
        val legacyBackend = legacyBackendFrom(preferences)
        val config = configFrom(preferences, legacyBackend)
        val primary = config.primaryBackend
        return SyncState(
            config = config,
            hasGithubToken = hasSecret(LocalSyncSecretStore.SecretKey.GITHUB_TOKEN),
            hasWebDavPassword = hasSecret(LocalSyncSecretStore.SecretKey.WEBDAV_PASSWORD),
            hasSyncPassphrase = hasSecret(LocalSyncSecretStore.SecretKey.SYNC_PASSPHRASE),
            gistState = readBackendState(preferences, SyncBackend.GIST, primary, legacyBackend),
            webDavState = readBackendState(preferences, SyncBackend.WEBDAV, primary, legacyBackend),
            documentState = readBackendState(preferences, SyncBackend.DOCUMENT, primary, legacyBackend),
            lastLocalPayloadHash = preferences[LOCAL_HASH] ?: preferences[LEGACY_LOCAL_HASH],
            generation = preferences[GENERATION] ?: 0,
            lastSyncTimestamp = preferences[LAST_SYNC] ?: preferences[LEGACY_LAST_SYNC],
            status = runCatching {
                SyncStatus.valueOf(preferences[STATUS] ?: if (primary == SyncBackend.NONE) {
                    SyncStatus.DISCONNECTED.name
                } else {
                    SyncStatus.IDLE.name
                })
            }.getOrDefault(SyncStatus.DISCONNECTED).let { status ->
                if (status == SyncStatus.PARTIAL) configuredOverallStatus(preferences, primary) else status
            },
            error = preferences[ERROR],
            conflictSummary = preferences[CONFLICT_SUMMARY]?.let { encoded ->
                runCatching { json.decodeFromString(SyncConflictSummary.serializer(), encoded) }.getOrNull()
            },
        )
    }

    private fun readTargetConfig(
        preferences: Preferences,
        backend: SyncBackend,
        active: SyncBackend,
    ) = SyncTargetConfig(
        enabled = backend == active,
        endpoint = preferences[targetEndpointKey(backend)].orEmpty(),
        username = preferences[targetUsernameKey(backend)].orEmpty(),
    )

    private fun readBackendState(
        preferences: Preferences,
        backend: SyncBackend,
        active: SyncBackend,
        legacyBackend: SyncBackend,
    ): BackendSyncState {
        if (backend != active) return BackendSyncState()
        val legacy = preferences[PRIMARY_BACKEND] == null && backend == legacyBackend
        return BackendSyncState(
            status = runCatching {
                BackendSyncStatus.valueOf(preferences[backendStatusKey(backend)] ?: BackendSyncStatus.IDLE.name)
            }.getOrDefault(BackendSyncStatus.IDLE),
            remoteRevision = preferences[backendRevisionKey(backend)]
                ?: preferences[LEGACY_REVISION].takeIf { legacy },
            acknowledgedContentHash = preferences[backendContentHashKey(backend)],
            lastSyncTimestamp = preferences[backendLastSyncKey(backend)]
                ?: preferences[LEGACY_LAST_SYNC].takeIf { legacy },
            error = preferences[backendErrorKey(backend)],
        )
    }

    private fun writeTargetAddress(
        preferences: androidx.datastore.preferences.core.MutablePreferences,
        backend: SyncBackend,
        target: SyncTargetConfig,
    ) {
        preferences[targetEndpointKey(backend)] = target.endpoint
        preferences[targetUsernameKey(backend)] = target.username
    }

    private fun configuredOverallStatus(
        preferences: Preferences,
        active: SyncBackend,
    ): SyncStatus {
        if (active == SyncBackend.NONE) return SyncStatus.DISCONNECTED
        return when (preferences[backendStatusKey(active)]) {
            BackendSyncStatus.CONFLICT.name -> SyncStatus.CONFLICT
            BackendSyncStatus.ERROR.name -> SyncStatus.ERROR
            else -> SyncStatus.IDLE
        }
    }

    private fun clearBackendMetadata(
        preferences: androidx.datastore.preferences.core.MutablePreferences,
        backend: SyncBackend,
    ) {
        preferences.remove(backendRevisionKey(backend))
        preferences.remove(backendContentHashKey(backend))
        preferences.remove(backendLastSyncKey(backend))
        preferences.remove(backendErrorKey(backend))
    }

    private fun removeLegacyConfig(preferences: androidx.datastore.preferences.core.MutablePreferences) {
        preferences.remove(LEGACY_BACKEND)
        preferences.remove(LEGACY_ENDPOINT)
        preferences.remove(LEGACY_USERNAME)
        preferences.remove(LEGACY_REVISION)
        preferences.remove(LEGACY_LOCAL_HASH)
        preferences.remove(LEGACY_LAST_SYNC)
    }

    private fun backendPrefix(backend: SyncBackend): String = when (backend) {
        SyncBackend.GIST -> "sync_gist"
        SyncBackend.WEBDAV -> "sync_webdav"
        SyncBackend.DOCUMENT -> "sync_document"
        SyncBackend.NONE -> error("NONE has no sync metadata")
    }

    private fun targetEnabledKey(backend: SyncBackend) = booleanPreferencesKey("${backendPrefix(backend)}_enabled")
    private fun targetEndpointKey(backend: SyncBackend) = stringPreferencesKey("${backendPrefix(backend)}_endpoint")
    private fun targetUsernameKey(backend: SyncBackend) = stringPreferencesKey("${backendPrefix(backend)}_username")
    private fun backendRevisionKey(backend: SyncBackend) = stringPreferencesKey("${backendPrefix(backend)}_revision")
    private fun backendContentHashKey(backend: SyncBackend) = stringPreferencesKey("${backendPrefix(backend)}_content_hash")
    private fun backendLastSyncKey(backend: SyncBackend) = longPreferencesKey("${backendPrefix(backend)}_last_sync")
    private fun backendStatusKey(backend: SyncBackend) = stringPreferencesKey("${backendPrefix(backend)}_status")
    private fun backendErrorKey(backend: SyncBackend) = stringPreferencesKey("${backendPrefix(backend)}_error")

    private data class CanonicalSync(
        val localHash: String,
        val generation: Long,
        val remote: RemoteSyncFile,
        val baselineContent: String,
    )

    private companion object {
        const val CONTENT_RESOLVER_SCHEME = "content"
        val PRIMARY_BACKEND = stringPreferencesKey("sync_primary_backend")
        val AUTO_SYNC = booleanPreferencesKey("sync_auto")
        val INCLUDE_PASSWORDS = booleanPreferencesKey("sync_include_encrypted_passwords")
        val LOCAL_HASH = stringPreferencesKey("sync_local_payload_hash_v1")
        val GENERATION = longPreferencesKey("sync_generation")
        val DEVICE_ID = stringPreferencesKey("sync_device_id")
        val LAST_SYNC = longPreferencesKey("sync_last_timestamp_v1")
        val STATUS = stringPreferencesKey("sync_status")
        val ERROR = stringPreferencesKey("sync_error")
        val CONFLICT_SUMMARY = stringPreferencesKey("sync_conflict_summary")
        val BASELINE_PAYLOAD = stringPreferencesKey("sync_semantic_baseline_v1")

        val LEGACY_BACKEND = stringPreferencesKey("sync_backend")
        val LEGACY_ENDPOINT = stringPreferencesKey("sync_endpoint")
        val LEGACY_USERNAME = stringPreferencesKey("sync_username")
        val LEGACY_REVISION = stringPreferencesKey("sync_remote_revision")
        val LEGACY_LOCAL_HASH = stringPreferencesKey("sync_local_payload_hash")
        val LEGACY_LAST_SYNC = longPreferencesKey("sync_last_timestamp")
    }
}
