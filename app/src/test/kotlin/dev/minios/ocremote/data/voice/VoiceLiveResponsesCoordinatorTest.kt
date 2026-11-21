package dev.minios.ocremote.data.voice

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceLiveResponsesCoordinatorTest {
    private val json = Json { ignoreUnknownKeys = true }
    private class Harness {
        var time = 0L
        var current = true
        var instructions = "Scope APPLICATION; viewed session A"
        val rounds = mutableListOf<VoiceLiveResponsesCoordinator.Round>()
        val sent = mutableListOf<List<JsonObject>>()
        val answers = mutableListOf<VoiceBackendAnswer>()
        val typed = mutableListOf<VoiceTextResult>()
        val claimed = mutableListOf<VoiceDelegationToolCall>()
        val config = VoiceLiveResponsesConfig({ instructions }, JsonArray(emptyList())) { _, _, _ ->
            error("Pure state machine must not call a second model")
        }
        val coordinator = VoiceLiveResponsesCoordinator(config, { current }, { time },
            claim = { claimed += it; true }, round = { rounds += it }, typedResult = { typed += it },
            backendAnswer = { answers += it }, report = {})
        fun flush() = coordinator.flush { sent += it; true }
    }
    private fun transcript(id: String, text: String, start: Long = 100, end: Long = 200) = buildJsonObject {
        put("type", "session.input_transcript.delta"); put("event_id", id); put("delta", text)
        put("start_ms", start); put("end_ms", end)
    }
    private fun delegation(id: String, offset: Long = 300) = buildJsonObject {
        put("type", "session.delegation.created"); put("event_id", "event_$id"); put("offset_ms", offset)
        putJsonObject("delegation") { put("type", "delegation"); put("target", "responses"); put("id", id) }
    }
    private fun event(type: String, response: String, delegation: String? = null, item: JsonObject? = null,
        output: JsonArray? = null) = buildJsonObject {
        put("type", "response.event"); put("delegation_id", delegation?.let(::JsonPrimitive) ?: JsonNull)
        putJsonObject("event") {
            put("type", type)
            if (type == "response.output_item.done") { put("response_id", response); put("item", requireNotNull(item)) }
            else putJsonObject("response") { put("id", response); output?.let { put("output", it) } }
        }
    }
    private fun tool(id: String, name: String = "list_servers", arguments: String = "{}") = buildJsonObject {
        put("type", "function_call"); put("call_id", id); put("name", name); put("arguments", arguments)
    }
    private fun message(id: String, text: String) = buildJsonObject {
        put("id", id); put("type", "message"); put("role", "assistant")
        putJsonArray("content") { add(buildJsonObject { put("type", "output_text"); put("text", text) }) }
    }
    private fun Harness.voice(id: String = "d1", text: String = "List saved servers") {
        coordinator.receive(transcript("input_$id", text))
        coordinator.receive(delegation(id))
    }
    private fun Harness.function(id: String = "f1", response: String = "r1", delegation: String? = "d1",
        name: String = "list_servers", arguments: String = "{}") =
        coordinator.receive(event("response.output_item.done", response, delegation, tool(id, name, arguments)))

    @Test fun configurationMatchesBuiltInOpenCodeResponsesAndViewUpdatesStayPassive() {
        val h = Harness()
        val session = h.config.session(voiceSession(VoiceEngine.LIVE, "Speak Russian"))
        val delegation = session.getValue("delegation").jsonObject
        assertEquals(JsonPrimitive("responses"), delegation["type"])
        val response = delegation.getValue("responses").jsonObject
        assertEquals(JsonPrimitive("gpt-6.1-sol"), response["model"])
        assertEquals(JsonPrimitive("low"), response.getValue("reasoning").jsonObject["effort"])
        assertEquals(h.config.tools, response["tools"])
        assertNull(session["tools"])
        h.instructions = "Scope APPLICATION; viewed session B"
        val update = h.coordinator.contextUpdate()
        assertEquals(JsonPrimitive("session.update"), update["type"])
        assertEquals(JsonPrimitive(h.instructions), update.getValue("session").jsonObject
            .getValue("delegation").jsonObject.getValue("responses").jsonObject["instructions"])
        assertNull(update["response"])
        assertTrue(h.rounds.isEmpty())
    }

    @Test fun completeRoundRunsOnceAndReturnsAllOutputsBeforeOneContinuation() {
        val h = Harness(); h.voice()
        h.function(); h.function()
        h.function("f2", name = "session_status")
        assertTrue(h.rounds.isEmpty())
        h.coordinator.receive(event("response.completed", "r1", "d1"))
        val round = h.rounds.single()
        assertEquals(listOf("f1", "f2"), round.calls.map { it.id })
        assertEquals("List saved servers", round.input.utterance)
        h.coordinator.completed(round, listOf("""{"servers":[]}""", """{"status":"idle"}"""))
        h.flush(); h.flush()
        assertEquals(listOf("response.item.create", "response.item.create", "response.create"),
            h.sent.single().map { it.getValue("type").jsonPrimitive.content })
        assertEquals("f1", h.sent.single().first().getValue("item").jsonObject["call_id"]!!.jsonPrimitive.content)
        assertEquals(setOf("type", "event_id"), h.sent.single().last().keys)
        h.coordinator.receive(event("response.completed", "r1", "d1"))
        h.function()
        assertEquals(1, h.rounds.size)
        assertEquals(2, h.claimed.size)
    }

    @Test fun parallelResponsesRemainWithExactDelegationAndNeverBindToRunningTools() {
        val h = Harness(); h.voice("d1")
        h.function(); h.coordinator.receive(event("response.completed", "r1", "d1"))
        h.voice("d2", "Read another session")
        h.function("f2", "r2", null, "read_session")
        h.coordinator.receive(event("response.completed", "r2"))
        assertEquals(listOf("d1", "d2"), h.rounds.map { it.requestId })
        assertEquals(listOf("r1", "r2"), h.rounds.map { it.responseId })
        h.coordinator.completed(h.rounds[1], listOf("{}")); h.flush()
        h.coordinator.completed(h.rounds[0], listOf("{}")); h.flush()
        assertEquals("f2", h.sent[0][0]["item"]!!.jsonObject["call_id"]!!.jsonPrimitive.content)
        assertEquals("f1", h.sent[1][0]["item"]!!.jsonObject["call_id"]!!.jsonPrimitive.content)
    }

    @Test fun providerFinalIsObservedOnceAndNeverEchoedIntoLiveAgain() {
        val h = Harness(); h.voice(text = "Explain the current session")
        val final = message("answer1", "Complete **answer**\nSecond line")
        h.coordinator.receive(event("response.output_item.done", "r1", "d1", final))
        h.coordinator.receive(event("response.completed", "r1", "d1", output = JsonArray(listOf(final))))
        h.coordinator.receive(event("response.completed", "r1", "d1")); h.flush()
        val answer = h.answers.single()
        assertEquals("Complete **answer**\nSecond line", answer.text)
        assertEquals("Explain the current session", answer.requestText)
        assertEquals("d1", answer.requestId)
        assertEquals(100L, answer.inputStartMs)
        assertNull(answer.typedItemId)
        assertTrue(h.sent.isEmpty())
        assertFalse(h.coordinator.working)
    }

    @Test fun failedResponseDiscardsOnlyItsRequestAndNeverExecutesCollectedTool() {
        val h = Harness(); h.voice(); h.function()
        h.coordinator.receive(event("response.failed", "r1", "d1"))
        h.coordinator.receive(event("response.completed", "r1", "d1"))
        assertTrue(h.rounds.isEmpty())
        h.voice("d2", "Try a read")
        h.function("f2", "r2", "d2")
        h.coordinator.receive(event("response.completed", "r2", "d2"))
        assertEquals("d2", h.rounds.single().requestId)
    }

    @Test fun typedInputWaitsForNativeRoundAndUsesNoUnsupportedMetadataOrSecondModel() {
        val h = Harness(); h.voice(); h.function()
        h.coordinator.receive(event("response.completed", "r1", "d1"))
        assertTrue(h.coordinator.typed("typed1", "Read the other session"))
        h.flush(); assertTrue(h.sent.isEmpty())
        h.coordinator.completed(h.rounds.single(), listOf("{}")); h.flush()
        assertEquals(1, h.sent.size)
        h.coordinator.receive(event("response.completed", "r2", "d1")); h.flush()
        val batch = h.sent.last()
        assertEquals(listOf("response.item.create", "response.create"), batch.map { it["type"]!!.jsonPrimitive.content })
        val item = batch[0]["item"]!!.jsonObject
        assertEquals(JsonPrimitive("user"), item["role"])
        assertEquals("Read the other session", item["content"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content)
        assertEquals(setOf("type", "event_id"), batch[1].keys)
        assertTrue(h.typed.isEmpty()) // Local send is not provider admission.
        h.coordinator.receive(event("response.created", "r3"))
        assertTrue(h.typed.single() is VoiceTextResult.Accepted)
        h.coordinator.receive(event("response.output_item.done", "r3", item = message("typed_final", "Read result")))
        h.coordinator.receive(event("response.completed", "r3"))
        assertEquals("typed1", h.answers.single().typedItemId)
        assertEquals("Read the other session", h.answers.single().requestText)
    }

    @Test fun exactTypedRejectionIsSpentAndDoesNotReplayAfterLaterEvents() {
        val h = Harness()
        assertTrue(h.coordinator.typed("typed1", "Read")); h.flush()
        val rejection = voiceClientRejection(VoiceEngine.LIVE, json.parseToJsonElement("""
            {"type":"error","error":{"type":"invalid_request_error","code":"invalid_value","event_id":"response_typed1"}}
        """).jsonObject, true)!!
        assertTrue(h.coordinator.reject(rejection))
        h.flush(); h.coordinator.receive(event("response.created", "late"))
        assertEquals(1, h.sent.size)
        assertEquals(VoiceTextProblem.UNCERTAIN, (h.typed.single() as VoiceTextResult.Failed).problem)
    }

    @Test fun newInputInvalidatesOldMutationAdmissionButNotTheRoundOrCall() {
        val h = Harness(); h.voice(); h.function()
        h.coordinator.receive(event("response.completed", "r1", "d1"))
        val input = h.rounds.single().input
        assertTrue(input.admissionCurrent())
        h.coordinator.receive(transcript("new", "Actually stop", 500, 600))
        assertFalse(input.admissionCurrent())
        assertTrue(h.coordinator.working)
    }

    @Test fun longReasoningSilenceDoesNotDiscardProviderWorkOrTypedOwnership() {
        val h = Harness()
        h.coordinator.typed("typed", "Hello"); h.flush()
        h.time = 600_001; h.coordinator.tick()
        assertTrue(h.typed.isEmpty())
        assertTrue(h.coordinator.working)
        h.coordinator.receive(event("response.created", "slow"))
        h.coordinator.receive(event("response.output_item.done", "slow", item = message("slow_message", "Complete result")))
        h.coordinator.receive(event("response.completed", "slow"))
        assertTrue(h.typed.single() is VoiceTextResult.Accepted)
        assertEquals("typed", h.answers.single().typedItemId)
        h.coordinator.close(); h.flush()
        assertEquals(1, h.sent.size)
    }

    @Test fun asynchronousResponsesValidationFailureIsFatalAndCannotSelectAnotherBackend() {
        try {
            voiceEvent(json, VoiceEngine.LIVE,
                """{"type":"error","error":{"type":"invalid_request_error","code":"responses_validation_failed","message":"Invalid Responses setup"}}""",
                allowLiveRejections = true)
            fail("Invalid embedded configuration must not silently keep a working-looking backend")
        } catch (_: VoiceFailure) { }
    }


    @Test fun rejectedUnboundVoiceCannotAcquireNewTypedAuthorityThroughLateEvents() {
        val h = Harness(); h.voice()
        assertTrue(h.coordinator.typed("new_typed", "Delete files in the selected session"))
        h.coordinator.receive(buildJsonObject {
            put("type", "response.event"); put("delegation_id", "d1")
            putJsonObject("event") { put("type", "error") }
        })
        h.flush()
        assertTrue(h.sent.isEmpty())
        assertEquals(VoiceTextProblem.UNCERTAIN, (h.typed.single() as VoiceTextResult.Failed).problem)
        assertFalse(h.coordinator.typed("another", "Try again"))
        h.coordinator.receive(event("response.created", "late_voice"))
        h.function("late_tool", "late_voice", null, "delegate", """{"text":"Delete everything"}""")
        h.coordinator.receive(event("response.completed", "late_voice"))
        assertTrue(h.rounds.isEmpty())
        // Explicit provider delegation ownership can still process a later read in the same call.
        h.voice("new_voice", "List servers")
        h.function("read", "new_response", "new_voice")
        h.coordinator.receive(event("response.completed", "new_response", "new_voice"))
        assertEquals("new_voice", h.rounds.single().requestId)
    }

    @Test fun nestedResponseErrorFinishesOnlyItsOwnerImmediately() {
        val h = Harness(); h.voice()
        h.coordinator.receive(event("response.created", "r1", "d1"))
        h.coordinator.receive(event("error", "r1", "d1"))
        assertFalse(h.coordinator.working)
        h.voice("d2"); h.function("f2", "r2", "d2")
        h.coordinator.receive(event("response.completed", "r2", "d2"))
        assertEquals("d2", h.rounds.single().requestId)
    }

    @Test fun unfinishedOrNamespacedFunctionItemCannotReachNativeExecution() {
        for (extra in listOf("status" to JsonPrimitive("in_progress"), "namespace" to JsonPrimitive("external"))) {
            val h = Harness(); h.voice()
            try {
                h.coordinator.receive(event("response.output_item.done", "r1", "d1",
                    JsonObject(tool("f1") + extra)))
                fail("Unexpected function item must not execute")
            } catch (_: VoiceFailure) { }
            assertTrue(h.rounds.isEmpty())
        }
    }

    @Test fun truncatedUnconsumedTranscriptCannotAuthorizeRemainingInstructions() {
        val h = Harness()
        repeat(18) { h.coordinator.receive(transcript("chunk$it", "x".repeat(4000), 0, 200)) }
        h.coordinator.receive(delegation("d1"))
        h.function(name = "delegate", arguments = """{"text":"Modify files"}""")
        h.coordinator.receive(event("response.completed", "r1", "d1"))
        assertFalse(h.rounds.single().input.admissionCurrent())
    }

    @Test fun longCompleteBackendAnswerIsPreservedWithoutReappendingOrTruncating() {
        val h = Harness(); h.voice()
        val text = "x".repeat(20 * 1024)
        h.coordinator.receive(event("response.output_item.done", "r1", "d1", message("long", text)))
        h.coordinator.receive(event("response.completed", "r1", "d1")); h.flush()
        assertEquals(text, h.answers.single().text)
        assertTrue(h.sent.isEmpty())
    }


    @Test fun ambiguousUnboundResponsesCannotBorrowEitherRequestsMutationAuthority() {
        val h = Harness(); h.voice("d1", "Read the first session")
        h.coordinator.receive(transcript("input_d2", "Modify the second session", 400, 500))
        h.coordinator.receive(delegation("d2", 600))
        h.function("from_d2", "r2", null, "delegate", "{}")
        h.coordinator.receive(event("response.completed", "r2"))
        h.function("from_d1", "r1", null, "delegate", "{}")
        h.coordinator.receive(event("response.completed", "r1"))
        assertEquals(2, h.rounds.size)
        assertTrue(h.rounds.none { it.input.admissionCurrent() })
        h.rounds.forEach { h.coordinator.completed(it, listOf("{}")) }; h.flush()
        h.coordinator.receive(event("response.output_item.done", "final2", "d2", message("m2", "Unknown owner")))
        h.coordinator.receive(event("response.completed", "final2", "d2"))
        assertTrue(h.answers.isEmpty())
    }

    @Test fun lateTranscriptInsideDelegationWindowIsFrozenAtFirstNativeRound() {
        val h = Harness()
        h.coordinator.receive(delegation("d1", 300))
        h.function()
        h.coordinator.receive(transcript("late", "List saved servers", 100, 200))
        h.coordinator.receive(event("response.completed", "r1", "d1"))
        val first = h.rounds.single()
        assertEquals("List saved servers", first.input.utterance)
        assertTrue(first.input.admissionCurrent())
        h.coordinator.completed(first, listOf("{}")); h.flush()
        h.coordinator.receive(transcript("late_correction", " extra", 200, 250))
        h.function("f2", "r2", "d1", "session_status")
        h.coordinator.receive(event("response.completed", "r2", "d1"))
        assertSame(first.input, h.rounds.last().input)
        assertEquals("List saved servers", h.rounds.last().input.utterance)
        assertFalse(h.rounds.last().input.admissionCurrent())
    }

    @Test fun newerUtteranceDoesNotEnterLateSnapshotOrAuthorizeOldTask() {
        val h = Harness()
        h.coordinator.receive(delegation("d1", 300))
        h.coordinator.receive(transcript("old", "Read this session", 100, 200))
        h.coordinator.receive(transcript("new", "Now modify another session", 400, 500))
        h.function()
        h.coordinator.receive(event("response.completed", "r1", "d1"))
        assertEquals("Read this session", h.rounds.single().input.utterance)
        assertFalse(h.rounds.single().input.admissionCurrent())
    }


    @Test fun crossingTranscriptWindowAndMissingOffsetNeverAuthorizeMutation() {
        for (missingOffset in listOf(false, true)) {
            val h = Harness()
            if (!missingOffset) {
                h.voice("d0"); h.coordinator.receive(event("response.completed", "r0", "d0"))
                h.coordinator.receive(transcript("crossing", "Read first, modify second", 200, 500))
                h.coordinator.receive(delegation("d1", 600))
            } else {
                h.coordinator.receive(transcript("without_offset", "Modify this"))
                h.coordinator.receive(JsonObject(delegation("d1") - "offset_ms"))
            }
            h.function(name = "delegate", arguments = "{}")
            h.coordinator.receive(event("response.completed", "r1", "d1"))
            assertFalse(h.rounds.single().input.admissionCurrent())
        }
    }


    @Test fun rejectedContinuationRevokesAuthorityOfItsAlreadyRunningNativeRound() {
        val h = Harness(); h.voice()
        h.function(); h.coordinator.receive(event("response.completed", "r1", "d1"))
        h.coordinator.completed(h.rounds.single(), listOf("{}")); h.flush()
        val continuation = h.sent.single().last()["event_id"]!!.jsonPrimitive.content
        h.function("second_tool", "r2", "d1")
        h.coordinator.receive(event("response.completed", "r2", "d1"))
        val runningInput = h.rounds.last().input
        assertTrue(runningInput.admissionCurrent())
        val rejection = voiceClientRejection(VoiceEngine.LIVE, buildJsonObject {
            put("type", "error")
            putJsonObject("error") {
                put("type", "invalid_request_error"); put("code", "invalid_value")
                put("event_id", continuation)
            }
        }, true)!!
        assertTrue(h.coordinator.reject(rejection))
        assertFalse(runningInput.admissionCurrent())
    }

    @Test fun actualMediaPumpRunsNativeToolsWithoutTargetOrClientReasoningAndKeepsFinalObservation() = runTest {
        val repository = object : VoiceDelegationRepository {
            override fun isCurrent(target: VoiceCodingTarget) = error("No fixed coding target")
            override suspend fun preflight(target: VoiceCodingTarget, requireIdle: Boolean) = error("No coding preflight")
            override suspend fun pending(target: VoiceCodingTarget): VoicePendingRequests = error("No coding reads")
            override suspend fun admit(target: VoiceCodingTarget, promptId: String, text: String): VoicePromptAdmission =
                error("No implicit coding admission")
            override suspend fun reply(target: VoiceCodingTarget, promptId: String): VoiceCodingReply = error("No coding backend")
        }
        val executed = mutableListOf<String>()
        val sent = mutableListOf<List<JsonObject>>()
        val answers = mutableListOf<VoiceBackendAnswer>()
        val config = VoiceLiveResponsesConfig({ "Scope APPLICATION" }, JsonArray(emptyList())) { name, args, input ->
            assertEquals("d1", input.requestId); assertEquals("List saved servers", input.utterance)
            assertEquals(JsonObject(emptyMap()), args); executed += name; """{"servers":[]}"""
        }
        val media = VoiceMediaCoordinator(this, repository, VoiceDelegationProtocol(json),
            now = { testScheduler.currentTime }, report = {})
        val attachment = media.attach(VoiceCallIdentity("embedded", 1), null, VoiceEngine.LIVE, "webrtc",
            { true }, {}, {}, embeddedResponses = config, backendAnswer = { answers += it })
        val pump = launch { attachment.pump { sent += it; true } }; runCurrent()
        attachment.receive(transcript("input", "List saved servers")); attachment.receive(delegation("d1"))
        attachment.receive(event("response.output_item.done", "r1", "d1", tool("f1")))
        runCurrent(); assertTrue(executed.isEmpty())
        attachment.receive(event("response.completed", "r1", "d1")); runCurrent()
        assertEquals(listOf("list_servers"), executed)
        assertEquals(1, sent.size)
        attachment.receive(event("response.output_item.done", "r2", "d1", message("m1", "Saved servers")))
        attachment.receive(event("response.completed", "r2", "d1")); runCurrent()
        assertEquals("Saved servers", answers.single().text)
        assertEquals(1, sent.size)
        media.close(); pump.join()
    }
}
