package dev.minios.ocremote.data.voice

import kotlinx.serialization.json.*
import java.util.UUID

/**
 * Pump-owned Live Responses state machine. Native tools run only after their exact response
 * completes. Output batches and typed input are spent before sending and are never replayed.
 * Responses text already flows to Live inside the provider; observing it here never appends it.
 */
internal class VoiceLiveResponsesCoordinator(
    private val config: VoiceLiveResponsesConfig,
    private val current: () -> Boolean,
    private val now: () -> Long,
    private val claim: (VoiceDelegationToolCall) -> Boolean,
    private val round: (Round) -> Unit,
    private val typedResult: (VoiceTextResult) -> Unit,
    private val backendAnswer: (VoiceBackendAnswer) -> Unit,
    private val report: (String) -> Unit,
) {
    class Round(val requestId: String, val responseId: String,
        val calls: List<VoiceDelegationToolCall>, val input: VoiceReasoningInput)
    private enum class Phase { RESPONDING, RUNNING, OUTPUT, FINISHED }
    private class Authority { @Volatile var reliable = true }
    private class Request(val id: String, var input: VoiceReasoningInput, val started: Long,
        val authority: Authority, val typedId: String? = null,
        val snapshot: (() -> VoiceReasoningInput)? = null,
        val windowStart: Long = -1L, val windowEnd: Long? = null) {
        var inputFrozen = false
        fun freezeInput() {
            if (inputFrozen) return
            input = snapshot?.invoke() ?: input
            inputFrozen = true
        }
        var phase = Phase.RESPONDING
        var responseId: String? = null
        var lastProgress = started
        var rounds = 0
        val calls = linkedMapOf<String, VoiceDelegationToolCall>()
        val messages = linkedMapOf<String, String>()
        var output: List<JsonObject>? = null
        var typedReported = false
    }
    private class Typed(val id: String, val text: String, val epoch: Long, val queued: Long)
    private val requests = linkedMapOf<String, Request>()
    private val finishedResponses = linkedSetOf<String>()
    private val knownCalls = linkedMapOf<String, VoiceDelegationToolCall>()
    private val clientEvents = linkedMapOf<String, String>()
    private val fragments = linkedMapOf<String, VoiceLiveClientProtocol.Event.Transcript>()
    private var consumedFragments = linkedSetOf<String>()
    private var transcriptChars = 0
    @Volatile private var epoch = 0L
    @Volatile private var typedEpoch = 0L
    @Volatile private var latestUserEnd = 0L
    private var lostUserContext = false
    private var lostContextRevision = 0L
    private var lastDelegationOffset = -1L
    private var pending: Typed? = null
    @Volatile private var closed = false
    // A retired request with no response ID cannot safely lend a late untagged event to new input.
    private var unattributedQuarantined = false
    val working: Boolean get() = !closed && (pending != null || requests.values.any { it.phase != Phase.FINISHED })

    fun typed(id: String, text: String): Boolean {
        if (closed || !current() || unattributedQuarantined || pending != null ||
            !validVoiceText(text) || id in requests || requests.size >= 128) return false
        typedEpoch++
        // Earlier voice fragments remain conversational context, not a second actionable request.
        consumedFragments.addAll(fragments.keys)
        pending = Typed(id, text, ++epoch, now())
        return true
    }

    fun receive(root: JsonObject) {
        if (closed || !current()) return
        when (root.string("type")) {
            "session.input_transcript.delta", "session.output_transcript.delta" -> transcript(root)
            "session.delegation.created" -> delegation(root)
            "response.event" -> response(root)
        }
    }

    private fun transcript(root: JsonObject) {
        val decoded = VoiceLiveClientProtocol().decode(root) as? VoiceLiveClientProtocol.Event.Transcript ?: return
        val previous = fragments[decoded.id]
        if (previous != null) {
            if (previous.text != decoded.text || previous.user != decoded.user ||
                previous.start != decoded.start || previous.end != decoded.end) protocol()
            return
        }
        if (decoded.user) {
            epoch++; latestUserEnd = maxOf(latestUserEnd, decoded.end)
            requests.values.filter { it.inputFrozen && it.snapshot != null &&
                decoded.end > it.windowStart && (it.windowEnd == null || decoded.end <= it.windowEnd) &&
                it.input.references.none { fragment -> fragment.id == decoded.id } }
                .forEach { it.authority.reliable = false }
        }
        fragments[decoded.id] = decoded
        transcriptChars += decoded.text.length
        while (fragments.size > 256 || transcriptChars > 64 * 1024) {
            val old = fragments.entries.first()
            fragments.remove(old.key)
            if (old.value.user && old.key !in consumedFragments) {
                lostUserContext = true
                lostContextRevision++
            }
            consumedFragments.remove(old.key)
            transcriptChars -= old.value.text.length
        }
    }

    private fun delegation(root: JsonObject) {
        val value = root["delegation"] as? JsonObject ?: protocol()
        if (value.string("target") != "responses") throw VoiceFailure(VoiceFailure.Reason.UNSUPPORTED)
        val id = value.id("id")
        if (id in requests) return
        if (requests.size >= 128) protocol()
        val offsetValue = root["offset_ms"]
        val offset = offsetValue?.let {
            (it as? JsonPrimitive)?.takeUnless { value -> value.isString }?.longOrNull
                ?.takeIf { value -> value >= 0 } ?: protocol()
        }
        val lowerBoundary = lastDelegationOffset
        if (offset != null) lastDelegationOffset = maxOf(lastDelegationOffset, offset)
        val capturedTypedEpoch = typedEpoch
        val inputBoundary = offset ?: latestUserEnd
        val completeContext = !lostUserContext && offset != null
        val contextRevision = lostContextRevision
        lostUserContext = false
        val authority = Authority().also { it.reliable = completeContext }
        val owned = linkedMapOf<String, VoiceLiveClientProtocol.Event.Transcript>()
        fun snapshot(): VoiceReasoningInput {
            val context = fragments.values.filter { offset == null || it.end <= offset }
                .sortedWith(compareBy({ it.start }, { it.end }))
            val fresh = context.filter { it.id !in consumedFragments &&
                (owned.isEmpty() || offset != null && it.end > lowerBoundary) }
            if (fresh.any { it.user && it.start < lowerBoundary && it.end > lowerBoundary })
                authority.reliable = false
            // Late ASR fragments before the recorded delegation offset still belong to this
            // audio window. A later delegation cannot consume an earlier window's fragments.
            fresh.filter { it.end > lowerBoundary }.forEach {
                val previous = owned[it.id]
                if (previous != null && previous.text != it.text) protocol()
                owned[it.id] = it
            }
            consumedFragments.addAll(owned.keys)
            if (lostContextRevision != contextRevision) authority.reliable = false
            val references = owned.values.sortedWith(compareBy({ it.start }, { it.end }))
            return VoiceReasoningInput(
                utterance = references.filter { it.user }.joinToString("") { it.text },
                references = references,
                conversation = context,
                requestId = id,
                admissionCurrent = { !closed && current() && authority.reliable && completeContext &&
                    typedEpoch == capturedTypedEpoch && latestUserEnd <= inputBoundary },
            )
        }
        requests[id] = Request(id, snapshot(), now(), authority, snapshot = ::snapshot,
            windowStart = lowerBoundary, windowEnd = offset)
        // A provider may identify the initial nested response in the delegation itself.
        value.string("response_id")?.let { requests.getValue(id).responseId = checkedId(it) }
    }

    private fun response(root: JsonObject) {
        val event = root["event"] as? JsonObject ?: protocol()
        val type = event.string("type") ?: return
        val response = event["response"] as? JsonObject
        val id = event.string("response_id") ?: response?.string("id")
        if (id != null) {
            checkedId(id)
            if (response?.string("id")?.let { it != id } == true) protocol()
            if (id in finishedResponses) return
        }
        val delegation = root.string("delegation_id")
        if (delegation != null && requests[delegation]?.phase == Phase.FINISHED) {
            id?.let(finishedResponses::add)
            return
        }
        val waiting = requests.values.filter { it.phase == Phase.RESPONDING }
        if (delegation == null && (id == null || waiting.none { it.responseId == id })) {
            val candidates = if (id == null) waiting else waiting.filter { it.responseId == null }
            if (candidates.size > 1) {
                // FIFO is useful for provider conversation progress, but is not evidence that
                // a tool belongs to one of several different user requests. Invalidate every
                // candidate, including the one that becomes unique after this event is bound.
                candidates.forEach { it.authority.reliable = false; reportTyped(it, accepted = false) }
            }
        }
        val owner = if (delegation != null) waiting.firstOrNull { it.id == delegation }
            else if (id != null) waiting.firstOrNull { it.responseId == id }
                ?: if (unattributedQuarantined) null else waiting.firstOrNull { it.responseId == null }
            else if (unattributedQuarantined) null else waiting.firstOrNull()
        if (owner == null) return
        if (id != null) {
            if (owner.responseId != null && owner.responseId != id) protocol()
            owner.responseId = id
        }
        owner.lastProgress = now()
        when (type) {
            "error" -> {
                report("Embedded Live response failed; no request repeated")
                finish(owner, false)
            }
            "response.created" -> reportTyped(owner, accepted = true)
            "response.output_item.done" -> (event["item"] as? JsonObject)?.let { collect(owner, it) }
            "response.completed", "response.failed", "response.incomplete", "response.cancelled" -> {
                val responseId = owner.responseId ?: return
                if (!finishedResponses.add(responseId)) return
                if (type != "response.completed") { finish(owner, false); return }
                (response?.get("output") as? JsonArray)?.let { output ->
                    if (output.size > 64) protocol()
                    output.forEach { collect(owner, it as? JsonObject ?: protocol()) }
                }
                reportTyped(owner, accepted = true)
                owner.freezeInput()
                if (owner.calls.isEmpty()) {
                    val answer = owner.messages.values.joinToString("\n")
                    if (owner.authority.reliable && answer.isNotBlank() && answer.length <= MAX_DISPLAY_ANSWER) {
                        val refs = owner.input.references.filter { it.user }
                        backendAnswer(VoiceBackendAnswer(owner.id, VoiceLiveResponsesConfig.INTERNAL_MODEL,
                            owner.input.utterance, answer, typedItemId = owner.typedId,
                            inputStartMs = refs.minOfOrNull { it.start }, inputEndMs = refs.maxOfOrNull { it.end }))
                    }
                    finish(owner, true)
                } else if (owner.rounds >= VoiceAssistantProtocol.MAX_ROUNDS) finish(owner, false)
                else {
                    owner.rounds++
                    owner.phase = Phase.RUNNING
                    round(Round(owner.id, responseId, owner.calls.values.toList(), owner.input))
                }
            }
        }
    }

    private fun collect(owner: Request, item: JsonObject) {
        when (item.string("type")) {
            "function_call" -> {
                if (item["namespace"] != null && item["namespace"] != JsonNull ||
                    item["status"] != null && item["status"] != JsonPrimitive("completed")) protocol()
                val id = item.id("call_id")
                val name = item.string("name") ?: protocol()
                val arguments = item.string("arguments") ?: "{}"
                if (name.length !in 1..128 || arguments.length > 64 * 1024) protocol()
                val call = VoiceDelegationToolCall(id, name, arguments, VoiceDelegationDialect.LIVE_RESPONSES_FUNCTION,
                    owner.id.takeUnless { owner.typedId != null }, owner.responseId)
                val old = knownCalls[id]
                if (old != null) {
                    if (old.name != name || old.arguments != arguments) protocol()
                    return
                }
                if (knownCalls.size >= 256 || owner.calls.size >= 32 || !claim(call)) protocol()
                knownCalls[id] = call
                owner.calls[id] = call
            }
            "message" -> {
                if (item.string("role")?.let { it != "assistant" } == true) return
                val content = item["content"] as? JsonArray ?: return
                val text = content.mapNotNull { part ->
                    (part as? JsonObject)?.takeIf { it.string("type") == "output_text" }?.string("text")
                }.joinToString("\n")
                if (text.length > MAX_DISPLAY_ANSWER) return
                val id = item.string("id") ?: "message_${owner.messages.size}"
                // Terminal output may repeat the completed item; do not duplicate its answer text.
                if (item.string("id") == null && text in owner.messages.values) return
                owner.messages[id] = text
            }
        }
    }

    fun completed(value: Round, outputs: List<String>) {
        if (closed || !current()) return
        val owner = requests[value.requestId] ?: return
        if (owner.phase != Phase.RUNNING || owner.responseId != value.responseId) return
        require(outputs.size == value.calls.size)
        val events = value.calls.zip(outputs).map { (call, output) ->
            require(output.length <= VoiceAssistantProtocol.MAX_RESULT)
            buildJsonObject {
                put("type", "response.item.create")
                put("event_id", UUID.randomUUID().toString())
                putJsonObject("item") {
                    put("type", "function_call_output"); put("call_id", call.id); put("output", output)
                }
            }
        } + buildJsonObject { put("type", "response.create"); put("event_id", UUID.randomUUID().toString()) }
        owner.phase = Phase.OUTPUT
        owner.output = events
        owner.lastProgress = now()
    }

    fun flush(send: (List<JsonObject>) -> Boolean) {
        if (closed || !current()) return
        for (owner in requests.values.filter { it.phase == Phase.OUTPUT }) {
            val events = requireNotNull(owner.output)
            owner.output = null
            owner.phase = Phase.RESPONDING
            owner.responseId = null
            owner.calls.clear()
            owner.messages.clear()
            owner.lastProgress = now()
            events.forEach { clientEvents[it.id("event_id")] = owner.id }
            if (!send(events)) throw VoiceFailure(VoiceFailure.Reason.CONNECTION)
        }
        val text = pending ?: return
        if (unattributedQuarantined) {
            pending = null
            typedResult(VoiceTextResult.Failed(text.id, VoiceTextProblem.UNCERTAIN))
            return
        }
        if (requests.values.any { it.phase != Phase.FINISHED }) return
        pending = null
        val authority = Authority()
        val input = VoiceReasoningInput(text.text, emptyList(), fragments.values.toList(),
            typed = true, requestId = text.id,
            admissionCurrent = { !closed && current() && authority.reliable && epoch == text.epoch })
        val owner = Request(text.id, input, now(), authority, typedId = text.id)
        requests[text.id] = owner
        val events = listOf(buildJsonObject {
            put("type", "response.item.create"); put("event_id", "item_${text.id}")
            putJsonObject("item") {
                put("type", "message"); put("role", "user")
                putJsonArray("content") { add(buildJsonObject { put("type", "input_text"); put("text", text.text) }) }
            }
        }, buildJsonObject { put("type", "response.create"); put("event_id", "response_${text.id}") })
        events.forEach { clientEvents[it.id("event_id")] = owner.id }
        if (!send(events)) {
            finish(owner, false)
            throw VoiceFailure(VoiceFailure.Reason.CONNECTION)
        }
    }

    fun reject(rejection: VoiceClientRejection): Boolean {
        val owner = rejection.requestId?.let(clientEvents::get)?.let(requests::get)
        if (owner != null && owner.phase != Phase.FINISHED) {
            finish(owner, false)
            return true
        }
        if (rejection.requestId == null && knownCalls.isEmpty() &&
            rejection.diagnostic.providerDetail?.reason == VoiceProviderReason.MODEL_ACCESS_DENIED) {
            throw VoiceFailure(VoiceFailure.Reason.MODEL_ACCESS_DENIED,
                rejection.diagnostic.copy(fault = VoiceFault.AUTH))
        }
        return false
    }

    fun contextUpdate(): JsonObject = config.contextUpdate()

    fun tick() {
        if (closed || !current()) return
        // Model reasoning and admitted tools may be silent for a long time. Only an actual
        // provider terminal/rejection or call lifetime can retire work already sent.
        pending?.takeIf { now() - it.queued >= VOICE_CODING_WAIT_MS }?.let {
            pending = null
            typedResult(VoiceTextResult.Failed(it.id, VoiceTextProblem.FAILED))
        }
    }

    private fun finish(owner: Request, answered: Boolean) {
        if (!answered) owner.authority.reliable = false
        if (!answered && owner.phase == Phase.RESPONDING && owner.responseId == null)
            unattributedQuarantined = true
        owner.responseId?.let(finishedResponses::add)
        owner.phase = Phase.FINISHED
        owner.output = null
        owner.calls.clear()
        owner.messages.clear()
        if (!answered) reportTyped(owner, accepted = false)
    }

    private fun reportTyped(owner: Request, accepted: Boolean) {
        val id = owner.typedId ?: return
        if (owner.typedReported) return
        owner.typedReported = true
        typedResult(if (accepted && owner.authority.reliable) VoiceTextResult.Accepted(id)
            else VoiceTextResult.Failed(id, VoiceTextProblem.UNCERTAIN))
    }

    fun close() {
        if (closed) return
        closed = true
        pending?.let { typedResult(VoiceTextResult.Failed(it.id, VoiceTextProblem.FAILED)) }
        pending = null
        requests.values.forEach { if (it.phase != Phase.FINISHED) finish(it, false) }
        fragments.clear()
        consumedFragments.clear()
    }

    private fun checkedId(value: String): String {
        if (value.isBlank() || value.length > 256 || value.any(Char::isISOControl)) protocol()
        return value
    }
    private fun JsonObject.id(key: String) = checkedId(string(key) ?: protocol())
    private fun JsonObject.string(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun protocol(): Nothing = throw VoiceFailure(VoiceFailure.Reason.PROTOCOL)

    companion object { private const val MAX_DISPLAY_ANSWER = 64 * 1024 }
}
