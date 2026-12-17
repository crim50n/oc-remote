package dev.minios.ocremote.service

import dev.minios.ocremote.data.repository.AssistantReply
import dev.minios.ocremote.domain.model.Message
import dev.minios.ocremote.domain.model.MessageWithParts
import dev.minios.ocremote.domain.model.Part
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.SessionStatus
import dev.minios.ocremote.domain.model.SseEvent
import dev.minios.ocremote.domain.model.TimeInfo
import dev.minios.ocremote.domain.model.replyTime

private const val SSE_REPLY_SKEW_MS = 10 * 60 * 1000L

/** Match fresh history to the terminal snapshot, rather than to session.updated or a previous turn. */
internal fun Session.recoveredAssistantReply(history: List<MessageWithParts>): AssistantReply? {
    val idle = time.idle ?: return null
    val busy = time.busy ?: 0
    if (outcome != "succeeded" || busy > idle) return null
    val newest = history.filter { item ->
        val message = item.info
        message is Message.Assistant && message.sessionId == id && message.time.created in busy..idle
    }.maxByOrNull { it.info.time.created } ?: return null
    val assistant = newest.info as Message.Assistant
    val completed = assistant.replyTime(newest.parts)?.takeIf { it <= idle } ?: return null
    return AssistantReply(id, completed, assistant.id)
}

/**
 * Connection-attempt-local corroboration. A REST history merge or an idle/status-only replay
 * cannot produce an unread reply; an exact assistant message needs live stream evidence.
 */
internal class SessionReplyStream(private val openedAt: Long, private val now: () -> Long = System::currentTimeMillis) {
    private data class Address(val sessionId: String, val messageId: String)
    private data class Step(val address: Address, val at: Long, val finish: String? = null)
    private val v1Live = LinkedHashMap<Address, Unit>(32, 0.75f, true)
    private val v1Completed = LinkedHashMap<Address, Message.Assistant>(32, 0.75f, true)
    private val v2Steps = LinkedHashMap<String, Step>(32, 0.75f, true)
    private val v2Success = LinkedHashMap<String, Long>(32, 0.75f, true)
    private val v2Started = LinkedHashMap<String, Long>(32, 0.75f, true)

