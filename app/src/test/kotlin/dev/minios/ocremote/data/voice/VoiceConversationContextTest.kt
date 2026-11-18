package dev.minios.ocremote.data.voice

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class VoiceConversationContextTest {
    private fun transcript(id: String, text: String, start: Long, end: Long, user: Boolean = true) = buildJsonObject {
        put("type", if (user) "session.input_transcript.delta" else "session.output_transcript.delta")
        put("event_id", id); put("delta", text); put("start_ms", start); put("end_ms", end)
    }
    private fun delegation() = buildJsonObject {
        put("type", "session.delegation.created"); put("event_id", "delegation-event"); put("offset_ms", 9000)
        putJsonObject("delegation") { put("id", "request"); put("type", "delegation"); put("target", "client") }
    }

    @Test fun greetingThenProjectQuestionMustReachTheChosenTextAssistant() {
        var now = 0L
        val requests = mutableListOf<VoiceReasoningInput>()
        val client = VoiceLiveClientCoordinator(VoiceCallIdentity("call", 1), { error("No coding submission") },
            { true }, { now }, reason = { _, input -> requests += input })
        client.receive(transcript("hello", "Привет!", 0, 800))
        client.receive(transcript("reply", "Привет! Чем помочь?", 900, 2100, false))
        client.receive(transcript("question", "Что у нас в проекте? Проанализируй текущую сессию.", 5000, 8000))
        client.receive(delegation())
        now = 600; client.tick()
        assertEquals("A greeting must not poison the first real request", 1, requests.size)
        assertTrue(requests.single().utterance.contains("Проанализируй текущую сессию"))
        assertEquals(listOf(true, false, true), requests.single().conversation.map { it.user })
        val data = VoiceAssistantProtocol.input(requests.single())
        assertEquals("Привет! Чем помочь?", data.getValue("pendingVoiceConversation").jsonArray[1].jsonObject.getValue("text").jsonPrimitive.content)
        assertNull(data["codingActionAllowed"]) // Timing never creates an authorization mode.
        assertTrue(client.beginReasoning("request"))
        client.close()
    }

    @Test fun pausedRestrictionIsPassedWholeToReasonerNotDroppedAsAStaleGreeting() {
        var now = 0L
        val requests = mutableListOf<VoiceReasoningInput>()
        val client = VoiceLiveClientCoordinator(VoiceCallIdentity("call", 1), { error("No automatic coding") },
            { true }, { now }, reason = { _, input -> requests += input })
        client.receive(transcript("restriction", "Ничего не удаляй. Только объясни, как ", 100, 1000))
        client.receive(transcript("backchannel", "Хорошо.", 1200, 1500, false))
        client.receive(transcript("continuation", "удалить результаты сборки.", 4500, 7000))
        client.receive(delegation())
        now = 600; client.tick()
        assertEquals(1, requests.size)
        val text = requests.single().utterance
        assertTrue(text.indexOf("Ничего не удаляй") < text.indexOf("удалить результаты"))
        assertTrue(text.contains("Только объясни"))
        client.close()
    }
}
