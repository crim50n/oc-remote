package dev.minios.ocremote.data.repository

import dev.minios.ocremote.domain.model.ServerConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ServerConnectionStateRepository @Inject constructor() {
    private val connectionRevisions = mutableMapOf<String, Long>()
    private val _connectionChanges = MutableStateFlow(0L)
    internal val connectionChanges = _connectionChanges.asStateFlow()
    private var savedProfileRevisions = emptySet<ServerProfileRevision>()
    private var nextAttempt = 0L
    private val authenticationAttempts = mutableMapOf<String, ServerAuthenticationAttempt>()
    private val _authenticationRequired = MutableStateFlow<Set<ServerProfileRevision>>(emptySet())
    internal val authenticationRequired = _authenticationRequired.asStateFlow()

    @Synchronized
    internal fun beginAuthenticationAttempt(server: ServerConfig): ServerAuthenticationAttempt? {
        val profile = server.savedProfileRevision()?.takeIf { it in savedProfileRevisions } ?: return null
        _authenticationRequired.value = _authenticationRequired.value - profile
        return ServerAuthenticationAttempt(profile, ++nextAttempt).also { authenticationAttempts[profile.id] = it }
    }

    @Synchronized
    internal fun finishAuthenticationAttempt(attempt: ServerAuthenticationAttempt?, rejected: Boolean) {
        if (attempt == null || authenticationAttempts[attempt.profile.id] != attempt ||
            attempt.profile !in savedProfileRevisions
        ) return
        authenticationAttempts.remove(attempt.profile.id)
        if (rejected) _authenticationRequired.value = _authenticationRequired.value + attempt.profile
    }

    @Synchronized
    internal fun retireAuthentication(serverId: String) {
        authenticationAttempts.remove(serverId)
        _authenticationRequired.value = _authenticationRequired.value.filterNot { it.id == serverId }.toSet()
    }

    /** Includes monotonic epochs so conflated disconnect/reconnect and configuration ABA are visible. */
    @Synchronized
    internal fun connectionSnapshot(serverId: String, conn: dev.minios.ocremote.data.api.ServerConnection) =
        ServerConnectionSnapshot(
            matchesConfiguration = configurations == null || configurations?.get(serverId) == conn,
            connected = serverId in filtered(conn),
            configurationRevision = revisions[serverId] ?: 0L,
            connectionRevision = connectionRevisions[serverId] ?: 0L,
        )
    private var configurations: Map<String, dev.minios.ocremote.data.api.ServerConnection>? = null
    private val revisions = mutableMapOf<String, Long>()
    private val _configurationRevisions = MutableStateFlow<Map<String, Long>>(emptyMap())
    val configurationRevisions = _configurationRevisions.asStateFlow()
    @Synchronized
    fun configurationRevision(serverId: String): Long = revisions[serverId] ?: 0L
    @Synchronized
    internal fun matchesSavedProfileRevision(server: ServerConfig): Boolean =
        server.savedProfileRevision()?.let { it in savedProfileRevisions } ?: true

    private val scoped = mutableMapOf<dev.minios.ocremote.data.api.ServerConnection, MutableStateFlow<Set<String>>>()
    @Synchronized
    fun connectedServerIdsFor(conn: dev.minios.ocremote.data.api.ServerConnection): StateFlow<Set<String>> =
        scoped.getOrPut(conn) { MutableStateFlow(filtered(conn)) }.asStateFlow()

    private fun filtered(conn: dev.minios.ocremote.data.api.ServerConnection) = _connectedServerIds.value.filterTo(mutableSetOf()) {
        configurations == null || configurations?.get(it) == conn
    }

    @Synchronized
    fun updateConfigurations(servers: List<ServerConfig>) {
        val next = servers.associate { it.id to dev.minios.ocremote.data.api.ServerConnection.from(it.url, it.username, it.password) }
        savedProfileRevisions = servers.mapNotNull(ServerConfig::savedProfileRevision).toSet()
        authenticationAttempts.values.removeAll { it.profile !in savedProfileRevisions }
        _authenticationRequired.value = _authenticationRequired.value.intersect(savedProfileRevisions)
        val changed = configurations.orEmpty().keys.filter { configurations?.get(it) != next[it] }.toSet()
        _connectedServerIds.value = _connectedServerIds.value - changed
        _connectingServerIds.value = _connectingServerIds.value - changed
        (configurations.orEmpty().keys + next.keys).forEach { id ->
            if (configurations?.get(id) != next[id]) revisions[id] = (revisions[id] ?: 0L) + 1
        }
        configurations = next
        _configurationRevisions.value = revisions.toMap()
        scoped.forEach { (conn, state) -> state.value = filtered(conn) }
        _connectionChanges.value++
    }
    private val _connectedServerIds = MutableStateFlow<Set<String>>(emptySet())
    val connectedServerIds: StateFlow<Set<String>> = _connectedServerIds.asStateFlow()
    private val _connectingServerIds = MutableStateFlow<Set<String>>(emptySet())
    val connectingServerIds: StateFlow<Set<String>> = _connectingServerIds.asStateFlow()

    @Synchronized
    fun updateConnectedServerIds(serverIds: Set<String>) {
        val changed = (_connectedServerIds.value - serverIds) + (serverIds - _connectedServerIds.value)
        changed.forEach { connectionRevisions[it] = (connectionRevisions[it] ?: 0L) + 1 }
        _connectedServerIds.value = serverIds
        scoped.forEach { (conn, state) -> state.value = filtered(conn) }
        if (changed.isNotEmpty()) _connectionChanges.value++
    }

    fun updateConnectingServerIds(serverIds: Set<String>) {
        _connectingServerIds.value = serverIds
    }
}

internal data class ServerProfileRevision(val id: String, val revision: String)

internal fun ServerConfig.savedProfileRevision(): ServerProfileRevision? =
    localConnectionRevision?.takeIf(String::isNotBlank)?.let { ServerProfileRevision(id, it) }

internal data class ServerAuthenticationAttempt(val profile: ServerProfileRevision, val generation: Long)

internal data class ServerConnectionSnapshot(
    val matchesConfiguration: Boolean,
    val connected: Boolean,
    val configurationRevision: Long,
    val connectionRevision: Long,
)
