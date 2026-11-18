package dev.minios.ocremote.data.voice

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class VoiceRealtimeTextInputTest {
    private fun item(id: String) = buildJsonObject {
        put("type", "conversation.item.added")
        putJsonObject("item") { put("id", id); put("type", "message"); put("role", "user") }
    }
    private fun response(id: String) = buildJsonObject {
        put("type", "response.created")
        putJsonObject("response") { put("id", "reply"); putJsonObject("metadata") { put("ocremote_text_id", id) } }
    }
    @Test fun waitsForExistingResponseAndThenSendsExactlyOneUserItemAndCorrelatedResponse() {
        val results = mutableListOf<VoiceTextResult>()
        val events = mutableListOf<JsonObject>()
        val input = VoiceRealtimeTextInput({ 0 }) { results += it }
        assertTrue(input.queue("text_one", "Exact A0042\nDo not edit"))
        assertFalse(input.queue("text_two", "Second"))
        input.flush(false) { error("Active response or pending tools must not be interrupted") }
        input.flush(true) { events += it; true }
        input.flush(true) { error("No replay") }
        assertEquals(2, events.size)
        val content = events.first().getValue("item").jsonObject
        assertEquals(JsonPrimitive("user"), content["role"])
        assertEquals("Exact A0042\nDo not edit", content["content"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content)
        assertTrue(input.waitingForResponse)
        input.receive(item("unrelated")); input.receive(response("unrelated"))
        assertTrue(results.isEmpty())
        input.receive(item("text_one"))
        assertTrue(results.isEmpty())
        input.receive(response("text_one"))
        assertTrue(results.single() is VoiceTextResult.Accepted)
        assertFalse(input.waitingForResponse)
        assertTrue(input.queue("text_two", "Second"))
    }
    @Test fun uncertainWriteIsNeverRetriedAndDoesNotClaimReceipt() {
        val results = mutableListOf<VoiceTextResult>()
        val input = VoiceRealtimeTextInput({ 0 }) { results += it }
        input.queue("text_one", "Request")
        try { input.flush(true) { false }; fail() } catch (_: VoiceDelegationFailure) { }
        input.flush(true) { error("Must not replay partial write") }
        assertEquals(VoiceTextProblem.UNCERTAIN, (results.single() as VoiceTextResult.Failed).problem)
    }
    @Test fun missingAcknowledgementTimesOutWithoutRepeatingWork() {
        var now = 0L
        val results = mutableListOf<VoiceTextResult>()
        val input = VoiceRealtimeTextInput({ now }) { results += it }
        input.queue("text_one", "Request"); input.flush(true) { true }
        now = 30_001; input.tick(); input.tick()
        assertEquals(1, results.size)
        assertEquals(VoiceTextProblem.UNCERTAIN, (results.single() as VoiceTextResult.Failed).problem)
        input.flush(true) { error("No automatic retry") }
    }
    @Test fun correlatedServerErrorDoesNotConsumeAnotherRequestsError() {
        val results = mutableListOf<VoiceTextResult>()
        val input = VoiceRealtimeTextInput({ 0 }) { results += it }
        input.queue("text_one", "Request"); input.flush(true) { true }
        fun error(id: String) = buildJsonObject { put("type", "error"); putJsonObject("error") { put("event_id", id) } }
        assertFalse(input.receive(error("old_error")))
        assertTrue(results.isEmpty())
        assertTrue(input.receive(error("response_text_one")))
        assertTrue(results.single() is VoiceTextResult.Failed)
        assertFalse(input.receive(error("response_text_one")))
    }
}
