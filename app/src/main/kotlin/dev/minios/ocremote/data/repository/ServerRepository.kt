package dev.minios.ocremote.data.repository

import dev.minios.ocremote.logging.AppLogger as Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.domain.model.ServerHealth
import dev.minios.ocremote.domain.model.hasSameConnectionIdentity
import dev.minios.ocremote.data.sync.SyncServer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.IOException
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "ServerRepository"
private const val SERVERS_KEY = "servers"

internal class StaleServerProfileException : IllegalStateException("The saved server profile changed")

internal fun normalizeServerUrl(url: String): String = url.trim().trimEnd('/')

internal fun isPortableSyncServerUrl(url: String): Boolean =
    normalizeServerUrl(url) != normalizeServerUrl(LocalServerManager.LOCAL_SERVER_URL)

internal fun portableSyncServers(servers: List<ServerConfig>): List<SyncServer> = servers
    .filter { isPortableSyncServerUrl(it.url) }
    .map { SyncServer(it.id, normalizeServerUrl(it.url), it.name, it.username, it.autoConnect) }

internal fun reorderPortableServers(
    current: List<ServerConfig>,
    orderedServerIds: List<String>,
): List<ServerConfig> {
    if (current.map(ServerConfig::id).distinct().size != current.size) return current
    val byId = current.associateBy(ServerConfig::id)
    val orderedIds = orderedServerIds
        .distinct()
        .filter { id -> byId[id]?.let { isPortableSyncServerUrl(it.url) } == true }
    if (orderedIds.size < 2) return current

    val orderedServers = orderedIds.mapNotNull(byId::get).iterator()
    val orderedIdSet = orderedIds.toSet()
    return current.map { server ->
        if (server.id in orderedIdSet) orderedServers.next() else server
    }
}

internal fun reorderPortableServersIfBaseUnchanged(
    current: List<ServerConfig>,
    expectedServerIds: List<String>,
    orderedServerIds: List<String>,
): List<ServerConfig> {
    val currentPortableIds = current.filter { isPortableSyncServerUrl(it.url) }.map(ServerConfig::id)
    val currentIdSet = currentPortableIds.toSet()
    val expectedPresentIds = expectedServerIds.distinct().filter { it in currentIdSet }
    val expectedIdSet = expectedPresentIds.toSet()
    val currentExpectedIds = currentPortableIds.filter { it in expectedIdSet }
    if (currentExpectedIds != expectedPresentIds) return current
    return reorderPortableServers(current, orderedServerIds)
}

internal data class ServerMergeResult(
    val servers: List<ServerConfig>,
    val idMapping: Map<String, String>,
)

internal fun mergeSyncServers(
    current: List<ServerConfig>,
    remote: List<SyncServer>,
    passwords: Map<String, String>,
    idGenerator: () -> String = { UUID.randomUUID().toString() },
): ServerMergeResult {
    remote.forEach { dev.minios.ocremote.distribution.DistributionPolicy.requireTransport(it.url) }
    val mergedServers = current.toMutableList()
    val usedIds = current.mapTo(mutableSetOf()) { it.id }
    val idMapping = mutableMapOf<String, String>()
    remote.filter { isPortableSyncServerUrl(it.url) }.forEach { source ->
        val normalized = normalizeServerUrl(source.url)
        val existingIndex = mergedServers.indexOfFirst { normalizeServerUrl(it.url) == normalized }
        val existing = mergedServers.getOrNull(existingIndex)
        val password = passwords[source.id]
        val merged = if (existing != null) {
            existing.copy(
                url = normalized,
                name = source.name,
                username = source.username,
                autoConnect = source.autoConnect,
                password = password ?: existing.password,
            )
        } else {
            val id = source.id.takeIf { it !in usedIds } ?: idGenerator()
            usedIds += id
            ServerConfig(id, normalized, source.username, password, source.name, source.autoConnect)
        }
        if (existingIndex >= 0) mergedServers[existingIndex] = merged else mergedServers += merged
        idMapping[source.id] = merged.id
    }
    val remoteOrder = remote
        .filter { isPortableSyncServerUrl(it.url) }
        .mapNotNull { idMapping[it.id] }
    return ServerMergeResult(reorderPortableServers(mergedServers, remoteOrder), idMapping)
}

