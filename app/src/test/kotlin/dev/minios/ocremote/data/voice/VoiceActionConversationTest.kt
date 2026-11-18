package dev.minios.ocremote.data.voice

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class VoiceActionConversationTest {
    private fun fragment(id: String, text: String, start: Long, end: Long, user: Boolean = true) = buildJsonObject {
        put("type", if (user) "session.input_transcript.delta" else "session.output_transcript.delta")
        put("event_id", id); put("delta", text); put("start_ms", start); put("end_ms", end)
    }
    private fun delegation() = buildJsonObject {
        put("type", "session.delegation.created"); put("event_id", "delegation-event"); put("offset_ms", 9000)
        putJsonObject("delegation") { put("id", "request"); put("type", "delegation"); put("target", "client") }
    }

    @Test fun greetingAndVoiceReplyDoNotCreateAReadOnlyModeForAnExplicitTask() {
        var now = 0L
        val dispatched = mutableListOf<VoiceDelegationToolCall>()
        val inputs = mutableListOf<VoiceReasoningInput>()
        val client = VoiceLiveClientCoordinator(VoiceCallIdentity("call", 1), {
            dispatched += it; VoiceDelegationDispatch.Accepted("msg_task")
        }, { true }, { now }, reason = { _, input -> inputs += input })
        client.receive(fragment("greeting", "Привет!", 0, 800))
        client.receive(fragment("voice", "Чем помочь?", 900, 2100, false))
        client.receive(fragment("task", "Отправь в текущую сессию просьбу проверить тесты без изменения файлов.", 5000, 8000))
        client.receive(delegation()); now = 600; client.tick()
        assertEquals(1, inputs.size)
        assertTrue(client.beginReasoning("request"))
        client.reasoned("request", VoiceReasoningDecision.Delegate("Run the tests without changing files."))
        assertEquals("Normal conversation must not require an imaginary action-mode switch", 1, dispatched.size)
        client.close()
    }

    @Test fun naturalPauseDoesNotDisableAStructuredToolCall() {
        var now = 0L
        val dispatched = mutableListOf<VoiceDelegationToolCall>()
        val client = VoiceLiveClientCoordinator(VoiceCallIdentity("call", 1), {
            dispatched += it; VoiceDelegationDispatch.Accepted("msg_task")
        }, { true }, { now }, reason = { _, _ -> })
        client.receive(fragment("first", "Ничего не меняй. ", 0, 1000))
        client.receive(fragment("second", "Отправь агенту просьбу проверить тесты.", 4000, 8000))
        client.receive(delegation()); now = 600; client.tick()
        assertTrue(client.beginReasoning("request"))
        client.reasoned("request", VoiceReasoningDecision.Delegate("Проверь тесты. Ничего не меняй."))
        assertEquals(1, dispatched.size)
        val task = Json.parseToJsonElement(dispatched.single().arguments).jsonObject.getValue("text").jsonPrimitive.content
        assertTrue(task.contains("Ничего не меняй"))
        assertEquals("Проверь тесты. Ничего не меняй.", task)
        assertFalse(task.contains("assistantProposedTask"))
        client.close()
    }
    @Test fun explicitEditTaskAfterGreetingIsForwardedWithoutInventedReadOnlyRestriction() {
        var now = 0L
        val dispatched = mutableListOf<VoiceDelegationToolCall>()
        val client = VoiceLiveClientCoordinator(VoiceCallIdentity("edit-call", 1), {
            dispatched += it; VoiceDelegationDispatch.Accepted("msg_edit")
        }, { true }, { now }, reason = { _, _ -> })
        client.receive(fragment("hello", "Привет!", 0, 800))
        client.receive(fragment("reply", "Что сделать?", 900, 2100, false))
        val task = "Исправь ошибку и запусти тесты."
        client.receive(fragment("task", task, 5000, 8000))
        client.receive(delegation()); now = 600; client.tick()
        assertTrue(client.beginReasoning("request"))
        client.reasoned("request", VoiceReasoningDecision.Delegate(task))
        assertEquals(1, dispatched.size)
        assertEquals(task, Json.parseToJsonElement(dispatched.single().arguments).jsonObject.getValue("text").jsonPrimitive.content)
        client.close()
    }

}
