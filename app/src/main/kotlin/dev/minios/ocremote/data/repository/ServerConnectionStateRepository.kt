package dev.minios.ocremote.data.repository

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
    private val scoped = mutableMapOf<dev.minios.ocremote.data.api.ServerConnection, MutableStateFlow<Set<String>>>()
    @Synchronized
    fun connectedServerIdsFor(conn: dev.minios.ocremote.data.api.ServerConnection): StateFlow<Set<String>> =
        scoped.getOrPut(conn) { MutableStateFlow(filtered(conn)) }.asStateFlow()

    private fun filtered(conn: dev.minios.ocremote.data.api.ServerConnection) = _connectedServerIds.value.filterTo(mutableSetOf()) {
        configurations == null || configurations?.get(it) == conn
    }

    @Synchronized
    fun updateConfigurations(servers: List<dev.minios.ocremote.domain.model.ServerConfig>) {
        val next = servers.associate { it.id to dev.minios.ocremote.data.api.ServerConnection.from(it.url, it.username, it.password) }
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

internal data class ServerConnectionSnapshot(
    val matchesConfiguration: Boolean,
    val connected: Boolean,
    val configurationRevision: Long,
    val connectionRevision: Long,
)