internal fun replaceSyncServers(
    current: List<ServerConfig>,
    remote: List<SyncServer>,
    passwords: Map<String, String>,
    passwordsAuthoritative: Boolean = false,
    idGenerator: () -> String = { UUID.randomUUID().toString() },
): ServerMergeResult {
    remote.forEach { dev.minios.ocremote.distribution.DistributionPolicy.requireTransport(it.url) }
    val portableRemote = remote.filter { isPortableSyncServerUrl(it.url) }
    require(portableRemote.map(SyncServer::id).distinct().size == portableRemote.size) {
        "Sync data contains duplicate server IDs"
    }
    require(portableRemote.map { normalizeServerUrl(it.url) }.distinct().size == portableRemote.size) {
        "Sync data contains duplicate server URLs"
    }
    val currentPortable = current.filter { isPortableSyncServerUrl(it.url) }
    require(currentPortable.map { normalizeServerUrl(it.url) }.distinct().size == currentPortable.size) {
        "Local data contains duplicate server URLs"
    }
    val currentByUrl = currentPortable.associateBy { normalizeServerUrl(it.url) }
    val usedIds = current.filterNot { isPortableSyncServerUrl(it.url) }.mapTo(mutableSetOf()) { it.id }
    val idMapping = mutableMapOf<String, String>()
    val replacement = portableRemote.map { source ->
        val normalized = normalizeServerUrl(source.url)
        val existing = currentByUrl[normalized]
        val id = existing?.id ?: source.id.takeIf { it !in usedIds } ?: idGenerator()
        usedIds += id
        idMapping[source.id] = id
        if (existing != null) {
            existing.copy(
                url = normalized,
                name = source.name,
                username = source.username,
                autoConnect = source.autoConnect,
                password = if (passwordsAuthoritative) passwords[source.id] else passwords[source.id] ?: existing.password,
            )
        } else {
            ServerConfig(id, normalized, source.username, passwords[source.id], source.name, source.autoConnect)
        }
    }
    val iterator = replacement.iterator()
    val servers = buildList {
        current.forEach { server ->
            if (isPortableSyncServerUrl(server.url)) {
                if (iterator.hasNext()) add(iterator.next())
            } else {
                add(server)
            }
        }
        while (iterator.hasNext()) add(iterator.next())
    }
    return ServerMergeResult(servers, idMapping)
}

data class LocalServerUpsertResult(
    val server: ServerConfig,
    val removedServerIds: List<String>,
)

internal fun upsertLocalServerConfig(
    current: List<ServerConfig>,
    localUrl: String,
    username: String,
    password: String?,
    defaultName: String,
    idGenerator: () -> String = { UUID.randomUUID().toString() },
): Pair<List<ServerConfig>, LocalServerUpsertResult> {
    val normalized = normalizeServerUrl(localUrl)
    val matches = current.filter { normalizeServerUrl(it.url) == normalized }
    if (matches.isEmpty()) {
        val server = ServerConfig(
            id = idGenerator(),
            url = normalized,
            username = username,
            password = password,
            name = defaultName,
            autoConnect = false,
        )
        return (current + server) to LocalServerUpsertResult(server, emptyList())
    }
    val canonical = matches.first()
    val merged = canonical.copy(
        url = normalized,
        username = username,
        password = password,
        name = canonical.name ?: matches.firstNotNullOfOrNull { it.name } ?: defaultName,
        autoConnect = matches.any { it.autoConnect },
        lastConnected = matches.mapNotNull { it.lastConnected }.maxOrNull(),
        isHealthy = matches.any { it.isHealthy },
    )
    val duplicateIds = matches.drop(1).map(ServerConfig::id)
    val updated = current.mapNotNull { server ->
        when (server.id) {
            canonical.id -> merged
            in duplicateIds -> null
            else -> server
        }
    }
    return updated to LocalServerUpsertResult(merged, duplicateIds)
}

/**
 * Server Repository - manages saved OpenCode servers
 * 
 * Uses DataStore to persist server configurations
 */
