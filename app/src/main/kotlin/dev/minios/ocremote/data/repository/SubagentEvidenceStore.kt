package dev.minios.ocremote.data.repository

import dev.minios.ocremote.domain.model.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class SubagentExecutionEvidence(
    val busy: Long = 0,
    val idle: Long = 0,
    val outcome: String? = null,
)

/** Every field is attributed at the actual SSE/request ingress, never inferred from a bare ID. */
internal data class ScopedSubagentEvidence(
    val serverId: String,
    val sessions: Map<String, Session> = emptyMap(),
    val statuses: Map<String, SessionStatus> = emptyMap(),
    val unknownStatuses: Set<String> = emptySet(),
    val pending: List<PendingInteraction> = emptyList(),
    val executions: Map<String, SubagentExecutionEvidence> = emptyMap(),
    val messages: Map<String, List<Message>> = emptyMap(),
    val parts: Map<String, List<Part>> = emptyMap(),
    val revision: Long = 0,
    val endedJobs: Set<BackgroundJobRun> = emptySet(),
)

/** Auxiliary projection only: the existing general reducer's ID/storage contracts are unchanged. */
internal class SubagentEvidenceStore {
    private val lock = Any()
    private val mutable = MutableStateFlow<Map<String, ScopedSubagentEvidence>>(emptyMap())
    val state = mutable.asStateFlow()
    private var sequence = 0L
    private val childRevisions = mutableMapOf<Pair<String, String>, Long>()
    // Reuse the production streaming/history reducer, isolated by actual ingress server.
    // Its collector is disabled, so it never creates another auxiliary store.
    private val histories = mutableMapOf<String, EventReducer>()
    private fun historyReducer(server: String) = histories.getOrPut(server) { EventReducer(collectScopedEvidence = false) }
    private fun publishHistory(server: String, history: EventReducer) {
        val old = snapshot(server)
        if (old.messages != history.messages.value || old.parts != history.parts.value)
            mutable.value = mutable.value + (server to old.copy(messages = history.messages.value, parts = history.parts.value))
    }
    fun history(server: String, sessionId: String, messages: List<MessageWithParts>) = synchronized(lock) {
        val history = historyReducer(server)
        history.mergeMessages(sessionId, messages.filter { it.info.sessionId == sessionId }.map { message ->
            message.copy(parts = message.parts.filter { it.sessionId == sessionId && it.messageId == message.info.id })
        })
        publishHistory(server, history)
    }
    fun clearHistory(server: String, sessionId: String) = synchronized(lock) {
        histories[server]?.let { history ->
            history.clearSessionHistory(sessionId)
            publishHistory(server, history)
        }
    }

    private fun snapshot(server: String) = mutable.value[server] ?: ScopedSubagentEvidence(server)
    private fun publish(server: String, value: ScopedSubagentEvidence) {
        mutable.value = mutable.value + (server to value.copy(revision = ++sequence))
    }
    private fun advance(server: String, child: String) {
        childRevisions[server to child] = ++sequence
    }

    fun captureChild(server: String, child: String): Long = synchronized(lock) {
        // Retain an absence token too: subsequent events must invalidate an in-flight first GET.
        childRevisions.getOrPut(server to child) { 0L }
    }
    fun capture(server: String): Long = synchronized(lock) { snapshot(server).revision }

    private fun merge(session: Session, execution: SubagentExecutionEvidence?): Session {
        if (execution == null) return session
        val busy = maxOf(session.time.busy ?: 0, execution.busy)
        val idle = maxOf(session.time.idle ?: 0, execution.idle)
        return session.copy(
            outcome = if (execution.idle > 0 && execution.idle >= (session.time.idle ?: 0))
                execution.outcome else session.outcome,
            time = session.time.copy(
                updated = maxOf(session.time.updated, busy, idle),
                busy = busy.takeIf { it > 0 },
                idle = idle.takeIf { it > 0 },
            ),
        )
    }

