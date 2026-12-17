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
    private fun delegation(id: String, offset: Long = 300, response: String? = null,
        client: String? = null) = buildJsonObject {
        put("type", "session.delegation.created"); put("event_id", "event_$id"); put("offset_ms", offset)
        client?.let { put("client_event_id", it) }
        putJsonObject("delegation") {
            put("type", "delegation"); put("target", "responses"); put("id", id)
            response?.let { put("response_id", it) }
        }
    }
    private fun event(type: String, response: String, delegation: String? = null, item: JsonObject? = null,
        output: JsonArray? = null, client: String? = null) = buildJsonObject {
        put("type", "response.event"); put("delegation_id", delegation?.let(::JsonPrimitive) ?: JsonNull)
        client?.let { put("client_event_id", it) }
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

    @Test fun typedProviderDelegationKeepsExactOwnerAcrossToolRoundsAndNextSubmission() {
        val h = Harness()
        val text = "Покажи три последние сессии Local OpenCode.\nСохрани точный текст запроса."
        assertTrue(h.coordinator.typed("typed1", text)); h.flush()
        assertTrue(h.typed.isEmpty()) // Sending is not provider acceptance.
        h.coordinator.receive(delegation("provider1"))
        h.function("servers", "r1", "provider1", "list_servers")
        h.coordinator.receive(event("response.completed", "r1", "provider1"))
        val first = h.rounds.single()
        assertEquals("typed1", first.requestId)
        assertEquals("typed1", first.input.requestId)
        assertEquals(text, first.input.utterance)
        assertTrue(first.input.typed)
        h.coordinator.completed(first, listOf("""{"servers":[{"id":"local"}]}""")); h.flush()

        h.function("sessions", "r2", "provider1", "list_sessions", """{"server_id":"local"}""")
        h.coordinator.receive(event("response.completed", "r2", "provider1"))
        val second = h.rounds.last()
        assertEquals("typed1", second.requestId)
        assertSame(first.input, second.input)
        h.coordinator.completed(second, listOf("""{"sessions":["One","Two","Three"]}""")); h.flush()
        val final = message("answer1", "One\nTwo\nThree")
        h.coordinator.receive(event("response.output_item.done", "r3", "provider1", final))
        h.coordinator.receive(event("response.completed", "r3", "provider1", output = JsonArray(listOf(final))))
        h.coordinator.receive(event("response.completed", "r3", "provider1")); h.flush()
        val answer = h.answers.single()
        assertEquals("typed1", answer.requestId)
        assertEquals("typed1", answer.typedItemId)
        assertEquals(text, answer.requestText)
        assertEquals("One\nTwo\nThree", answer.text)
        assertEquals("typed1", (h.typed.single() as VoiceTextResult.Accepted).id)
        assertFalse(h.coordinator.working)
        assertEquals(3, h.sent.size)
        assertTrue(h.sent.all { batch -> batch.count { it["type"] == JsonPrimitive("response.create") } == 1 })

        assertTrue(h.coordinator.typed("typed2", "Теперь прочитай первую")); h.flush()
        h.coordinator.receive(delegation("provider2", 600))
        h.coordinator.receive(event("response.output_item.done", "r4", "provider2", message("answer2", "First session")))
        h.coordinator.receive(event("response.completed", "r4", "provider2")); h.flush()
        assertEquals(listOf("typed1", "typed2"), h.answers.map { it.typedItemId })
        assertEquals("Теперь прочитай первую", h.answers.last().requestText)
        assertEquals(listOf("typed1", "typed2"), h.typed.map { it.id })
        assertTrue(h.typed.all { it is VoiceTextResult.Accepted })
        assertFalse(h.coordinator.working)
        assertEquals(4, h.sent.size)
    }

    @Test fun initialClientMarkerOnEitherEnvelopeAuthorizesOnlyItsTypedOwner() {
        for (onDelegation in listOf(true, false)) {
            val h = Harness()
            h.coordinator.typed("typed", "Rename the selected session"); h.flush()
            h.coordinator.receive(delegation("provider", response = "r1",
                client = "response_typed".takeIf { onDelegation }))
            h.coordinator.receive(event("response.created", "r1", "provider",
                client = "response_typed".takeUnless { onDelegation }))
            h.function("rename", "r1", "provider", "rename_session")
            h.coordinator.receive(event("response.completed", "r1", "provider"))
            val first = h.rounds.single()
            assertEquals("typed", first.requestId)
            assertEquals("Rename the selected session", first.input.utterance)
            assertTrue(first.input.typed)
            assertTrue(first.input.admissionCurrent())
            h.coordinator.completed(first, listOf("{}")); h.flush()
            val continuation = h.sent.last().last()["event_id"]!!.jsonPrimitive.content
            h.coordinator.receive(delegation("provider_next", response = "r2", client = continuation))
            h.function("read", "r2", "provider_next", "read_session")
            h.coordinator.receive(event("response.completed", "r2", "provider_next"))
            assertSame(first.input, h.rounds.last().input)
            assertTrue(h.rounds.last().input.admissionCurrent())
            h.coordinator.receive(transcript("later_audio", "Stop now", 400, 500))
            assertFalse(first.input.admissionCurrent())
        }
    }

    @Test fun inferredTypedOwnershipNeverGainsMutationAuthorityFromToolContinuation() {
        val h = Harness()
        h.coordinator.typed("typed", "Modify the selected session"); h.flush()
        h.coordinator.receive(delegation("provider", response = "r1"))
        h.function("first", "r1", "provider", "delegate")
        h.coordinator.receive(event("response.completed", "r1", "provider"))
        val first = h.rounds.single()
        assertEquals("typed", first.requestId)
        assertFalse(first.input.admissionCurrent())
        h.coordinator.completed(first, listOf("{}")); h.flush()
        val continuation = h.sent.last().last()["event_id"]!!.jsonPrimitive.content
        h.coordinator.receive(delegation("provider_next", response = "r2", client = continuation))
        h.function("second", "r2", "provider_next", "delegate")
        h.coordinator.receive(event("response.completed", "r2", "provider_next"))
        assertSame(first.input, h.rounds.last().input)
        assertFalse(h.rounds.last().input.admissionCurrent())
    }

    @Test fun responseBeforeDelegationAndLateMetadataKeepExactRequestOwnership() {
        for (tagged in listOf(true, false)) {
            val h = Harness()
            h.coordinator.typed("typed1", "Read the first session"); h.flush()
            h.coordinator.receive(event("response.created", "r1", "provider1".takeIf { tagged },
                client = "response_typed1"))
            h.coordinator.receive(delegation("provider1", response = "r1"))
            h.coordinator.receive(event("response.output_item.done", "r1", "provider1", message("m1", "First")))
            h.coordinator.receive(event("response.completed", "r1", "provider1"))
            assertEquals("typed1", h.answers.single().typedItemId)
            assertFalse(h.coordinator.working)

            h.coordinator.typed("typed2", "Read the second session"); h.flush()
            h.coordinator.receive(delegation("provider1", response = "r1", client = "response_typed1"))
            h.coordinator.receive(event("response.completed", "r1", "provider1"))
            assertEquals(1, h.typed.size)
            assertTrue(h.coordinator.working)
            h.coordinator.receive(delegation("provider2", response = "r2", client = "response_typed2"))
            h.coordinator.receive(event("response.output_item.done", "r2", "provider2", message("m2", "Second")))
            h.coordinator.receive(event("response.completed", "r2", "provider2"))
            assertEquals(listOf("typed1", "typed2"), h.answers.map { it.typedItemId })
            assertEquals("Read the second session", h.answers.last().requestText)
            assertFalse(h.coordinator.working)
        }
    }

    @Test fun lateAudioBeforeOrAfterInferredDelegationCannotBorrowTypedAuthorityOrAnchor() {
        for (beforeDelegation in listOf(true, false)) {
            val h = Harness()
            h.coordinator.typed("typed", "Modify session A"); h.flush()
            if (beforeDelegation) h.coordinator.receive(transcript("late", "Modify session B"))
            h.coordinator.receive(delegation("provider", response = "r1"))
            if (!beforeDelegation) h.coordinator.receive(transcript("late", "Modify session B"))
            h.function("mutate", "r1", "provider", "delegate")
            h.coordinator.receive(event("response.completed", "r1", "provider"))
            assertFalse(h.rounds.single().input.admissionCurrent())
            assertEquals(VoiceTextProblem.UNCERTAIN, (h.typed.single() as VoiceTextResult.Failed).problem)
            h.coordinator.completed(h.rounds.single(), listOf("{}")); h.flush()
            h.coordinator.receive(event("response.output_item.done", "r2", "provider", message("m", "Unattributed")))
            h.coordinator.receive(event("response.completed", "r2", "provider"))
            assertTrue(h.answers.isEmpty())
            assertFalse(h.coordinator.working)
        }
    }

    @Test fun competingProviderDelegationsInvalidateEveryInferredRequest() {
        val h = Harness()
        h.coordinator.typed("typed", "Modify the selected session"); h.flush()
        h.coordinator.receive(delegation("provider1", response = "r1"))
        h.coordinator.receive(delegation("provider2", 600, response = "r2"))
        h.function("f1", "r1", "provider1", "delegate")
        h.coordinator.receive(event("response.completed", "r1", "provider1"))
        h.function("f2", "r2", "provider2", "delegate")
        h.coordinator.receive(event("response.completed", "r2", "provider2"))
        assertEquals(listOf("typed", "provider2"), h.rounds.map { it.requestId })
        assertTrue(h.rounds.none { it.input.admissionCurrent() })
        assertEquals(VoiceTextProblem.UNCERTAIN, (h.typed.single() as VoiceTextResult.Failed).problem)
        h.rounds.forEach { h.coordinator.completed(it, listOf("{}")) }; h.flush()
        h.coordinator.receive(event("response.output_item.done", "r3", "provider1", message("m1", "Unknown first")))
        h.coordinator.receive(event("response.completed", "r3", "provider1"))
        h.coordinator.receive(event("response.output_item.done", "r4", "provider2", message("m2", "Unknown second")))
        h.coordinator.receive(event("response.completed", "r4", "provider2"))
        assertTrue(h.answers.isEmpty())
        assertFalse(h.coordinator.working)
    }

    @Test fun queuedTypedInputCannotOwnDelegationBeforeItsCreateWasSent() {
        val h = Harness(); h.voice("voice1")
        h.coordinator.typed("typed", "Read a typed request"); h.flush()
        h.coordinator.receive(transcript("other_audio", "Read another voice session", 400, 500))
        h.coordinator.receive(delegation("voice2", 600, response = "r2"))
        h.function("read", "r2", "voice2")
        h.coordinator.receive(event("response.completed", "r2", "voice2"))
        assertEquals("voice2", h.rounds.single().requestId)
        assertFalse(h.rounds.single().input.typed)
        assertTrue(h.typed.isEmpty())
        assertTrue(h.sent.isEmpty())
        h.coordinator.completed(h.rounds.single(), listOf("{}")); h.flush()
        h.coordinator.receive(event("response.completed", "r3", "voice2"))
        h.coordinator.receive(event("response.completed", "r1", "voice1")); h.flush()
        assertEquals("Read a typed request", h.sent.last().first()["item"]!!.jsonObject["content"]!!
            .jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content)
    }

    @Test fun rejectedTypedCommandKeepsItsLateProviderIdsRetired() {
        val h = Harness()
        h.coordinator.typed("typed", "Modify this session"); h.flush()
        val rejection = voiceClientRejection(VoiceEngine.LIVE, buildJsonObject {
            put("type", "error")
            putJsonObject("error") {
                put("type", "invalid_request_error"); put("code", "invalid_value")
                put("client_event_id", "response_typed")
            }
        }, true)!!
        assertTrue(h.coordinator.reject(rejection))
        h.coordinator.receive(delegation("late_provider", response = "late_response", client = "response_typed"))
        h.function("late_tool", "late_response", "late_provider", "delegate")
        h.coordinator.receive(event("response.completed", "late_response", "late_provider"))
        assertTrue(h.rounds.isEmpty())
        assertTrue(h.answers.isEmpty())
        assertFalse(h.coordinator.working)
        assertTrue(h.typed.single() is VoiceTextResult.Failed)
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

    @Test fun asynchronousResponsesValidationFailureWithoutOwningAnEmbeddedSessionIsStillFatal() {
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

    @Test fun supersededCreateRejectionCannotRetireTheNextNativeRound() {
        val h = Harness(); h.voice(); h.function()
        h.coordinator.receive(event("response.completed", "r1", "d1"))
        h.coordinator.completed(h.rounds.last(), listOf("{}")); h.flush()
        val oldCreate = h.sent.last().last()["event_id"]!!.jsonPrimitive.content
        h.function("second", "r2", "d1")
        h.coordinator.receive(event("response.completed", "r2", "d1"))
        h.coordinator.completed(h.rounds.last(), listOf("{}")); h.flush()
        h.function("third", "r3", "d1")
        h.coordinator.receive(event("response.completed", "r3", "d1"))
        val current = h.rounds.last().input
        val rejection = voiceClientRejection(VoiceEngine.LIVE, buildJsonObject {
            put("type", "error")
            putJsonObject("error") {
                put("type", "invalid_request_error"); put("code", "invalid_value")
                put("client_event_id", oldCreate)
            }
        }, true)!!
        assertFalse(h.coordinator.reject(rejection))
        assertTrue(current.admissionCurrent())
        assertTrue(h.coordinator.working)
    }

    @Test fun actualMediaPumpReleasesProviderTaggedTypedInputForNextSubmission() = runTest {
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
        val results = mutableListOf<VoiceTextResult>()
        val answers = mutableListOf<VoiceBackendAnswer>()
        val config = VoiceLiveResponsesConfig({ "Scope APPLICATION" }, JsonArray(emptyList())) { _, _, input ->
            assertTrue(input.typed); assertEquals("List sessions", input.utterance)
            executed += requireNotNull(input.requestId)
            """{"sessions":[]}"""
        }
        val media = VoiceMediaCoordinator(this, repository, VoiceDelegationProtocol(json),
            now = { testScheduler.currentTime }, report = {})
        val identity = VoiceCallIdentity("typed_embedded", 1)
        val attachment = media.attach(identity, null, VoiceEngine.LIVE, "webrtc", { true }, {}, {},
            textResult = { results += it }, embeddedResponses = config, backendAnswer = { answers += it })
        val pump = launch { attachment.pump { sent += it; true } }; runCurrent()
        assertTrue(media.submitText(identity, "typed1", "List sessions")); runCurrent()
        attachment.receive(delegation("provider1", response = "r1"))
        attachment.receive(event("response.output_item.done", "r1", "provider1", tool("f1", "list_sessions")))
        attachment.receive(event("response.completed", "r1", "provider1")); runCurrent()
        assertEquals(listOf("typed1"), executed)
        attachment.receive(event("response.output_item.done", "r2", "provider1", message("m1", "No sessions")))
        attachment.receive(event("response.completed", "r2", "provider1")); runCurrent()
        assertEquals("typed1", (results.single() as VoiceTextResult.Accepted).id)
        assertEquals("List sessions", answers.single().requestText)
        assertEquals("typed1", answers.single().typedItemId)
        assertTrue(media.submitText(identity, "typed2", "Thanks")); runCurrent()
        attachment.receive(delegation("provider2", 600, response = "r3"))
        attachment.receive(event("response.output_item.done", "r3", "provider2", message("m2", "Welcome")))
        attachment.receive(event("response.completed", "r3", "provider2")); runCurrent()
        assertEquals(listOf("typed1", "typed2"), results.map { it.id })
        assertEquals(listOf("typed1", "typed2"), answers.map { it.typedItemId })
        assertEquals(3, sent.size)
        media.close(); pump.join()
        assertTrue(results.all { it is VoiceTextResult.Accepted })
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
