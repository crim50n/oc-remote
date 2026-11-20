package dev.minios.ocremote.data.voice

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** App-scoped results must not be discarded merely because this call has no original chat. */
class VoiceGlobalReasoningDeliveryTest {
    private suspend fun deliveredWithoutOriginal(
        worker: VoiceAssistantWorker,
        utterance: String,
        expectedAnswer: String,
    ) {
        val inputs = mutableListOf<VoiceReasoningInput>()
        val typed = mutableListOf<VoiceTextResult>()
        val client = VoiceLiveClientCoordinator(
            VoiceCallIdentity("global-delivery", 1),
            dispatch = { error("Global reasoning must not invoke the original media binding") },
            current = { true },
            now = { 1L },
            reason = { _, input -> inputs += input },
            codingCurrent = { false },
            typedResult = { typed += it },
        )
        try {
            assertTrue(client.typed("global_typed", utterance))
            assertTrue(client.beginReasoning("global_typed"))
            val input = inputs.single()
            val decision = withTimeout(5_000) {
                worker.agent.decide(VoiceReasoningInput(input.utterance, input.references,
                    input.conversation, input.typed, input.requestId,
                    grant = VoiceAssistantGrant(VoiceAssistantScope.APPLICATION)))
            }
            assertTrue(decision is VoiceReasoningDecision.Answer)
            val answer = decision as VoiceReasoningDecision.Answer
            assertFalse(answer.sessionBound)
            assertEquals(expectedAnswer, answer.text)
            client.reasoned("global_typed", answer)
            assertEquals(expectedAnswer, (typed.single() as VoiceTextResult.Answer).text)
            val events = mutableListOf<JsonObject>()
            client.flush { batch -> events += batch; true }
            assertTrue(events.any { it["type"] == JsonPrimitive("session.commentary.append") &&
                it["content"]!!.jsonPrimitive.content.contains(expectedAnswer) })
            assertEquals(1, client.phases()[VoiceLiveClientCoordinator.Phase.SENT])
            client.flush { error("The spoken result must not be replayed") }
        } finally { client.close() }
    }

    @Test fun extendedAppReadDeliversTypedAndAudioAnswersWithoutOriginalSession(): Unit = runBlocking {
        var reads = 0
        val answer = "The selected session contains a verified answer."
        VoiceAssistantWorker(VoiceAssistantBackend { _, execute ->
            val result = execute("read_session", buildJsonObject {
                put("server_id", "server_two")
                put("session_id", "ses_selected")
            })
            assertEquals("ok", Json.parseToJsonElement(result).jsonObject["status"]!!.jsonPrimitive.content)
            answer
        }, read = { name, args ->
            reads++
            assertEquals("read_session", name)
            assertEquals("server_two", args["server_id"]!!.jsonPrimitive.content)
            assertEquals("ses_selected", args["session_id"]!!.jsonPrimitive.content)
            """{"status":"ok","messages":[{"text":"Verified answer"}]}"""
        }, current = { true }).use { worker ->
            deliveredWithoutOriginal(worker, "Read the selected session", answer)
        }
        assertEquals(1, reads)
    }

    @Test fun unavailableOriginalDelegateStillDeliversTheExplanationWithoutCoding(): Unit = runBlocking {
        var attempted = 0
        val answer = "Choose a coding session first."
        VoiceAssistantWorker(VoiceAssistantBackend { _, execute ->
            val result = execute("delegate", buildJsonObject { put("text", "Inspect the project") })
            assertTrue(result.contains("explicit_session_required"))
            answer
        }, read = { _, _ -> error("No app read or mutation is required") }, current = { true },
            submitOriginal = {
                attempted++
                VoiceAssistantProtocol.error("explicit_session_required")
            }).use { worker ->
            deliveredWithoutOriginal(worker, "Inspect the project", answer)
        }
        assertEquals(1, attempted)
    }
}