    fun sessions(server: String, incoming: List<Session>) = synchronized(lock) {
        val old = snapshot(server)
        val sessions = old.sessions.toMutableMap()
        incoming.forEach { value ->
            // Attribution comes from the request/SSE connection, not an optional serialized field.
            val session = value.copy(serverId = server)
            val previous = sessions[session.id]
            if (previous == null || previous.time.updated <= session.time.updated) {
                sessions[session.id] = merge(session, old.executions[session.id])
                advance(server, session.id)
            }
        }
        publish(server, old.copy(sessions = sessions))
    }

    fun reconcileChild(server: String, session: Session, expected: Long): Boolean = synchronized(lock) {
        if (childRevisions[server to session.id] != expected) return@synchronized false
        sessions(server, listOf(session))
        true
    }

    fun selection(server: String, child: String, at: Long, transform: (Session) -> Session) = synchronized(lock) {
        val old = snapshot(server)
        val session = old.sessions[child] ?: return@synchronized
        if (at > 0 && at < session.time.updated) return@synchronized
        val updated = transform(session).let { it.copy(time = it.time.copy(updated = maxOf(it.time.updated, at))) }
        advance(server, child)
        val moved = session.directory != updated.directory || session.workspaceId != updated.workspaceId
        publish(server, old.copy(sessions = old.sessions + (child to updated),
            statuses = if (moved) old.statuses - child else old.statuses,
            unknownStatuses = if (moved) old.unknownStatuses + child else old.unknownStatuses,
            pending = if (moved) old.pending.filterNot { it.sessionId == child } else old.pending))
    }

    private fun status(server: String, child: String, status: SessionStatus, at: Long? = null, outcome: String? = null) {
        val old = snapshot(server)
        val execution = old.executions[child] ?: SubagentExecutionEvidence()
        if (at != null && at > 0 && at < maxOf(execution.busy, execution.idle,
                old.sessions[child]?.time?.busy ?: 0, old.sessions[child]?.time?.idle ?: 0)) return
        val updated = if (at == null || at <= 0) execution else if (outcome == null)
            execution.copy(busy = at) else execution.copy(idle = at, outcome = outcome)
        advance(server, child) // Includes absent children and generic status ABA.
        val session = old.sessions[child]
        publish(server, old.copy(
            sessions = if (session == null) old.sessions else old.sessions + (child to merge(session, updated)),
            statuses = old.statuses + (child to status),
            unknownStatuses = old.unknownStatuses - child,
            executions = if (at == null || at <= 0) old.executions else old.executions + (child to updated),
        ))
    }

    fun statuses(server: String, expected: Long, values: Map<String, SessionStatus>,
        unknown: Set<String> = emptySet()): Boolean = synchronized(lock) {
        val old = snapshot(server)
        if (old.revision != expected) return@synchronized false
        publish(server, old.copy(statuses = old.statuses - unknown + values,
            unknownStatuses = (old.unknownStatuses + unknown) - values.keys))
        true
    }

    fun pending(server: String, expected: Long, sessionIds: Set<String>, values: List<PendingInteraction>): Boolean =
        synchronized(lock) {
            val old = snapshot(server)
            if (old.revision != expected) return@synchronized false
            publish(server, old.copy(pending = old.pending.filterNot { it.sessionId in sessionIds } +
                values.filter { it.sessionId in sessionIds }))
            true
        }

