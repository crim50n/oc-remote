package dev.minios.ocremote.ui.screens.server

import dev.minios.ocremote.data.repository.EventReducer
import dev.minios.ocremote.domain.model.Session
import kotlinx.coroutines.flow.combine

/** A visit never follows a session into another directory or workspace. */
class ChatMcpScope internal constructor(
    private val sessionId: String,
    internal val directory: String,
    private val locationRevision: Long,
    private val reducer: EventReducer,
) {
    internal val current = combine(reducer.sessions, reducer.sessionLocationRevisions, ::matches)

    internal fun isCurrent(): Boolean = matches(reducer.sessions.value, reducer.sessionLocationRevisions.value)

    private fun matches(sessions: List<Session>, revisions: Map<String, Long>): Boolean =
        (revisions[sessionId] ?: 0L) == locationRevision &&
            sessions.singleOrNull { it.id == sessionId }?.let {
                it.directory == directory && it.workspaceId.isNullOrBlank()
            } == true
}
