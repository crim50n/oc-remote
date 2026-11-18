package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.repository.ServerConnectionSnapshot
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.util.Collections

/** Production actor/worker/tool bridge; only model responses and the coding server are fixtures. */
class VoiceTypedMediaTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val call = VoiceCallIdentity("typed-call", 1)
    private val target = VoiceCodingTarget("server", ServerConnection("https://fixture.invalid", "fixture"),
        ServerConnectionSnapshot(true, true, 1, 1), "ses_exact",
        VoiceCodingIdentity("/project", "project", 1, "build", null))
    private class Repository : VoiceDelegationRepository {
        val tasks = Collections.synchronizedList(mutableListOf<String>())
        var completed: VoiceCodingReply = VoiceCodingReply.Final("ACTUAL_CODING_RESULT_947")
        override fun isCurrent(target: VoiceCodingTarget) = true
        override suspend fun preflight(target: VoiceCodingTarget, requireIdle: Boolean) = Unit
        override suspend fun pending(target: VoiceCodingTarget) = VoicePendingRequests()
        override suspend fun admit(target: VoiceCodingTarget, promptId: String, text: String): VoicePromptAdmission {
            tasks += text
            return VoicePromptAdmission(target.sessionId, promptId)
        }
        override suspend fun reply(target: VoiceCodingTarget, promptId: String) = completed
    }
    private fun user(id: String, text: String, start: Int, end: Int) = buildJsonObject {
        put("type", "session.input_transcript.delta"); put("event_id", id); put("delta", text)
        put("start_ms", start); put("end_ms", end)
    }
    private fun delegation(id: String, offset: Int) = buildJsonObject {
        put("type", "session.delegation.created"); put("event_id", "event_$id"); put("offset_ms", offset)
        putJsonObject("delegation") { put("id", id); put("type", "delegation"); put("target", "client") }
    }
    private fun answer(text: String) = buildJsonObject {
        put("status", "completed")
        putJsonArray("output") { add(buildJsonObject {
            put("type", "message"); put("role", "assistant"); put("status", "completed")
            putJsonArray("content") { add(buildJsonObject { put("type", "output_text"); put("text", text) }) }
        }) }
    }
    private fun tool(name: String, arguments: JsonObject, id: String) = buildJsonObject {
        put("status", "completed")
        putJsonArray("output") { add(buildJsonObject {
            put("type", "function_call"); put("name", name); put("arguments", arguments.toString())
            put("call_id", id); put("status", "completed")
        }) }
    }

    @Test fun spokenAndTypedTurnsUseOneBackendHistoryAndTypedDelegationReturnsTheActualResult() = runBlocking {
        val repository = Repository()
        val typed = Channel<VoiceTextResult>(4)
        val spoken = CompletableDeferred<Unit>()
        val sent = Collections.synchronizedList(mutableListOf<JsonObject>())
        var sawPreviousTurn = false
        var readTools = 0
        val backend = VoiceResponsesAssistant(json, { history ->
            val last = history.last().jsonObject
            if (last["role"] == JsonPrimitive("user")) {
                val input = json.parseToJsonElement(last.getValue("content").jsonPrimitive.content).jsonObject
                if (input["inputMode"] == JsonPrimitive("typed_user_message")) {
                    assertEquals("Собери ровно A0042. Не удаляй файлы.", input["latestUserUtterance"]!!.jsonPrimitive.content)
                    sawPreviousTurn = history.any { it.toString().contains("SPOKEN_ANSWER_731") }
                    tool("read_session", buildJsonObject { put("cursor", JsonNull) }, "read_1")
                } else answer("SPOKEN_ANSWER_731")
            } else if (last["call_id"] == JsonPrimitive("read_1")) {
                assertTrue(last["output"]!!.jsonPrimitive.content.contains("ACTUAL_HISTORY_731"))
                tool("delegate", buildJsonObject { put("text", "Собери ровно A0042. Не удаляй файлы.") }, "coding_1")
            } else {
                assertTrue(last["output"]!!.jsonPrimitive.content.contains("ACTUAL_CODING_RESULT_947"))
                answer("SELECTED_ASSISTANT_FINAL_947")
            }
        })
        val worker = VoiceAssistantWorker(backend, { name, _ ->
            assertEquals("read_session", name); readTools++; "ACTUAL_HISTORY_731"
        }, { true })
        val media = VoiceMediaCoordinator(this, repository, VoiceDelegationProtocol(json), timeoutMs = 5_000, pollMs = 5)
        val attachment = media.attach(call, target, VoiceEngine.LIVE, "webrtc", { true }, {}, {},
            reasoning = worker.agent, textResult = { typed.trySend(it) })
        val pump = launch(start = CoroutineStart.UNDISPATCHED) {
            attachment.pump { events ->
                sent += events
                if (events.any { it.toString().contains("SPOKEN_ANSWER_731") }) spoken.complete(Unit)
                true
            }
        }
        try {
            attachment.receive(user("spoken", "Привет, расскажи о проекте", 10, 100))
            attachment.receive(delegation("server_delegation_1", 110))
            withTimeout(5_000) { spoken.await() }
            assertTrue(media.submitText(call, "text_exact", "Собери ровно A0042. Не удаляй файлы."))
            assertFalse(media.submitText(call, "text_second", "Duplicate click"))
            val result = withTimeout(5_000) { typed.receive() }
            assertEquals("SELECTED_ASSISTANT_FINAL_947", (result as VoiceTextResult.Answer).text)
            assertTrue(sawPreviousTurn)
            assertEquals(1, readTools)
            assertEquals(listOf("Собери ровно A0042. Не удаляй файлы."), repository.tasks.toList())
            withTimeout(5_000) {
                while (synchronized(sent) { sent.none { it.toString().contains("SELECTED_ASSISTANT_FINAL_947") } }) delay(5)
            }
            val typedEvents = synchronized(sent) { sent.filter { it.toString().contains("SELECTED_ASSISTANT_FINAL_947") } }
            assertTrue(typedEvents.all { it["delegation_id"] == JsonNull })
            assertFalse(media.submitText(call, "text_exact", "Do not replay"))
            assertFalse(media.submitText(VoiceCallIdentity("wrong", 2), "text_other", "Wrong call"))
        } finally { media.close(); worker.close(); pump.cancelAndJoin() }
    }

    @Test fun closingCallWithAdmittedTypedWorkDoesNotResubmitAndReportsUncertainCompletion() = runBlocking {
        val repository = Repository().also { it.completed = VoiceCodingReply.Waiting }
        val result = CompletableDeferred<VoiceTextResult>()
        val media = VoiceMediaCoordinator(this, repository, VoiceDelegationProtocol(json), timeoutMs = 5_000, pollMs = 5)
        val reasoner = VoiceReasoningAgent { VoiceReasoningDecision.Delegate(it.utterance) }
        val attachment = media.attach(call, target, VoiceEngine.LIVE, "webrtc", { true }, {}, {},
            reasoning = reasoner, textResult = { result.complete(it) })
        val pump = launch(start = CoroutineStart.UNDISPATCHED) { attachment.pump { true } }
        try {
            assertTrue(media.submitText(call, "text_work", "Run the tests"))
            withTimeout(5_000) { while (repository.tasks.isEmpty()) delay(5) }
            media.close()
            assertEquals(VoiceTextProblem.UNCERTAIN, (withTimeout(5_000) { result.await() } as VoiceTextResult.Failed).problem)
            assertEquals(listOf("Run the tests"), repository.tasks.toList())
            assertFalse(media.submitText(call, "text_work", "Run the tests"))
        } finally { media.close(); pump.cancelAndJoin() }
    }
}