    fun event(server: String, event: SseEvent) = synchronized(lock) {
        // Do not copy tool state back out of the general bare-ID reducer: reduce the
        // actual event in its own source history, including V2 progress/input/end frames.
        when (event) {
            is SseEvent.MessageUpdated, is SseEvent.MessageContentUpdated, is SseEvent.MessageRemoved,
            is SseEvent.MessagePartUpdated, is SseEvent.MessagePartDelta, is SseEvent.MessagePartRemoved,
            is SseEvent.NextStepStarted, is SseEvent.NextStepEnded, is SseEvent.NextStepFailed,
            is SseEvent.NextAgentSwitched, is SseEvent.NextModelSwitched,
            is SseEvent.NextContextUpdated, is SseEvent.NextSynthetic,
            is SseEvent.NextShellStarted, is SseEvent.NextShellEnded,
            is SseEvent.NextTextStarted, is SseEvent.NextTextDelta, is SseEvent.NextTextEnded,
            is SseEvent.NextReasoningStarted, is SseEvent.NextReasoningDelta, is SseEvent.NextReasoningEnded,
            is SseEvent.NextToolInputStarted, is SseEvent.NextToolInputDelta, is SseEvent.NextToolInputEnded,
            is SseEvent.NextToolCalled, is SseEvent.NextToolProgress, is SseEvent.NextToolSuccess, is SseEvent.NextToolFailed,
            is SseEvent.SkillActivated, is SseEvent.SessionDeleted, is SseEvent.SessionRevertCommitted -> {
                val history = historyReducer(server)
                history.processEvent(event, server)
                publishHistory(server, history)
            }
            else -> Unit
        }
        fun add(interaction: PendingInteraction) {
            val old = snapshot(server)
            publish(server, old.copy(pending = old.pending.filterNot {
                it::class == interaction::class && it.id == interaction.id && it.sessionId == interaction.sessionId
            } + interaction))
        }
        fun remove(child: String, id: String, permission: Boolean) {
            val old = snapshot(server)
            publish(server, old.copy(pending = old.pending.filterNot {
                it.sessionId == child && it.id == id && (it is PendingInteraction.Permission) == permission
            }))
        }
        when (event) {
            is SseEvent.SessionStatus -> status(server, event.sessionId, event.status,
                event.timestamp.takeIf { event.status is SessionStatus.Busy })
            is SseEvent.SessionIdle -> status(server, event.sessionId, SessionStatus.Idle,
                event.timestamp.takeIf { event.outcome != null }, event.outcome)
            is SseEvent.SessionError -> event.sessionId?.let {
                status(server, it, SessionStatus.Idle, event.timestamp, "failed")
            }
            is SseEvent.BackgroundJobEnded -> {
                val old = snapshot(server)
                if (event.run !in old.endedJobs) {
                    // This is independent of session status; a stale REST job response may arrive after the event.
                    val retained = old.endedJobs.toList().takeLast(511) + event.run
                    mutable.value = mutable.value + (server to old.copy(endedJobs = retained.toSet()))
                }
            }
            is SseEvent.PermissionAsked -> add(PendingInteraction.Permission(event))
            is SseEvent.QuestionAsked -> add(PendingInteraction.Question(event))
            is SseEvent.PermissionReplied -> remove(event.sessionId, event.requestId, true)
            is SseEvent.QuestionReplied -> remove(event.sessionId, event.requestId, false)
            is SseEvent.QuestionRejected -> remove(event.sessionId, event.requestId, false)
            is SseEvent.SessionDeleted -> {
                val old = snapshot(server)
                val id = event.info.id
                advance(server, id)
                publish(server, old.copy(sessions = old.sessions - id, statuses = old.statuses - id,
                    executions = old.executions - id, pending = old.pending.filterNot { it.sessionId == id }))
            }
            else -> Unit
        }
    }

    fun clear(server: String, transient: Boolean) = synchronized(lock) {
        val old = snapshot(server)
        childRevisions.keys.filter { it.first == server }.forEach { advance(it.first, it.second) }
        if (transient) histories[server]?.clearTransientForServer(server) else histories.remove(server)
        publish(server, if (transient) old.copy(statuses = emptyMap(),
            unknownStatuses = old.sessions.keys + old.executions.keys + old.statuses.keys, pending = emptyList(),
            endedJobs = emptySet())
            else ScopedSubagentEvidence(server))
    }
    fun clearAll() = synchronized(lock) {
        (mutable.value.keys + childRevisions.keys.map { it.first }).toSet().forEach { clear(it, false) }
    }
}
