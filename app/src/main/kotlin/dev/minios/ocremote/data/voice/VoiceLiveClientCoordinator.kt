package dev.minios.ocremote.data.voice

import kotlinx.serialization.json.*

/**
 * One serialized media generation, driven by the existing media pump (no jobs or network ownership).
 * [dispatch] must use the existing VoiceDelegationBridge with its immutable target and replay ledger.
 * [tick] must run at least every 250ms while settling/awaiting append acknowledgement.
 *
 * App policy, not a provider turn guarantee: settle deltas for 500ms, bounded to 3s. Delegation
 * offset is the frozen input boundary. Never reuse already consumed input, guess a missing utterance,
 * or mistake future input for a late fragment. New speech does not cancel admitted coding work.
 */
internal class VoiceLiveClientCoordinator(
    private val call: VoiceCallIdentity,
    private val dispatch: (VoiceDelegationToolCall) -> VoiceDelegationDispatch,
    private val current: () -> Boolean,
    private val now: () -> Long,
    private val protocol: VoiceLiveClientProtocol = VoiceLiveClientProtocol(),
    private val claim: (VoiceDelegationToolCall) -> Boolean = { true },
    private val reason: ((String, VoiceReasoningInput) -> Unit)? = null,
    private val retireReasoning: (String) -> Unit = {},
    private val codingCurrent: () -> Boolean = { true },
    private val continueReasoning: ((String, suspend () -> VoiceReasoningDecision) -> Unit)? = null,
    private val typedResult: (VoiceTextResult) -> Unit = {},
    private val backendModelLabel: String = "",
    private val backendAnswer: (VoiceBackendAnswer) -> Unit = {},
) : AutoCloseable {
    enum class Phase { SETTLING, REASONING, DISPATCHED, QUEUED, SENT, ACCEPTED, REJECTED, UNCERTAIN, SUPERSEDED }
    private class Request(val id: String, val offset: Long, val created: Long, val typedText: String? = null) {
        val typed = typedText != null
        var phase = Phase.SETTLING
        var changed = created
        var revision = 0L
        var pending: List<JsonObject>? = null
        // A typed completion mixes silent context and speakable results; each ACK must
        // match both the outgoing event ID and that event's append channel.
        val eventIds = linkedMapOf<String, Boolean>()
        val awaitingAcks = linkedSetOf<String>()
        var resume: (suspend (String) -> VoiceReasoningDecision)? = null
        var sentAt = 0L
        var codingResult = false
        var typedReported = false
        var inputText: String? = typedText
        var inputStartMs: Long? = null
        var finalAnswer: String? = null
        var backendReported = false
    }
    private val requests = linkedMapOf<String, Request>()
    private val transcripts = ArrayDeque<VoiceLiveClientProtocol.Event.Transcript>()
    private val seenTranscript = linkedSetOf<String>()
    // A missing unconsumed fragment invalidates the next delegation, not the voice call.
    private var transcriptOverflowed = false
    private var consumedThrough = -1L
    private var latestInputEnd = -1L
    @Volatile private var revision = 0L
    @Volatile private var closed = false

    /** Counts/phases only; no text, arbitrary IDs or target details in diagnostics. */
    fun phases(): Map<Phase, Int> = requests.values.groupingBy { it.phase }.eachCount()

    /** The surrounding actor already applies voiceClientRejection before this method. */
    fun receive(root: JsonObject): Boolean {
        if (!live()) return false
        when (val event = protocol.decode(root)) {
            is VoiceLiveClientProtocol.Event.Transcript -> {
                if (event.id in seenTranscript) return true
                if (seenTranscript.size >= 2048) {
                    // Keep recent de-duplication without terminating a long conversation.
                    // Refuse the next task rather than allowing an old replay into its input.
                    val recent = seenTranscript.toList().takeLast(1024)
                    seenTranscript.clear()
                    seenTranscript.addAll(recent)
                    transcriptOverflowed = true
                    transcripts.clear()
                }
                seenTranscript += event.id
                if (event.user && event.end <= consumedThrough) return true
                if (transcripts.size >= 96 || transcripts.sumOf { it.text.length } + event.text.length > 12 * 1024) {
                    // Never truncate a not-yet-admitted user request into a different command.
                    while (transcripts.isNotEmpty() && (!transcripts.first().user ||
                            transcripts.first().end <= consumedThrough)) transcripts.removeFirst()
                    if (transcripts.size >= 96 || transcripts.sumOf { it.text.length } + event.text.length > 12 * 1024) {
                        // No partially reconstructed coding task is ever submitted. The
                        // following delegation gets a clarification instead of killing Live.
                        transcriptOverflowed = true
                        transcripts.clear()
                    }
                }
                transcripts += event
                if (event.user && event.text.isNotBlank()) {
                    revision++
                    latestInputEnd = maxOf(latestInputEnd, event.end)
                    requests.values.filter { it.phase == Phase.SETTLING }.forEach {
                        if (event.start > it.offset) {
                            it.phase = Phase.SUPERSEDED
                            consumedThrough = maxOf(consumedThrough, it.offset)
                        } else {
                            it.changed = now()
                        }
                    }
                }
            }
            is VoiceLiveClientProtocol.Event.Delegation -> {
                requests[event.id]?.let {
                    if (it.typed || it.offset != event.offset) protocolFailure()
                    return true
                }
                if (requests.size >= 128) capacity()
                // Already running assistant work survives speech and later independent requests.
                // Complete model/tool turns are serialized by the call-owned assistant worker.
                requests.values.filter { it.phase == Phase.SETTLING }.forEach {
                    it.phase = Phase.SUPERSEDED
                    consumedThrough = maxOf(consumedThrough, it.offset)
                }
                val request = Request(event.id, event.offset, now())
                requests[event.id] = request
                if (transcriptOverflowed) {
                    consumedThrough = maxOf(consumedThrough, event.offset)
                    transcripts.removeAll { it.end <= consumedThrough }
                    transcriptOverflowed = false
                    queue(request, TRANSCRIPT_OVERFLOW_NOTICE, false, reasoning = reason != null)
                } else if (event.offset <= consumedThrough || latestInputEnd > event.offset) {
                    request.phase = Phase.SUPERSEDED
                }
            }
            is VoiceLiveClientProtocol.Event.Acknowledged -> {
                val request = requests.values.firstOrNull { event.eventId != null && event.eventId in it.eventIds }
                if (request != null && request.phase in setOf(Phase.SENT, Phase.UNCERTAIN) &&
                    request.eventIds[event.eventId] == event.thinking) {
                    request.awaitingAcks.remove(event.eventId)
                    if (request.awaitingAcks.isEmpty()) request.phase = Phase.ACCEPTED // Not speech confirmation.
                }
            }
            null -> return false
        }
        return true
    }

    /** Local user input is explicit, not a fabricated ASR event or provider delegation. */
    fun typed(id: String, text: String): Boolean {
        if (!live() || reason == null || !validVoiceText(text) || id.isBlank() || id.length > 128 ||
            requests.containsKey(id) || requests.size >= 128) return false
        val preparation = VoiceDelegationToolCall("reason:$id", "reason", "{}",
            VoiceDelegationDialect.LIVE_CLIENT_APPEND, delegationId = id)
        if (!claim(preparation)) return false
        val frontier = consumedThrough
        val pending = transcripts.filter { it.end > frontier }
            .sortedWith(compareBy({ it.start }, { it.end }))
        val references = transcripts.filter { it.end <= frontier }.takeLast(6)
        // The text supersedes only not-yet-started voice preparation. Already admitted work
        // keeps its tool continuation; its result still reaches this same assistant worker.
        requests.values.filter { it.phase == Phase.SETTLING }.forEach { it.phase = Phase.SUPERSEDED }
        revision++
        consumedThrough = maxOf(consumedThrough, latestInputEnd)
        val request = Request(id, consumedThrough, now(), typedText = text)
        request.revision = revision
        request.phase = Phase.REASONING
        requests[id] = request
        VoiceRouteTrace.record(VoiceRouteStage.INPUT_RECEIVED, VoiceRouteOutcome.ACCEPTED, request = id)
        reason.invoke(id, VoiceReasoningInput(text, references, pending, typed = true, requestId = id,
            admissionCurrent = admissionGate(request.revision)))
        return true
    }

    fun tick() {
        if (!live()) return
        if (transcriptOverflowed) {
            requests.values.filter { it.phase == Phase.SETTLING }.forEach { request ->
                consumedThrough = maxOf(consumedThrough, request.offset)
                queue(request, TRANSCRIPT_OVERFLOW_NOTICE, false, reasoning = reason != null)
            }
        }
        requests.values.filter { it.phase == Phase.SETTLING }.forEach { request ->
            val frontier = consumedThrough
            val crossingConsumed = transcripts.any {
                it.user && it.start < frontier && it.end > frontier && it.start <= request.offset
            }
            val eligible = transcripts.filter {
                it.user && it.start >= frontier && it.end > frontier &&
                    it.start <= request.offset && it.end <= request.offset
            }
            // Deltas/gaps are not turns. Keep ALL unconsumed user restrictions. The selected
            // assistant can interpret a greeting, pauses and interleaved speech using the full
            // conversation; only the legacy direct-coding route must refuse that ambiguity.
            val candidates = mutableListOf<VoiceLiveClientProtocol.Event.Transcript>()
            var unordered = false
            var ambiguousGap = false
            eligible.forEach { fragment ->
                candidates.lastOrNull()?.let { previous ->
                    if (fragment.start < previous.start) unordered = true
                    if (fragment.start - previous.end >= 1500 || transcripts.any {
                            !it.user && it.start >= previous.end && it.end <= fragment.start
                         }) ambiguousGap = true
                }
                candidates += fragment
            }
            val timedOut = now() - request.created >= 3000
            if (!timedOut && (candidates.isEmpty() || now() - request.changed < 500)) return@forEach
            val utterance = candidates.joinToString("") { it.text }
            // Too old, crossing the boundary, missing, oversized or still changing: clarify, never guess.
            val crossing = transcripts.any { it.user && it.start <= request.offset && it.end > request.offset }
            val stale = candidates.lastOrNull()?.let { request.offset - it.end > 10_000 } ?: true
            consumedThrough = maxOf(consumedThrough, request.offset)
            if (utterance.isBlank() || utterance.length > VoiceLiveClientProtocol.MAX_UTTERANCE ||
                crossingConsumed || (ambiguousGap && reason == null) || crossing || stale || unordered ||
                timedOut && now() - request.changed < 500) {
                queue(request, "No coding request was submitted: the current utterance was missing, incomplete or ambiguous. Ask the user to repeat it. This does not mean the linked session is inaccessible.", false, reasoning = reason != null)
                return@forEach
            }
            val references = transcripts.filter { it.end <= candidates.first().start && it !in candidates }.takeLast(6)
            request.revision = revision
            if (reason != null) {
                // Spend preparation across media generations too. A replayed provider delegation
                // must not trigger another paid reasoning request even if coding was never invoked.
                val preparation = VoiceDelegationToolCall("reason:${request.id}", "reason", "{}",
                    VoiceDelegationDialect.LIVE_CLIENT_APPEND, delegationId = request.id)
                if (!claim(preparation)) protocolFailure()
                request.phase = Phase.REASONING
                request.inputText = utterance
                request.inputStartMs = candidates.first().start
                val conversation = transcripts.filter { it.start >= frontier && it.end <= request.offset }
                    .sortedWith(compareBy({ it.start }, { it.end }))
                VoiceRouteTrace.record(VoiceRouteStage.INPUT_RECEIVED, VoiceRouteOutcome.ACCEPTED, request = request.id)
                val input = VoiceReasoningInput(utterance, references, conversation, requestId = request.id,
                    admissionCurrent = admissionGate(request.revision))
                reason.invoke(request.id, input)
                return@forEach
            }
            dispatch(request, protocol.tool(request.id, utterance))
        }
        requests.values.filter { it.phase == Phase.SENT && now() - it.sentAt >= 8000 }.forEach {
            it.phase = Phase.UNCERTAIN // No retry: accepted context may have lost its ACK.
        }
    }

    /** Actor-only completion. Read-only reasoning survives speech; a superseded new action is refused. */
    fun reasoned(id: String, decision: VoiceReasoningDecision?) {
        if (!live()) return
        val request = requests[id] ?: protocolFailure()
        if (request.phase != Phase.REASONING) return
        when (decision) {
            null -> {
                reportTyped(request, VoiceTextResult.Failed(id, VoiceTextProblem.FAILED))
                queue(request, "The assistant request failed. Do not claim completion or automatically repeat a coding task; inspect the linked chat before retrying.", false, reasoning = true)
            }
            is VoiceReasoningDecision.Answer -> {
                request.codingResult = request.codingResult || decision.sessionBound
                if (!request.codingResult || codingCurrent()) {
                    reportTyped(request, VoiceTextResult.Answer(id, decision.text))
                    request.finalAnswer = decision.text.takeIf { decision.fromBackend }
                } else reportTyped(request, VoiceTextResult.Failed(id, VoiceTextProblem.SUPERSEDED))
                queue(request, decision.text, false, reasoning = true)
            }
            is VoiceReasoningDecision.Delegate -> {
                request.resume = decision.resume
                // Keep read-only reasoning alive during speech, but never admit a newly proposed
                // action from an input superseded before admission (possibly a user correction).
                if (request.revision != revision) {
                    if (!resume(request, VoiceAssistantProtocol.error("new_input_before_admission"))) {
                        request.phase = Phase.SUPERSEDED
                        reportTyped(request, VoiceTextResult.Failed(id, VoiceTextProblem.SUPERSEDED))
                    }
                } else {
                    val tool = try { protocol.tool(id, decision.text) }
                    catch (_: VoiceDelegationFailure) {
                        if (!resume(request, VoiceAssistantProtocol.error("voice_request_too_large")))
                            queue(request, "The complete request is too long to send safely. Ask for a shorter request without dropping its restrictions.", false, reasoning = true)
                        return
                    }
                    dispatch(request, tool)
                }
            }
        }
    }

    fun beginReasoning(id: String): Boolean {
        val request = requests[id] ?: return false
        if (!reasoningCurrent(id)) return false
        if (request.revision != revision) {
            request.phase = Phase.SUPERSEDED
            reportTyped(request, VoiceTextResult.Failed(id, VoiceTextProblem.SUPERSEDED))
            return false
        }
        return true
    }

    fun reasoningCurrent(id: String): Boolean = live() && requests[id]?.phase == Phase.REASONING

    private fun dispatch(request: Request, proposed: VoiceDelegationToolCall) {
        val tool = VoiceDelegationToolCall(proposed.id, proposed.name, proposed.arguments, proposed.dialect,
            proposed.delegationId, proposed.responseId, proposed.delivery, proposed.attachments,
            admissionCurrent = admissionGate(request.revision))
        request.phase = Phase.DISPATCHED // Linearize before callback, including synchronous output.
        if (!claim(tool)) protocolFailure()
        when (val result = dispatch(tool)) {
            is VoiceDelegationDispatch.Accepted -> Unit
            is VoiceDelegationDispatch.Duplicate -> protocolFailure()
            is VoiceDelegationDispatch.Rejected -> {
                val text = VoiceAssistantProtocol.error(result.reason.name.lowercase())
                if (!resume(request, text)) queue(request, text, false)
            }
        }
    }

    /** Accept only the original bridge's exact client-append completion; no arbitrary wire outputs. */
    fun output(events: List<JsonObject>): Boolean {
        if (!live()) return false
        if (events.size != 1) protocolFailure()
        val event = events.single()
        if (event["type"] != JsonPrimitive("session.commentary.append")) protocolFailure()
        val id = (event["delegation_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: protocolFailure()
        val request = requests[id] ?: protocolFailure()
        if (request.phase != Phase.DISPATCHED) protocolFailure()
        if (!codingCurrent()) return false
        val text = (event["content"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: protocolFailure()
        if (text.length > 64 * 1024) protocolFailure()
        request.codingResult = true
        // Return the actual tool result to the selected assistant before anything is spoken.
        if (!resume(request, text)) queue(request, text, false)
        return true
    }

    /**
     * Send once. Set SENT before entering transport: false/throw is uncertain and never replayed.
     * The attachment owner serializes this and close with its generation/write gate.
     */
    fun flush(send: (List<JsonObject>) -> Boolean) {
        if (!live()) return
        requests.values.filter { it.phase == Phase.QUEUED }.forEach { request ->
            if (!live()) return
            if (request.codingResult && !codingCurrent()) {
                request.pending = null
                request.finalAnswer = null
                request.phase = Phase.REJECTED
                return@forEach
            }
            // Live owns speaking/interruptions. New speech does not silently bury completed work.
            val events = requireNotNull(request.pending)
            request.phase = Phase.SENT
            request.sentAt = now()
            request.pending = null
            try {
                if (!send(events)) {
                    request.phase = Phase.UNCERTAIN
                    throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.DELIVERY)
                }
            } catch (error: Exception) {
                request.phase = Phase.UNCERTAIN
                // The backend did answer, even when delivery to the voice model is uncertain.
                // Keep its exact final text as a request-labelled supplemental result.
                reportBackend(request)
                throw error
            }
            reportBackend(request)
        }
    }

    /** Known nonfatal provider rejection: retire only the exact append, no admission retry. */
    fun reject(rejection: VoiceClientRejection): Boolean {
        val request = requests.values.firstOrNull {
            rejection.requestId != null && rejection.requestId in it.eventIds
        } ?: return false
        if (request.phase == Phase.SENT || request.phase == Phase.UNCERTAIN) request.phase = Phase.REJECTED
        return true
    }

    /** Validate request UI attribution without turning pending permissions/forms into completion. */
    fun owns(event: VoiceDelegationInputEvent): Boolean =
        live() && event.call == call && requests[event.toolCallId]?.phase == Phase.DISPATCHED

    override fun close() {
        closed = true
        transcripts.clear()
        // This helper has no cancellation/abort capability. The owning bridge invalidates only
        // observation/delivery; admitted coding continues in its immutable OpenCode session.
        requests.values.forEach { it.pending = null; it.resume = null; it.finalAnswer = null; retireReasoning(it.id) }
    }

    private fun queue(request: Request, text: String, thinking: Boolean, reasoning: Boolean = false) {
        if (requests.values.count { it.phase == Phase.QUEUED } >= 16) capacity()
        if (request.phase == Phase.SETTLING) request.revision = revision
        // Only server-issued delegation IDs may go on the wire. A typed turn is app-owned.
        // Supply the original typed language/context before the result, not as a new
        // request. Both channels remain in this one guarded, never-replayed send batch.
        val events = request.typedText?.let(protocol::typedContext).orEmpty() +
            protocol.updates(if (request.typed) null else request.id, text, thinking, reasoning)
        request.pending = events
        request.eventIds.clear(); request.awaitingAcks.clear()
        events.forEach {
            request.eventIds[it.getValue("event_id").jsonPrimitive.content] =
                it["type"] == JsonPrimitive("session.thinking.append")
        }
        request.awaitingAcks += request.eventIds.keys
        request.phase = Phase.QUEUED
    }

    private fun resume(request: Request, output: String): Boolean {
        val continuation = request.resume ?: return false
        val callback = continueReasoning ?: protocolFailure()
        request.resume = null // Spend this result exactly once before calling any asynchronous code.
        request.phase = Phase.REASONING
        callback(request.id) { continuation(output) }
        return true
    }

    private fun reportTyped(request: Request, result: VoiceTextResult) {
        if (request.typed && !request.typedReported) {
            request.typedReported = true
            typedResult(result)
        }
    }

    private fun reportBackend(request: Request) {
        val text = request.finalAnswer ?: return
        request.finalAnswer = null
        if (request.backendReported || !live() || request.codingResult && !codingCurrent()) return
        val original = request.inputText ?: return
        request.backendReported = true
        // Local delivery success/failure does not change the final text's exact request owner.
        // No ACK or subsequent audio delta is treated as evidence of a matching spoken reply.
        backendAnswer(VoiceBackendAnswer(
            requestId = request.id, modelLabel = backendModelLabel, requestText = original, text = text,
            typedItemId = request.id.takeIf { request.typed }, inputStartMs = request.inputStartMs,
            inputEndMs = request.offset.takeIf { it >= 0 },
        ))
    }

    /** Capture a value, never the actor-owned mutable request map, for IO/MCP callbacks. */
    private fun admissionGate(expectedRevision: Long): () -> Boolean =
        { !closed && revision == expectedRevision && current() }

    private fun live() = !closed && current()

    private companion object {
        const val TRANSCRIPT_OVERFLOW_NOTICE =
            "No coding request was submitted: voice transcript context exceeded the safe buffer. " +
            "Please repeat your complete request. The live call remains active."
    }

    private fun capacity(): Nothing = throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.CAPACITY)
    private fun protocolFailure(): Nothing = throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.PROTOCOL)
}
