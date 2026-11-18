package dev.minios.ocremote.data.repository

import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.SessionStatus
import dev.minios.ocremote.domain.model.SseEvent
import dev.minios.ocremote.domain.model.ServerFileChange
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/** Each server owns a reducer: imported/cloned databases may share every remote identifier. */
@Singleton
class ServerEventStore internal constructor(private val scope: CoroutineScope) {
    @Inject constructor() : this(CoroutineScope(SupervisorJob() + Dispatchers.Default))

    private data class Snapshot(
        val sessions: List<Session>,
        val statuses: Map<String, SessionStatus>,
        val attention: Set<String>,
        val tracked: Set<String>,
    )

    private val reducers = ConcurrentHashMap<String, EventReducer>()
    private val snapshots = MutableStateFlow<Map<String, Snapshot>>(emptyMap())
    private val _fileChanges = MutableSharedFlow<ServerFileChange>(extraBufferCapacity = 64,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST)
    val fileChanges = _fileChanges.asSharedFlow()

    val sessions = snapshots.map { servers -> servers.flatMap { (serverId, state) ->
        state.sessions.map { it.copy(serverId = serverId) }
    } }.stateIn(scope, SharingStarted.Eagerly, emptyList())
    /** Cross-server consumers use the same compound key as workspace tabs. */
    val sessionStatuses = snapshots.map { servers -> servers.flatMap { (serverId, state) ->
        state.statuses.map { (sessionId, status) -> "$serverId:$sessionId" to status }
    }.toMap() }.stateIn(scope, SharingStarted.Eagerly, emptyMap())
    val attentionKeys = snapshots.map { servers -> servers.flatMap { (serverId, state) ->
        state.attention.map { "$serverId:$it" }
    }.toSet() }.stateIn(scope, SharingStarted.Eagerly, emptySet())
    val serverSessions = snapshots.map { servers -> servers.mapValues { it.value.tracked } }
        .stateIn(scope, SharingStarted.Eagerly, emptyMap())

    fun forServer(serverId: String): EventReducer = reducers.computeIfAbsent(serverId) {
        EventReducer().also { reducer ->
            // This scope lives as long as the application's singleton store. Child screen scopes
            // must not own SSE state or clear it when navigating to a different tab.
            scope.launch {
                combine(reducer.sessions, reducer.sessionStatuses, reducer.pendingInteractions, reducer.serverSessions) { sessions, statuses, pending, tracked ->
                    Snapshot(sessions, statuses, pending.mapTo(mutableSetOf()) { it.sessionId }, tracked[serverId].orEmpty())
                }.collect { snapshot -> snapshots.update { it + (serverId to snapshot) } }
            }
            scope.launch { reducer.fileChanges.collect { _fileChanges.emit(it) } }
        }
    }

    fun processEvent(event: SseEvent, serverId: String, directory: String? = null, workspaceId: String? = null) =
        forServer(serverId).processEvent(event, serverId, directory, workspaceId)
    fun setSessions(serverId: String, sessions: List<Session>) = forServer(serverId).setSessions(serverId, sessions)
    fun clearTransientForServer(serverId: String) { reducers[serverId]?.clearTransientForServer(serverId) }
    fun clearForServer(serverId: String) { reducers[serverId]?.clearForServer(serverId) }
}
