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
    private class Authority {
        @Volatile var reliable = true
        @Volatile var correlated = true
    }
    private class Request(val id: String, var input: VoiceReasoningInput, val started: Long,
        val authority: Authority, val typedId: String? = null, val audioRevision: Long? = null,
        val snapshot: (() -> VoiceReasoningInput)? = null,
        val windowStart: Long = -1L, val windowEnd: Long? = null) {
        val delegations = linkedSetOf<String>()
        var create: Create? = null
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
    private class Create(val owner: Request, val typedEventId: String?) {
        var responseId: String? = null
        var retired = false
    }
    private class Correlation(val owner: Request, val mode: VoiceResponsesCorrelation,
        val create: Create? = null, val confirmed: Boolean = false)
    private val requests = linkedMapOf<String, Request>()
    private val delegationOwners = linkedMapOf<String, Request>()
    private val responseOwners = linkedMapOf<String, Request>()
    private val finishedResponses = linkedSetOf<String>()
    private val knownCalls = linkedMapOf<String, VoiceDelegationToolCall>()
    private val clientEvents = linkedMapOf<String, Create>()
    private val fragments = linkedMapOf<String, VoiceLiveClientProtocol.Event.Transcript>()
    private var consumedFragments = linkedSetOf<String>()
    private var transcriptChars = 0
    @Volatile private var epoch = 0L
    @Volatile private var typedEpoch = 0L
    @Volatile private var latestUserEnd = 0L
    private var audioRevision = 0L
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
        val decoded = VoiceLiveClientProtocol().decode(root, allowUnidentifiedTranscript = true)
            as? VoiceLiveClientProtocol.Event.Transcript ?: return
        val previous = fragments[decoded.id]
        if (previous != null) {
            if (previous.text != decoded.text || previous.user != decoded.user ||
                previous.start != decoded.start || previous.end != decoded.end) protocol()
            return
        }
        if (decoded.user) {
            epoch++; audioRevision++; latestUserEnd = maxOf(latestUserEnd, decoded.end)
            // Transcript delivery is asynchronous. Silence at the time of a typed send does
            // not establish that a later unmarked delegation came from that text.
            requests.values.filter { it.typedId != null && !it.authority.correlated &&
                it.phase != Phase.FINISHED }.forEach(::ambiguous)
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

    private fun knownCorrelation(root: JsonObject, delegation: String?, response: String?): Correlation? {
        val clientId = root.string("client_event_id")
        val create = clientId?.let(clientEvents::get)
        val fromResponse = response?.let(responseOwners::get)
        val fromDelegation = delegation?.let(delegationOwners::get)
        val owners = listOfNotNull(create?.owner, fromResponse, fromDelegation).distinct()
        if (owners.size > 1) {
            owners.forEach(::ambiguous)
            protocol()
        }
        if (create != null) {
            if (response != null && create.responseId?.let { it != response } == true) protocol()
            val confirmed = clientId == create.typedEventId && !create.retired && !create.owner.authority.correlated
            if (confirmed) create.owner.authority.correlated = true
            return Correlation(create.owner, VoiceResponsesCorrelation.EXACT_CLIENT, create, confirmed)
        }
        if (fromResponse != null) return Correlation(fromResponse, VoiceResponsesCorrelation.EXACT_RESPONSE)
        return fromDelegation?.let { Correlation(it, VoiceResponsesCorrelation.DELEGATION) }
    }

    private fun inferTyped(root: JsonObject, delegation: String?): Correlation? {
        if (unattributedQuarantined || root.string("client_event_id") != null) return null
        val owner = requests.values.filter { it.phase != Phase.FINISHED }.singleOrNull() ?: return null
        if (owner.typedId == null || owner.phase != Phase.RESPONDING ||
            owner.create?.retired != false || owner.audioRevision != audioRevision ||
            !owner.authority.reliable || delegation != null && owner.delegations.isNotEmpty()) return null
        // This serialized inference preserves reads and presentation only. Mutation admission
        // requires the initial typed command's client_event_id, never a later tool continuation.
        return Correlation(owner, VoiceResponsesCorrelation.SERIAL_INFERENCE)
    }

    private fun bind(match: Correlation, delegation: String?, response: String?): Boolean {
        val owner = match.owner
        var newDelegation = false
        if (delegation != null) {
            val previous = delegationOwners[delegation]
            if (previous != null && previous !== owner) protocol()
            if (previous == null) {
                if (delegationOwners.size >= 256) protocol()
                delegationOwners[delegation] = owner
                owner.delegations += delegation
                newDelegation = true
            }
        }
        if (newDelegation || match.confirmed) VoiceRouteTrace.record(
            VoiceRouteStage.RESPONSES_BOUND, VoiceRouteOutcome.ACCEPTED,
            request = owner.id, delegation = delegation, response = response, correlation = match.mode)
        if (response != null) {
            val previous = responseOwners[response]
            if (previous != null && previous !== owner) protocol()
            responseOwners[response] = owner
        }
        if (owner.phase == Phase.FINISHED || match.create?.retired == true) {
            response?.let(finishedResponses::add)
            return false
        }
        if (response != null && response in finishedResponses) return false
        if (owner.phase != Phase.RESPONDING) return false
        if (response != null) {
            if (owner.responseId?.let { it != response } == true) protocol()
            owner.responseId = response
            owner.create?.let {
                if (it.responseId?.let { previous -> previous != response } == true) protocol()
                it.responseId = response
            }
        }
        return true
    }

    private fun ambiguous(owner: Request) {
        if (owner.phase == Phase.FINISHED) return
        if (owner.authority.reliable) VoiceRouteTrace.record(
            VoiceRouteStage.RESPONSES_BOUND, VoiceRouteOutcome.REJECTED,
            request = owner.id, response = owner.responseId, correlation = VoiceResponsesCorrelation.AMBIGUOUS)
        owner.authority.reliable = false
        if (owner.typedId != null && owner.responseId == null && owner.delegations.isEmpty()) finish(owner, false)
        else reportTyped(owner, accepted = false)
    }

    private fun delegation(root: JsonObject) {
        val value = root["delegation"] as? JsonObject ?: protocol()
        if (value.string("target") != "responses") throw VoiceFailure(VoiceFailure.Reason.UNSUPPORTED)
        val id = value.id("id")
        val responseId = value.string("response_id")?.let(::checkedId)
        val offsetValue = root["offset_ms"]
        val offset = offsetValue?.let {
            (it as? JsonPrimitive)?.takeUnless { value -> value.isString }?.longOrNull
                ?.takeIf { value -> value >= 0 } ?: protocol()
        }
        val match = knownCorrelation(root, id, responseId) ?: inferTyped(root, id)
        if (match != null) {
            if (offset != null) lastDelegationOffset = maxOf(lastDelegationOffset, offset)
            bind(match, id, responseId)
            return
        }
        val competing = requests.values.filter { it.typedId != null && !it.authority.correlated &&
            it.phase != Phase.FINISHED }
        competing.forEach(::ambiguous)
        if (id in requests || requests.size >= 128) protocol()
        val lowerBoundary = lastDelegationOffset
        if (offset != null) lastDelegationOffset = maxOf(lastDelegationOffset, offset)
        val capturedTypedEpoch = typedEpoch
        val inputBoundary = offset ?: latestUserEnd
        val completeContext = !lostUserContext && !unattributedQuarantined && offset != null && competing.isEmpty()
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
        val owner = Request(id, snapshot(), now(), authority, snapshot = ::snapshot,
            windowStart = lowerBoundary, windowEnd = offset)
        requests[id] = owner
        bind(Correlation(owner, VoiceResponsesCorrelation.DELEGATION), id, responseId)
    }

    private fun response(root: JsonObject) {
        val event = root["event"] as? JsonObject ?: protocol()
        val type = event.string("type") ?: return
        val response = event["response"] as? JsonObject
        val id = event.string("response_id") ?: response?.string("id")
        if (id != null) {
            checkedId(id)
            if (response?.string("id")?.let { it != id } == true) protocol()
        }
        val delegation = root.string("delegation_id")?.let(::checkedId)
        var match = knownCorrelation(root, delegation, id) ?: inferTyped(root, delegation)
        if (match == null) {
            val waiting = requests.values.filter { it.phase == Phase.RESPONDING }
            if (delegation != null || root.string("client_event_id") != null) {
                waiting.filter { it.typedId != null && !it.authority.correlated }.forEach(::ambiguous)
                return
            }
            if (id != null && id in finishedResponses) return
            val candidates = if (id == null) waiting else waiting.filter { it.responseId == null }
            // FIFO can keep a provider conversation moving, but cannot authorize actions
            // under either of several possible user requests.
            if (candidates.size > 1) candidates.forEach(::ambiguous)
            if (unattributedQuarantined) return
            val candidate = candidates.firstOrNull { it.phase == Phase.RESPONDING } ?: return
            match = Correlation(candidate, VoiceResponsesCorrelation.SERIAL_INFERENCE)
        }
        val matched = match ?: return
        if (!bind(matched, delegation, id)) return
        val owner = matched.owner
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
                owner.create?.retired = true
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
            rememberCreate(owner, events)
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
        val authority = Authority().also { it.correlated = false }
        val input = VoiceReasoningInput(text.text, emptyList(), fragments.values.toList(),
            typed = true, requestId = text.id,
            admissionCurrent = { !closed && current() && authority.reliable &&
                authority.correlated && epoch == text.epoch })
        val owner = Request(text.id, input, now(), authority, typedId = text.id, audioRevision = audioRevision)
        requests[text.id] = owner
        val events = listOf(buildJsonObject {
            put("type", "response.item.create"); put("event_id", "item_${text.id}")
            putJsonObject("item") {
                put("type", "message"); put("role", "user")
                putJsonArray("content") { add(buildJsonObject { put("type", "input_text"); put("text", text.text) }) }
            }
        }, buildJsonObject { put("type", "response.create"); put("event_id", "response_${text.id}") })
        rememberCreate(owner, events, initialTyped = true)
        if (!send(events)) {
            finish(owner, false)
            throw VoiceFailure(VoiceFailure.Reason.CONNECTION)
        }
        VoiceRouteTrace.record(VoiceRouteStage.TYPED_SENT, VoiceRouteOutcome.STARTED, request = owner.id)
    }

    private fun rememberCreate(owner: Request, events: List<JsonObject>, initialTyped: Boolean = false) {
        val create = Create(owner, events.last().id("event_id").takeIf { initialTyped })
        owner.create = create
        events.forEach { clientEvents[it.id("event_id")] = create }
    }

    fun reject(rejection: VoiceClientRejection): Boolean {
        val create = rejection.requestId?.let(clientEvents::get)
        val owner = create?.owner
        // A rejection for a superseded create cannot revoke a later tool round. The current
        // create still owns its RUNNING native work after its response completed.
        if (owner != null && create === owner.create && owner.phase != Phase.FINISHED) {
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
        if (owner.phase == Phase.FINISHED) return
        owner.create?.retired = true
        if (!answered) owner.authority.reliable = false
        if (!answered && owner.phase == Phase.RESPONDING && owner.responseId == null)
            unattributedQuarantined = true
        owner.responseId?.let(finishedResponses::add)
        owner.phase = Phase.FINISHED
        owner.output = null
        owner.calls.clear()
        owner.messages.clear()
        VoiceRouteTrace.record(VoiceRouteStage.TURN_FINISHED,
            if (answered) VoiceRouteOutcome.COMPLETED else VoiceRouteOutcome.FAILED,
            request = owner.id, response = owner.responseId)
        if (!answered) reportTyped(owner, accepted = false)
    }

    private fun reportTyped(owner: Request, accepted: Boolean) {
        val id = owner.typedId ?: return
        if (owner.typedReported) return
        owner.typedReported = true
        VoiceRouteTrace.record(VoiceRouteStage.TYPED_RESULT,
            if (accepted && owner.authority.reliable) VoiceRouteOutcome.ACCEPTED else VoiceRouteOutcome.FAILED,
            request = owner.id, response = owner.responseId)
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