    fun receive(
        event: SseEvent,
        v2: Boolean,
        session: (String) -> Session?,
        messages: (String) -> List<Message>,
        parts: (String) -> List<Part>,
    ): AssistantReply? {
        fun assistant(address: Address): Message.Assistant? = messages(address.sessionId)
            .filterIsInstance<Message.Assistant>()
            .firstOrNull { it.id == address.messageId && it.sessionId == address.sessionId }

        fun v1Reply(address: Address): AssistantReply? {
            if (address !in v1Live) return null
            val message = v1Completed[address] ?: return null
            val time = message.replyTime(parts(message.id)) ?: return null
            v1Live.remove(address)
            v1Completed.remove(address)
            if (!fresh(time) || session(address.sessionId)?.isVoiceReasoning == true) return null
            return AssistantReply(address.sessionId, time, message.id)
        }

        fun v2Reply(id: String): AssistantReply? {
            val step = v2Steps[id]?.takeIf { it.finish != null } ?: return null
            val time = v2Success[id] ?: return null
            val sessionInfo = session(id)
            val address = step.address
            // A reconnect can lose step.started: step.ended identifies the exact
            // assistant message even if the reducer only received its text part.
            val message = assistant(address) ?: Message.Assistant(
                address.messageId, id, time = TimeInfo(step.at, step.at), parentId = "", finish = step.finish,
            )
            val completed = message.replyTime(parts(message.id)) ?: return null
            if (completed > time || message.time.created < maxOf(sessionInfo?.time?.busy ?: 0, v2Started[id] ?: 0) ||
                sessionInfo?.isVoiceReasoning == true || (sessionInfo?.time?.idle ?: 0) > time ||
                (sessionInfo?.time?.idle == time && sessionInfo?.outcome in setOf("failed", "interrupted"))
            ) return null
            v2Steps.remove(id)
            v2Success.remove(id)
            return AssistantReply(id, time, message.id)
        }

        fun noteV2Text(id: String, messageId: String, at: Long): AssistantReply? {
            val latest = v2Steps[id]
            if (latest?.address?.messageId == messageId) return v2Reply(id)
            if (messageId.isNotBlank() && fresh(at) && at >= (v2Started[id] ?: 0) && at > (latest?.at ?: 0)) {
                v2Steps.remember(id, Step(Address(id, messageId), at))
            }
            return null
        }

        if (event is SseEvent.SessionDeleted) {
            val id = event.info.id
            v1Live.keys.removeAll { it.sessionId == id }
            v1Completed.keys.removeAll { it.sessionId == id }
            v2Steps.remove(id)
            v2Success.remove(id)
            v2Started.remove(id)
            return null
        }
        if (event is SseEvent.MessageRemoved) {
            val address = Address(event.sessionId, event.messageId)
            v1Live.remove(address)
            v1Completed.remove(address)
            if (v2Steps[event.sessionId]?.address == address) v2Steps.remove(event.sessionId)
            return null
        }
        return if (!v2) when (event) {
            is SseEvent.MessageUpdated -> {
                val message = event.info as? Message.Assistant ?: return null
                val address = Address(message.sessionId, message.id)
                if (message.time.completed == null) v1Live.remember(address, Unit)
                else v1Completed.remember(address, message)
                v1Reply(address)
            }
            is SseEvent.MessagePartUpdated -> {
                val text = event.part as? Part.Text ?: return null
                if (text.synthetic == true || text.ignored == true) return null
                val address = Address(text.sessionId, text.messageId)
                v1Live.remember(address, Unit)
                v1Reply(address)
            }
            is SseEvent.MessagePartDelta -> {
                if (event.field != "text" || event.delta.isBlank()) return null
                val address = Address(event.sessionId, event.messageId)
                v1Live.remember(address, Unit)
                v1Reply(address)
            }
            is SseEvent.SessionError -> {
                v1Live.keys.removeAll { it.sessionId == event.sessionId }
                v1Completed.keys.removeAll { it.sessionId == event.sessionId }
                null
            }
            else -> null
        } else when (event) {
            is SseEvent.NextStepStarted -> {
                val latest = v2Steps[event.sessionId]
                if (!fresh(event.timestamp) || event.assistantMessageId.isBlank() ||
                    event.timestamp < maxOf(v2Started[event.sessionId] ?: 0, latest?.at ?: 0) ||
                    (event.timestamp == latest?.at && latest?.finish != null)
                ) return null
                v2Steps.remember(event.sessionId, Step(Address(event.sessionId, event.assistantMessageId), event.timestamp))
                // A just-received execution success can precede delayed message frames.
                if ((v2Success[event.sessionId] ?: 0) < event.timestamp) v2Success.remove(event.sessionId)
                null
            }
            is SseEvent.NextStepEnded -> {
                if (!fresh(event.timestamp) || event.assistantMessageId.isBlank() ||
                    event.timestamp < maxOf(v2Started[event.sessionId] ?: 0, v2Steps[event.sessionId]?.at ?: 0)
                ) return null
                val address = Address(event.sessionId, event.assistantMessageId)
                v2Steps.remember(event.sessionId, Step(address, event.timestamp, event.finish))
                v2Reply(event.sessionId)
            }
            is SseEvent.NextTextStarted -> noteV2Text(event.sessionId, event.messageId, event.timestamp)
            is SseEvent.NextTextEnded -> noteV2Text(event.sessionId, event.messageId, event.timestamp)
            is SseEvent.MessageContentUpdated ->
                if (v2Steps[event.sessionId]?.address?.messageId == event.messageId) v2Reply(event.sessionId) else null
            is SseEvent.SessionIdle -> {
                val time = event.timestamp?.takeIf(::fresh) ?: return null
                if (event.outcome != "succeeded") {
                    if ((v2Success[event.sessionId] ?: 0) <= time) v2Success.remove(event.sessionId)
                    return null
                }
                if (time < maxOf(session(event.sessionId)?.time?.busy ?: 0, v2Started[event.sessionId] ?: 0)) return null
                v2Success.remember(event.sessionId, maxOf(v2Success[event.sessionId] ?: 0, time))
                v2Reply(event.sessionId)
            }
            is SseEvent.SessionError -> {
                val id = event.sessionId ?: return null
                if ((v2Success[id] ?: 0) <= (event.timestamp ?: Long.MAX_VALUE)) v2Success.remove(id)
                null
            }
            is SseEvent.SessionStatus -> {
                val time = event.timestamp
                if (event.status == SessionStatus.Busy && time != null &&
                    time > (v2Started[event.sessionId] ?: 0)
                ) v2Started.remember(event.sessionId, time)
                if (event.status != SessionStatus.Idle && (time ?: Long.MAX_VALUE) > (v2Success[event.sessionId] ?: 0)) {
                    v2Success.remove(event.sessionId)
                }
                null
            }
            else -> null
        }
    }

    // The global stream doesn't request replay. Allow clock skew but reject old completion frames.
    private fun fresh(at: Long): Boolean = at > 0 && at in (openedAt - SSE_REPLY_SKEW_MS)..(now() + SSE_REPLY_SKEW_MS)

    private fun <K, V> LinkedHashMap<K, V>.remember(key: K, value: V) {
        put(key, value)
        if (size > 1024) remove(keys.first())
    }
}
