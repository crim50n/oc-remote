package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.FixtureEngine
import dev.minios.ocremote.data.api.FixtureResponse
import dev.minios.ocremote.data.api.jsonBody
import io.ktor.http.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.StringReader

class PhoneSubscriptionReasoningTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val completed = """{"status":"completed","output":[{"type":"message","role":"assistant","status":"completed","content":[{"type":"output_text","text":"Hello"}]}]}"""
    private val delegate = """{"status":"completed","output":[{"type":"function_call","status":"completed","call_id":"call_1","namespace":"voice","name":"delegate","arguments":"{\"text\":\"Inspect this session read-only; no changes\"}"}]}"""
    private fun event(response: String) = """data: {"type":"response.completed","response":$response}""" + "\n\n"
    private fun api() = PhoneSubscriptionReasoningApi(json)

    @Test fun subscriptionRequestUsesSupportedNamespaceStreamingAndExplicitHistoryWithoutForbiddenFields() {
        api().use {
            val body = it.request("entitled-slug", VoiceReasoningInput("current", listOf(
                VoiceLiveClientProtocol.Event.Transcript("ref", false, "prior answer", 0, 100),
            )))
            assertEquals(JsonPrimitive(false), body["store"])
            assertEquals(JsonPrimitive(true), body["stream"])
            assertEquals("entitled-slug", body["model"]!!.jsonPrimitive.content)
            assertEquals(2, body["input"]!!.jsonArray.size)
            assertEquals("prior answer", body["input"]!!.jsonArray.first().jsonObject["content"]!!.jsonPrimitive.content)
            assertTrue(listOf("previous_response_id", "max_output_tokens", "temperature", "metadata", "conversation",
                "background", "prompt").none { key -> key in body })
            val namespace = body["tools"]!!.jsonArray.single().jsonObject
            assertEquals("namespace", namespace["type"]!!.jsonPrimitive.content)
            assertEquals("voice", namespace["name"]!!.jsonPrimitive.content)
            assertEquals("delegate", namespace["tools"]!!.jsonArray.single().jsonObject["name"]!!.jsonPrimitive.content)
        }
    }

    @Test fun successfulTerminalAnswerAndNamespacedToolAreDisjoint() {
        api().use {
            assertEquals("Hello", (it.readStream(StringReader(event(completed))) as VoiceReasoningDecision.Answer).text)
            assertEquals("Inspect this session read-only; no changes",
                (it.readStream(StringReader(event(delegate))) as VoiceReasoningDecision.Delegate).text)
        }
    }

    @Test fun partialToolAndDoneMarkerCannotInvokeCodingOrClaimCompletion() {
        api().use { adapter ->
            for (text in listOf(
                """data: {"type":"response.function_call_arguments.delta","delta":"delegate"}""" + "\n\n",
                "data: [DONE]\n\n",
                event(delegate).trimEnd(),
            )) {
                try { adapter.readStream(StringReader(text)); fail("Missing completed event must fail") }
                catch (e: PhoneSubscriptionFailure) { assertEquals(PhoneSubscriptionFailure.Kind.INTERRUPTED, e.kind) }
            }
        }
    }

    @Test fun terminalFailureIncompleteAndTransportInterruptionHaveDistinctOutcomes() {
        api().use { adapter ->
            for ((type, kind) in listOf("response.failed" to PhoneSubscriptionFailure.Kind.FAILED,
                "response.incomplete" to PhoneSubscriptionFailure.Kind.INCOMPLETE,
                "error" to PhoneSubscriptionFailure.Kind.FAILED)) {
                try { adapter.readStream(StringReader("""data: {"type":"$type"}""" + "\n\n")); fail("Terminal is not success") }
                catch (e: PhoneSubscriptionFailure) { assertEquals(kind, e.kind) }
            }
        }
    }

    @Test fun rejectsWrongNamespaceUnknownToolsMixedOutputAndOversizedStreams() {
        api().use { adapter ->
            for (root in listOf(delegate.replace("\"voice\"", "\"other\""),
                delegate.replace("\"delegate\"", "\"shell\""),
                delegate.replace("\"completed\"", "\"incomplete\""),
                delegate.replace("]}", """,{"type":"message","status":"completed"}]}"""))) {
                try { adapter.readStream(StringReader(event(root))); fail("Ambiguous tool execution must fail") }
                catch (_: Exception) { }
            }
            try { adapter.readStream(StringReader("data: " + "x".repeat(256 * 1024 + 1))); fail("Bound must reject") }
            catch (error: PhoneSubscriptionFailure) {
                assertEquals(PhoneSubscriptionFailure.Kind.PROTOCOL, error.kind)
                assertEquals(PhoneSubscriptionStage.RESPONSE_STREAM, error.stage)
            }
        }
    }

    @Test fun httpAdapterOnlyUsesPublicEndpointSelectedBearerAndDoesNotRetryOrUseAudio() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals("https://api.openai.com/v1/responses", request.url.toString())
            assertEquals("Bearer subscription-only", request.headers[HttpHeaders.Authorization])
            assertEquals("account-model", request.jsonBody(json)["model"]!!.jsonPrimitive.content)
            FixtureResponse(event(delegate), headers = headersOf(HttpHeaders.ContentType, "text/event-stream"))
        }
        PhoneSubscriptionReasoningApi(json, voiceEngineFactory(engine)).use {
            assertTrue(it.decide("subscription-only", "account-model", VoiceReasoningInput("inspect only", emptyList())) { true }
                is VoiceReasoningDecision.Delegate)
        }
        assertEquals(1, engine.requests.size)
    }
}
