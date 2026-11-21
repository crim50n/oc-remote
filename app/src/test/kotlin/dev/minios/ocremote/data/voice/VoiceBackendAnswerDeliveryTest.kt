package dev.minios.ocremote.data.voice

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class VoiceBackendAnswerDeliveryTest {
    private fun input(id: String, text: String, start: Long, end: Long) = buildJsonObject {
        put("type", "session.input_transcript.delta"); put("event_id", id)
        put("delta", text); put("start_ms", start); put("end_ms", end)
    }

    @Test fun typedAndSpokenFinalsKeepExactInputTextAndCapturedLabelWithoutWaitingForSpeechOrAck() {
        for (typed in listOf(false, true)) {
            val finals = mutableListOf<VoiceBackendAnswer>()
            val typedResults = mutableListOf<VoiceTextResult>()
            var time = 1000L
            var label = "Original readable model"
            val client = VoiceLiveClientCoordinator(VoiceCallIdentity("call", 1), { error("No coding task") },
                { true }, { time }, reason = { _, _ -> }, typedResult = { typedResults += it },
                backendModelLabel = label, backendAnswer = { finals += it })
            val original = "Точный запрос.\nБез изменений."
            if (typed) assertTrue(client.typed("request", original)) else {
                client.receive(input("input", original, 100, 200))
                client.receive(buildJsonObject {
                    put("type", "session.delegation.created"); put("event_id", "delegation-event"); put("offset_ms", 250)
                    putJsonObject("delegation") { put("id", "request"); put("type", "delegation"); put("target", "client") }
                })
                time += 500; client.tick()
            }
            assertTrue(client.beginReasoning("request"))
            label = "A later model selection"
            val exact = "  Final\n🙂  "
            client.reasoned("request", VoiceReasoningDecision.Answer(exact))
            assertTrue(finals.isEmpty())
            val sent = mutableListOf<JsonObject>()
            client.flush { sent += it; true }
            val answer = finals.single()
            assertEquals(exact, answer.text)
            assertEquals(original, answer.requestText)
            assertEquals("Original readable model", answer.modelLabel)
            assertNotEquals(label, answer.modelLabel)
            assertEquals(if (typed) "request" else null, answer.typedItemId)
            assertEquals(if (typed) null else 100L, answer.inputStartMs)
            assertEquals(if (typed) 1 else 0, typedResults.size)
            sent.forEach { outgoing -> client.receive(buildJsonObject {
                put("type", if (outgoing["type"] == JsonPrimitive("session.thinking.append"))
                    "session.thinking.appended" else "session.commentary.appended")
                put("client_event_id", outgoing["event_id"]!!)
            }) }
            client.flush { error("No repeated send") }
            assertEquals(1, finals.size)
            client.close()
        }
    }

    @Test fun reverseCompletionKeepsExactOriginalRequests() {
        val events = mutableListOf<VoiceBackendAnswer>()
        val client = VoiceLiveClientCoordinator(VoiceCallIdentity("call", 1), { error("No coding") },
            { true }, { 1 }, reason = { _, _ -> }, backendAnswer = { events += it })
        assertTrue(client.typed("one", "First request")); assertTrue(client.beginReasoning("one"))
        assertTrue(client.typed("two", "Second request")); assertTrue(client.beginReasoning("two"))
        client.reasoned("two", VoiceReasoningDecision.Answer("Second final"))
        client.flush { true }
        client.reasoned("one", VoiceReasoningDecision.Answer("First final"))
        client.flush { true }
        val answers = events.toList()
        assertEquals(listOf("two", "one"), answers.map { it.requestId })
        assertEquals(listOf("Second request", "First request"), answers.map { it.requestText })
        client.close()
    }

    @Test fun uncertainSendPreservesOneSupplementalFinalAndNeverRetriesTheBatch() {
        for (throws in listOf(false, true)) {
            val events = mutableListOf<VoiceBackendAnswer>()
            var attempts = 0
            val client = VoiceLiveClientCoordinator(VoiceCallIdentity("call", 1), { error("No coding") },
                { true }, { 1 }, reason = { _, _ -> }, backendAnswer = { events += it })
            assertTrue(client.typed("one", "Original")); assertTrue(client.beginReasoning("one"))
            client.reasoned("one", VoiceReasoningDecision.Answer("Exact result"))
            try {
                client.flush { attempts++; if (throws) throw IllegalStateException("Transport failed") else false }
                fail("Expected delivery failure")
            } catch (_: Exception) { }
            val answer = events.single()
            assertEquals("Exact result", answer.text)
            client.flush { attempts++; true }
            assertEquals(1, attempts)
            assertEquals(1, events.size)
            client.close()
        }
    }

    @Test fun closedCallChangedGenerationAndInvalidCodingScopeCannotPublishFinals() {
        for (invalid in listOf("close", "call", "scope")) {
            val events = mutableListOf<VoiceBackendAnswer>()
            var current = true
            var coding = true
            val client = VoiceLiveClientCoordinator(VoiceCallIdentity("call", 1), { error("No coding") },
                { current }, { 1 }, reason = { _, _ -> }, codingCurrent = { coding },
                backendAnswer = { events += it })
            assertTrue(client.typed("one", "Original")); assertTrue(client.beginReasoning("one"))
            client.reasoned("one", VoiceReasoningDecision.Answer("Old final", sessionBound = true))
            when (invalid) {
                "close" -> client.close()
                "call" -> current = false
                "scope" -> coding = false
            }
            client.flush { error("Invalid scope cannot send") }
            assertTrue(events.isEmpty())
            client.close()
        }
    }

    @Test fun failuresAndDelegateInstructionsNeverBecomeBackendFinalAnswers() {
        for (delegate in listOf(false, true)) {
            val events = mutableListOf<VoiceBackendAnswer>()
            val client = VoiceLiveClientCoordinator(VoiceCallIdentity("call", 1),
                { VoiceDelegationDispatch.Rejected(VoiceDelegationFailure.Reason.REJECTED) },
                { true }, { 1 }, reason = { _, _ -> }, backendAnswer = { events += it })
            assertTrue(client.typed("one", "Original")); assertTrue(client.beginReasoning("one"))
            client.reasoned("one", if (delegate) VoiceReasoningDecision.Delegate("raw task arguments") else null)
            client.flush { true }
            assertTrue(events.isEmpty())
            client.close()
        }
    }

    @Test fun localCapacityNoticeIsSpokenWithoutBeingAttributedToTheSelectedBackendModel() {
        val events = mutableListOf<VoiceBackendAnswer>()
        val sent = mutableListOf<JsonObject>()
        val client = VoiceLiveClientCoordinator(VoiceCallIdentity("call", 1), { error("No coding") },
            { true }, { 1 }, reason = { _, _ -> }, backendModelLabel = "Selected model",
            backendAnswer = { events += it })
        assertTrue(client.typed("one", "Original")); assertTrue(client.beginReasoning("one"))
        client.reasoned("one", VoiceReasoningDecision.Answer("Local queue capacity notice", fromBackend = false))
        client.flush { sent += it; true }
        assertTrue(events.isEmpty())
        assertTrue(sent.any { it["type"] == JsonPrimitive("session.commentary.append") &&
            it["content"]?.jsonPrimitive?.content?.contains("Local queue capacity notice") == true })
        client.close()
    }

    @Test fun providerRejectionDoesNotEraseARealBackendFinalOrRepeatItsRequest() {
        val answers = mutableListOf<VoiceBackendAnswer>()
        val sent = mutableListOf<JsonObject>()
        val client = VoiceLiveClientCoordinator(VoiceCallIdentity("call", 1), { error("No coding") },
            { true }, { 1 }, reason = { _, _ -> }, backendAnswer = { answers += it })
        assertTrue(client.typed("one", "Original")); assertTrue(client.beginReasoning("one"))
        client.reasoned("one", VoiceReasoningDecision.Answer("Final"))
        client.flush { sent += it; true }
        fun rejection(id: JsonElement) = requireNotNull(voiceClientRejection(VoiceEngine.LIVE, buildJsonObject {
            put("type", "error")
            putJsonObject("error") {
                put("type", "invalid_request_error"); put("code", "invalid_request"); put("client_event_id", id)
            }
        }, allowLiveRejections = true))
        assertFalse(client.reject(rejection(JsonPrimitive("unrelated"))))
        assertTrue(client.reject(rejection(sent.last()["event_id"]!!)))
        assertEquals("one", answers.single().requestId)
        assertEquals("Final", answers.single().text)
        client.flush { error("No repeat after rejection") }
        client.close()
    }
}
