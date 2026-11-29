package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.data.repository.EventReducer
import dev.minios.ocremote.domain.model.Session
import kotlinx.coroutines.CancellationException

internal data class ScopedSessionFamily(val session: Session, val directory: String)

/** Production entry/reconnect load. Never re-attribute an accepted bare-ID/global session. */
internal suspend fun loadScopedSessionFamily(
    reducer: EventReducer,
    serverId: String,
    sessionId: String,
    maxSessions: Int,
    fetchParent: suspend () -> Session,
    resolveDirectory: suspend (Session) -> String,
    fetchChildren: suspend (Session, String, Int) -> List<Session>,
    requireCurrent: suspend () -> Unit,
    onChildError: (String, Exception) -> Unit,
    onParentScopeResolved: (Session, String) -> Unit = { _, _ -> },
): ScopedSessionFamily {
    require(maxSessions in 1..100)
    val fetched = fetchParent()
    requireCurrent()
    require(fetched.id == sessionId) { "Session response identity mismatch" }
    reducer.upsertSession(serverId, fetched)
    val session = reducer.subagentEvidence.value[serverId]?.sessions?.get(sessionId)
        ?.takeIf { it.serverId == serverId }
        ?: throw IllegalStateException("Source-attributed session is unavailable")
    val directory = resolveDirectory(session)
    requireCurrent()
    require(directory.isNotBlank()) { "Session directory is unavailable" }
    onParentScopeResolved(session, directory)
    val queue = ArrayDeque<Session>().apply { add(session) }
    val visited = mutableSetOf(session.id)
    while (queue.isNotEmpty() && visited.size < maxSessions) {
        val parent = queue.removeFirst()
        val children = try {
            fetchChildren(parent, if (parent.id == session.id) directory else parent.directory,
                maxSessions - visited.size)
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            onChildError(parent.id, error)
            emptyList()
        }
        requireCurrent()
        val accepted = children.asSequence().filter { it.parentId == parent.id && it.id !in visited }
            .take(maxSessions - visited.size).onEach { visited.add(it.id) }.toList()
        // Only actual responses from this server enter this batch. The root is already
        // accepted in its scoped store and is never copied back from the global collection.
        reducer.setSessions(serverId, accepted)
        accepted.forEach { child ->
            reducer.subagentEvidence.value[serverId]?.sessions?.get(child.id)
                ?.takeIf { it.serverId == serverId && it.parentId == parent.id }?.let(queue::addLast)
        }
    }
    return ScopedSessionFamily(session, directory)
}