@Singleton
class ServerRepository @Inject constructor(
    private val dataStore: DataStore<Preferences>,
    private val api: OpenCodeApi,
    private val json: Json
) {
    
    private val serversKey = stringPreferencesKey(SERVERS_KEY)
    
    /**
     * Get all saved servers as Flow
     */
    val servers: Flow<List<ServerConfig>> = dataStore.data.map { preferences ->
        val observed = readServers(preferences)
        if (observed.none { it.localConnectionRevision.isNullOrBlank() }) observed
        else readServers(dataStore.edit { latest ->
            // Initialize legacy profiles using the transaction's snapshot, not the stale emission.
            val current = readServers(latest)
            if (current.any { it.localConnectionRevision.isNullOrBlank() }) writeServers(latest, current, current)
        })
    }.distinctUntilChanged()

    private val readRetries = MutableStateFlow(0L)
    internal val savedServerRegistry = observeSavedServerRegistry(servers, readRetries)
    internal val observedServers = savedServerRegistry.filterIsInstance<SavedServerRegistry.Available>()
        .map { it.profiles }.distinctUntilChanged()

    internal fun retrySavedServerRead() {
        readRetries.update { it + 1 }
    }
    
    /**
     * Get all servers (alias for servers Flow)
     */
    fun getAllServers(): Flow<List<ServerConfig>> = observedServers
    
    /**
     * Add a new server
     */
    suspend fun addServer(
        url: String,
        username: String = "opencode",
        password: String? = null,
        name: String? = null,
        autoConnect: Boolean = false
    ): ServerConfig {
        dev.minios.ocremote.distribution.DistributionPolicy.requireTransport(url)
        val server = ServerConfig(
            id = UUID.randomUUID().toString(),
            url = url.trimEnd('/'),
            username = username,
            password = password,
            name = name,
            autoConnect = autoConnect,
            lastConnected = null,
            isHealthy = false
        )
        lateinit var added: ServerConfig
        dataStore.edit { preferences ->
            val current = readServers(preferences)
            added = writeServers(preferences, current, current + server).last()
        }
        return added
    }
    
    /** The revision is captured when editing starts, never refreshed at save time. */
    suspend fun updateServer(server: ServerConfig, expectedRevision: String?): ServerConfig {
        dev.minios.ocremote.distribution.DistributionPolicy.requireTransport(server.url)
        lateinit var saved: ServerConfig
        dataStore.edit { preferences ->
            val current = readServers(preferences)
            val match = current.withIndex().singleOrNull { it.value.id == server.id }
            if (match == null || expectedRevision.isNullOrBlank() ||
                match.value.localConnectionRevision != expectedRevision
            ) throw StaleServerProfileException()
            val edited = match.value.copy(
                url = server.url,
                username = server.username,
                password = server.password,
                name = server.name,
                autoConnect = server.autoConnect,
            )
            val updated = current.toMutableList().apply {
                this[match.index] = if (match.value.hasSameConnectionIdentity(edited)) edited
                    else edited.copy(isHealthy = false, lastConnected = null)
            }
            saved = writeServers(preferences, current, updated)[match.index]
        }
        return saved
    }

    suspend fun setServerOrder(expectedServerIds: List<String>, orderedServerIds: List<String>) {
        dataStore.edit { preferences ->
            val current = readServers(preferences)
            val reordered = reorderPortableServersIfBaseUnchanged(
                current = current,
                expectedServerIds = expectedServerIds,
                orderedServerIds = orderedServerIds,
            )
            if (reordered != current) {
                writeServers(preferences, current, reordered)
            }
        }
    }
    
    /**
     * Delete a server
     */
    suspend fun deleteServer(serverId: String) {
        dataStore.edit { preferences ->
            val current = readServers(preferences)
            writeServers(preferences, current, current.filter { it.id != serverId })
        }
    }
    
    /**
     * Check server health
     */
    suspend fun checkHealth(server: ServerConfig): Result<ServerHealth> {
        val current = getServer(server.id)
        if (current == null || !current.matchesHealthTarget(server)) {
            return Result.failure(StaleServerProfileException())
        }
        val result = try {
            val conn = ServerConnection.from(server.url, server.username, server.password)
            Result.success(api.getHealth(conn))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Server health check failed", e)
            Result.failure<ServerHealth>(e)
        }
        return if (updateHealthIfCurrent(server, result.getOrNull()?.healthy == true)) result
        else Result.failure(StaleServerProfileException())
    }

    private fun ServerConfig.matchesHealthTarget(checked: ServerConfig): Boolean =
        !checked.localConnectionRevision.isNullOrBlank() &&
            localConnectionRevision == checked.localConnectionRevision && hasSameConnectionIdentity(checked)

    private suspend fun updateHealthIfCurrent(checked: ServerConfig, healthy: Boolean): Boolean {
        var updated = false
        dataStore.edit { preferences ->
            val servers = readServers(preferences)
            val match = servers.withIndex().singleOrNull { it.value.id == checked.id } ?: return@edit
            val current = match.value
            if (!current.matchesHealthTarget(checked)) return@edit
            val checkedServers = servers.toMutableList().apply {
                this[match.index] = current.copy(
                    isHealthy = healthy,
                    lastConnected = if (healthy) System.currentTimeMillis() else current.lastConnected,
                )
            }
            writeServers(preferences, servers, checkedServers)
            updated = true
        }
        return updated
    }
    
    /**
     * Get server by ID
     */
    suspend fun getServer(serverId: String): ServerConfig? {
        if (serverId.isBlank()) return null
        return servers.firstOrNull()?.singleOrNull { it.id == serverId }
    }

    internal fun syncServersSnapshotFrom(preferences: Preferences): List<SyncServer> =
        portableSyncServers(readServers(preferences))

    internal fun serverConfigsFrom(preferences: Preferences): List<ServerConfig> = readServers(preferences)

    suspend fun upsertLocalServer(
        url: String,
        username: String,
        password: String?,
        defaultName: String,
        preserveExisting: Boolean = false,
    ): LocalServerUpsertResult {
        lateinit var result: LocalServerUpsertResult
        dataStore.edit { preferences ->
            val current = readServers(preferences)
            if (preserveExisting) {
                current.firstOrNull {
                    normalizeServerUrl(it.url) == normalizeServerUrl(url)
                }?.let { existing ->
                    val persisted = if (existing.localConnectionRevision.isNullOrBlank()) {
                        writeServers(preferences, current, current)[current.indexOf(existing)]
                    } else existing
                    result = LocalServerUpsertResult(persisted, emptyList())
                    return@edit
                }
            }
            val (servers, upsert) = upsertLocalServerConfig(
                current = current,
                localUrl = url,
                username = username,
                password = password,
                defaultName = defaultName,
            )
            val written = writeServers(preferences, current, servers)
            result = upsert.copy(server = written[servers.indexOf(upsert.server)])
        }
        return result
    }

    /** A Start from a saved tab may only update the exact, still-canonical profile it started. */
    internal suspend fun updateStartedLocalCredentials(
        expected: ServerConfig,
        username: String,
        password: String?,
    ): ServerConfig {
        lateinit var result: ServerConfig
        dataStore.edit { preferences ->
            val current = readServers(preferences)
            val match = current.withIndex().singleOrNull { it.value.id == expected.id }
                ?: throw StaleServerProfileException()
            if (!match.value.matchesHealthTarget(expected) ||
                current.indexOfFirst { !isPortableSyncServerUrl(it.url) } != match.index
            ) throw StaleServerProfileException()
            val updated = match.value.copy(username = username, password = password)
            result = if (match.value.hasSameConnectionIdentity(updated)) match.value else {
                val profiles = current.toMutableList().apply {
                    this[match.index] = updated.copy(lastConnected = null, isHealthy = false)
                }
                writeServers(preferences, current, profiles)[match.index]
            }
        }
        return result
    }

    internal fun importSyncServersTo(
        preferences: MutablePreferences,
        remote: List<SyncServer>,
        passwords: Map<String, String>,
    ): Map<String, String> {
        val current = readServers(preferences)
        val result = mergeSyncServers(current, remote, passwords)
        writeServers(preferences, current, result.servers)
        return result.idMapping
    }

    internal fun replaceSyncServersTo(
        preferences: MutablePreferences,
        remote: List<SyncServer>,
        passwords: Map<String, String>,
        passwordsAuthoritative: Boolean,
    ): Map<String, String> {
        val current = readServers(preferences)
        val result = replaceSyncServers(current, remote, passwords, passwordsAuthoritative)
        writeServers(preferences, current, result.servers)
        return result.idMapping
    }
    
    /** All writers, including sync, stamp the new profiles in the same DataStore transaction. */
    private fun writeServers(
        preferences: MutablePreferences,
        current: List<ServerConfig>,
        updated: List<ServerConfig>,
    ): List<ServerConfig> {
        val byId = current.groupBy(ServerConfig::id)
        val updatedCounts = updated.groupingBy(ServerConfig::id).eachCount()
        val revised = updated.map { server ->
            val oldRevision = byId[server.id]?.singleOrNull()
                ?.takeIf { updatedCounts[server.id] == 1 && server.hasSameConnectionIdentity(it) }
                ?.localConnectionRevision?.takeIf { it.isNotBlank() }
            server.copy(localConnectionRevision = oldRevision ?: UUID.randomUUID().toString())
        }
        if (revised != current) {
            val revisions = revised.associate { it.id to it.localConnectionRevision }
            current.forEach { profile ->
                if (profile.id !in revisions || revisions[profile.id] != profile.localConnectionRevision) {
                    preferences.remove(sessionUnreadKey(profile.id))
                }
            }
            preferences[serversKey] = json.encodeToString(revised)
        }
        return revised
    }

    private fun readServers(preferences: Preferences): List<ServerConfig> {
        val encoded = preferences[serversKey] ?: return emptyList()
        return try {
            json.decodeFromString<List<ServerConfig>>(encoded)
        } catch (_: kotlinx.serialization.SerializationException) {
            // Decode errors can include the serialized credentials in their message.
            throw IOException("Failed to decode saved servers")
        }
    }
}
