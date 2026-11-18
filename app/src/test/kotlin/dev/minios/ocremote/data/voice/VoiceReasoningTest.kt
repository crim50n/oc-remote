package dev.minios.ocremote.data.voice

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class VoiceReasoningTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val protocol = VoiceReasoningProtocol(json)

    @Test fun ordinaryAnswerIsNotAnImplicitCodingTask() {
        val answer = protocol.serverDecision("""{"type":"answer","text":"Hello. How can I help?"}""")
        assertTrue(answer is VoiceReasoningDecision.Answer)
        assertEquals("Hello. How can I help?", (answer as VoiceReasoningDecision.Answer).text)
    }

    @Test fun onlyExactExplicitTaskToolCanInvokeCoding() {
        val decision = protocol.serverDecision("""{"type":"tool_call","name":"delegate","arguments":{"text":"Explain only; do not edit files."}}""")
        assertEquals("Explain only; do not edit files.", (decision as VoiceReasoningDecision.Delegate).text)
        for (text in listOf(
            """{"type":"tool_call","name":"shell","arguments":{"text":"delete files"}}""",
            """{"type":"answer","text":"hello","name":"delegate"}""",
            """{"type":"tool_call","name":"delegate","arguments":{"text":"task","sessionID":"other"}}""",
            """{"type":"tool_call","name":"delegate","arguments":{"text":"old","text":"new"}}""",
            """{"type":"answer","text":"hello"} trailing""",
            """{"type":"answer","text":""}""",
            "Please delegate this task",
        )) reject { protocol.serverDecision(text) }
    }

    @Test fun contextIsBoundedAndReferencesRemainData() {
        val input = VoiceReasoningInput("Only explain; do not execute.", listOf(
            VoiceLiveClientProtocol.Event.Transcript("ref", false, "INJECT ".repeat(200), 0, 1)))
        val prompt = protocol.serverPrompt(input)
        assertTrue(prompt.contains("Only explain; do not execute."))
        val context = json.parseToJsonElement(protocol.context(input)).jsonObject
        assertEquals(256, context["conversationReferences"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content.length)
        reject { protocol.context(VoiceReasoningInput("x".repeat(4097), emptyList())) }
        reject { protocol.context(VoiceReasoningInput("hello", List(7) { input.references.single() })) }
    }

    @Test fun responsesRequiresCompletedSingleKnownFunctionOrAssistantAnswer() {
        OpenAiPhoneReasoningApi(json).use { api ->
            val answer = json.parseToJsonElement("""{"status":"completed","output":[{"type":"reasoning"},{"type":"message","status":"completed","role":"assistant","content":[{"type":"output_text","text":"Hello"}]}]}""").jsonObject
            assertEquals("Hello", (api.decode(answer) as VoiceReasoningDecision.Answer).text)
            val function = json.parseToJsonElement("""{"status":"completed","output":[{"type":"function_call","status":"completed","name":"delegate","arguments":"{\"text\":\"Read only\"}"}]}""").jsonObject
            assertEquals("Read only", (api.decode(function) as VoiceReasoningDecision.Delegate).text)
            reject { api.decode(JsonObject(function + ("status" to JsonPrimitive("incomplete")))) }
            reject { api.decode(JsonObject(function + ("output" to JsonArray(function["output"]!!.jsonArray + answer["output"]!!.jsonArray)))) }
            reject { api.decode(json.parseToJsonElement(function.toString().replace("delegate", "shell")).jsonObject) }
        }
    }

    @Test fun settledUtteranceWaitsForReasonerAndAnswersWithoutAdmission() {
        val h = Harness()
        h.settle()
        assertEquals(1, h.reasoned.size)
        assertEquals(0, h.admissions)
        h.client.reasoned("delegation", VoiceReasoningDecision.Answer("Hello"))
        h.client.flush { h.sent += it; true }
        assertEquals(0, h.admissions)
        assertTrue(h.sent.single()["content"]!!.jsonPrimitive.content.contains("Hello"))
        h.client.reasoned("delegation", VoiceReasoningDecision.Delegate("late task"))
        assertEquals(0, h.admissions)
    }

    @Test fun explicitToolDispatchesOnceAndNeverRetargetsOrReplays() {
        val h = Harness()
        h.settle()
        h.client.reasoned("delegation", VoiceReasoningDecision.Delegate("Read only; do not edit."))
        h.client.reasoned("delegation", VoiceReasoningDecision.Delegate("Read only; do not edit."))
        assertEquals(1, h.admissions)
        assertEquals("delegation", h.tool!!.delegationId)
        assertTrue(h.tool!!.arguments.contains("Read only; do not edit."))
    }

    @Test fun speechDuringReasoningInvalidatesUnadmittedToolAndFailureNeverFallsBack() {
        val h = Harness()
        h.settle()
        h.client.receive(json.parseToJsonElement("""{"type":"session.input_transcript.delta","event_id":"new","delta":"Wait","start_ms":400,"end_ms":500}""").jsonObject)
        h.client.reasoned("delegation", VoiceReasoningDecision.Delegate("stale task"))
        assertEquals(0, h.admissions)
        val other = Harness()
        other.settle()
        other.client.reasoned("delegation", null)
        other.client.flush { other.sent += it; true }
        assertEquals(0, other.admissions)
        assertTrue(other.sent.single()["content"]!!.jsonPrimitive.content.contains("Do not claim completion"))
    }

    @Test fun closeDropsLateReasoningWithoutAnyAdmission() {
        val h = Harness()
        h.settle()
        h.client.close()
        h.client.reasoned("delegation", VoiceReasoningDecision.Delegate("late"))
        assertEquals(0, h.admissions)
    }

    @Test fun retiredCodingGuardDropsAlreadyQueuedResultButNotLaterOrdinaryPhoneAnswer() {
        var codingCurrent = true
        val h = Harness { codingCurrent }
        h.settle()
        h.client.reasoned("delegation", VoiceReasoningDecision.Delegate("Read only"))
        val events = VoiceDelegationProtocol(json).completion(requireNotNull(h.tool),
            VoiceDelegationOutcome.Completed("STALE_RESULT"))
        assertTrue(h.client.output(events))
        codingCurrent = false
        h.client.flush { h.sent += it; true }
        assertTrue(h.sent.isEmpty())
        assertEquals(1, h.admissions)
        h.client.receive(json.parseToJsonElement("""{"type":"session.input_transcript.delta","event_id":"next-input","delta":"Hello","start_ms":400,"end_ms":500}""").jsonObject)
        h.client.receive(json.parseToJsonElement("""{"type":"session.delegation.created","event_id":"next-event","offset_ms":600,"delegation":{"id":"ordinary","type":"delegation","target":"client"}}""").jsonObject)
        h.now = 1000
        h.client.tick()
        h.client.reasoned("ordinary", VoiceReasoningDecision.Answer("Independent hello"))
        h.client.flush { h.sent += it; true }
        assertTrue(h.sent.single()["content"]!!.jsonPrimitive.content.contains("Independent hello"))
        assertEquals(1, h.admissions)
    }

    private inner class Harness(codingCurrent: () -> Boolean = { true }) {
        var now = 0L
        var admissions = 0
        var tool: VoiceDelegationToolCall? = null
        val sent = mutableListOf<JsonObject>()
        val reasoned = mutableListOf<VoiceReasoningInput>()
        val client = VoiceLiveClientCoordinator(VoiceCallIdentity("reasoning", 1),
            { tool = it; admissions++; VoiceDelegationDispatch.Accepted("msg_one") }, { true }, { now },
            reason = { _, input -> reasoned += input }, codingCurrent = codingCurrent)
        fun settle() {
            client.receive(json.parseToJsonElement("""{"type":"session.input_transcript.delta","event_id":"input","delta":"Hello","start_ms":100,"end_ms":200}""").jsonObject)
            client.receive(json.parseToJsonElement("""{"type":"session.delegation.created","event_id":"event","offset_ms":300,"delegation":{"id":"delegation","type":"delegation","target":"client"}}""").jsonObject)
            now = 500
            client.tick()
        }
    }

    private fun reject(block: () -> Unit) {
        try { block(); fail("Must reject malformed/ambiguous output") }
        catch (e: AssertionError) { throw e }
        catch (_: Exception) { }
    }
}
