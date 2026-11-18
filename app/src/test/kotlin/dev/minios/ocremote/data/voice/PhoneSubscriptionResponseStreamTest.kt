package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.FixtureEngine
import dev.minios.ocremote.data.api.FixtureResponse
import dev.minios.ocremote.data.api.V2ResponseLimitException
import dev.minios.ocremote.data.api.jsonBody
import io.ktor.http.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.StringReader

/** Exercise the real HTTP/SSE adapter and native Responses tool loop, without a provider request. */
class PhoneSubscriptionResponseStreamTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val streamHeaders = headersOf(HttpHeaders.ContentType, "text/event-stream; charset=utf-8")
    private val userInput = VoiceReasoningInput("Проверка связи. Прочитай статус сессии.", emptyList(), typed = true)

    private fun answer(text: String) = buildJsonObject {
        put("type", "message"); put("role", "assistant"); put("status", "completed")
        putJsonArray("content") { add(buildJsonObject { put("type", "output_text"); put("text", text) }) }
    }
    private fun reasoning(encrypted: String) = buildJsonObject {
        put("type", "reasoning"); put("id", "rs_fixture"); put("encrypted_content", encrypted)
        putJsonArray("summary") {}
    }
    private fun completed(vararg items: JsonObject) = buildJsonObject {
        put("status", "completed"); put("output", JsonArray(items.toList()))
    }
    private fun event(response: JsonObject, header: String? = null): String =
        (header?.let { "event: $it\n" } ?: "") + "data: " + buildJsonObject {
            put("type", "response.completed"); put("response", response)
        } + "\n\n"

    @Test fun httpToolContinuationPreservesEncryptedReasoningAboveTheAuthenticationLiteralLimit() = runBlocking {
        val encrypted = "ENCRYPTED_FIXTURE_" + "q".repeat(80 * 1024)
        val tool = buildJsonObject {
            put("type", "function_call"); put("status", "completed"); put("namespace", "voice")
            put("name", "session_status"); put("call_id", "status_fixture"); put("arguments", "{}")
        }
        val first = completed(reasoning(encrypted), tool)
        val raw = buildJsonObject { put("type", "response.completed"); put("response", first) }.toString()
        // The old auth parser demonstrably rejects this valid response; its credential budget remains unchanged.
        try { subscriptionJson(json, raw); fail("Authentication literals must remain bounded") }
        catch (_: V2ResponseLimitException) { }
        var requests = 0
        var executions = 0
        val engine = FixtureEngine { request ->
            val body = request.jsonBody(json)
            assertEquals("Bearer fixture-access", request.headers[HttpHeaders.Authorization])
            assertEquals(JsonPrimitive(true), body["stream"])
            assertEquals(JsonPrimitive(false), body["store"])
            val history = body.getValue("input").jsonArray
            if (++requests == 1) {
                val submitted = json.parseToJsonElement(history.single().jsonObject.getValue("content").jsonPrimitive.content).jsonObject
                assertEquals("Проверка связи. Прочитай статус сессии.", submitted.getValue("latestUserUtterance").jsonPrimitive.content)
                assertEquals(JsonPrimitive("typed_user_message"), submitted["inputMode"])
                val intermediate = "data: " + buildJsonObject {
                    put("type", "response.output_item.done"); put("item", reasoning(encrypted))
                } + "\n\n"
                FixtureResponse(intermediate + event(first), headers = streamHeaders)
            } else {
                assertEquals(2, requests)
                val retained = history.map { it.jsonObject }.single { it["type"] == JsonPrimitive("reasoning") }
                assertEquals(encrypted, retained.getValue("encrypted_content").jsonPrimitive.content)
                val result = history.last().jsonObject
                assertEquals(JsonPrimitive("function_call_output"), result["type"])
                assertEquals(JsonPrimitive("status_fixture"), result["call_id"])
                assertEquals("ACTUAL_STATUS_FIXTURE", result.getValue("output").jsonPrimitive.content)
                FixtureResponse(event(completed(answer("Связь работает. Сессия готова."))), headers = streamHeaders)
            }
        }
        PhoneSubscriptionReasoningApi(json, voiceEngineFactory(engine)).use { api ->
            val assistant = VoiceResponsesAssistant(json, { history ->
                api.assistantResponse("fixture-access", "fixture-model", history) { true }
            }, namespace = "voice")
            val result = assistant.run(userInput) { name, arguments ->
                executions++
                assertEquals("session_status", name); assertTrue(arguments.isEmpty())
                "ACTUAL_STATUS_FIXTURE"
            }
            assertEquals("Связь работает. Сессия готова.", result)
        }
        assertEquals(2, requests); assertEquals(1, executions)
    }

    @Test fun genericSseMessageAndEmptyNamesRetainJsonCompletionAndUnicode() = runBlocking {
        for (name in listOf<String?>(null, "", "message", "response.completed")) {
            val engine = FixtureEngine {
                FixtureResponse(event(completed(answer("Да, проверка прошла. ✓")), name), headers = streamHeaders)
            }
            PhoneSubscriptionReasoningApi(json, voiceEngineFactory(engine)).use { api ->
                val result = api.assistantResponse("fixture-access", "fixture-model", JsonArray(emptyList())) { true }
                assertEquals("Да, проверка прошла. ✓", result.getValue("output").jsonArray.single().jsonObject
                    .getValue("content").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content)
            }
            assertEquals(1, engine.requests.size)
        }
    }

    @Test fun missingContentTypeStillParsesCompleteSubscriptionSseThroughTheHttpAdapter() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals("text/event-stream", request.headers[HttpHeaders.Accept])
            FixtureResponse(event(completed(answer("Проверка связи прошла."))), headers = Headers.Empty)
        }
        var actions = 0
        PhoneSubscriptionReasoningApi(json, voiceEngineFactory(engine)).use { api ->
            val assistant = VoiceResponsesAssistant(json, { history ->
                api.assistantResponse("fixture-access", "fixture-model", history) { true }
            }, namespace = "voice")
            val result = assistant.run(userInput) { _, _ -> actions++; "Unexpected tool" }
            assertEquals("Проверка связи прошла.", result)
        }
        assertEquals(0, actions)
        assertEquals(1, engine.requests.size)
    }

    @Test fun missingContentTypeCannotTurnMalformedNonSseOrUnfinishedToolsIntoSuccess() = runBlocking {
        val tool = buildJsonObject {
            put("type", "function_call"); put("namespace", "voice"); put("name", "delegate")
            put("status", "completed"); put("call_id", "must_not_execute")
            put("arguments", "{\"text\":\"PRIVATE_TASK\"}")
        }
        val itemWithoutCompletion = "data: " + buildJsonObject {
            put("type", "response.output_item.done"); put("output_index", 0); put("item", tool)
        } + "\n\n"
        val deltaWithoutCompletion = "data: " + buildJsonObject {
            put("type", "response.function_call_arguments.delta"); put("delta", "PRIVATE_PARTIAL")
        } + "\n\n"
        val bodies = listOf(
            "data: {bad PRIVATE_BODY}\n\n" to PhoneSubscriptionFailure.Kind.PROTOCOL,
            "<html>PRIVATE_NOT_SSE</html>\n\n" to PhoneSubscriptionFailure.Kind.INTERRUPTED,
            completed(tool).toString() + "\n\n" to PhoneSubscriptionFailure.Kind.INTERRUPTED,
            "" to PhoneSubscriptionFailure.Kind.INTERRUPTED,
            deltaWithoutCompletion to PhoneSubscriptionFailure.Kind.INTERRUPTED,
            itemWithoutCompletion to PhoneSubscriptionFailure.Kind.INTERRUPTED,
            event(completed(tool)).trimEnd() to PhoneSubscriptionFailure.Kind.INTERRUPTED,
        )
        for ((body, expected) in bodies) {
            val engine = FixtureEngine { FixtureResponse(body, headers = Headers.Empty) }
            var actions = 0
            PhoneSubscriptionReasoningApi(json, voiceEngineFactory(engine)).use { api ->
                val assistant = VoiceResponsesAssistant(json, { history ->
                    api.assistantResponse("fixture-access", "fixture-model", history) { true }
                }, namespace = "voice")
                try {
                    assistant.run(userInput) { _, _ -> actions++; "Unexpected tool" }
                    fail("A completed SSE response is still required without a media-type header")
                } catch (error: PhoneSubscriptionFailure) {
                    assertEquals(expected, error.kind)
                    assertEquals(200, error.status)
                    assertFalse(error.diagnostic.orEmpty().contains("PRIVATE_"))
                }
            }
            assertEquals(0, actions)
            assertEquals(1, engine.requests.size)
        }
    }

    @Test fun oversizedOpaqueContentIsRejectedBeforeAnyToolExecutesAndKeepsHttpStage() = runBlocking {
        val tool = buildJsonObject {
            put("type", "function_call"); put("status", "completed"); put("namespace", "voice")
            put("name", "delegate"); put("call_id", "not_admitted"); put("arguments", "{\"text\":\"Do not run\"}")
        }
        val engine = FixtureEngine {
            FixtureResponse(event(completed(reasoning("q".repeat(128 * 1024 + 1)), tool)), headers = streamHeaders)
        }
        PhoneSubscriptionReasoningApi(json, voiceEngineFactory(engine)).use { api ->
            val assistant = VoiceResponsesAssistant(json, { history ->
                api.assistantResponse("fixture-access", "fixture-model", history) { true }
            }, namespace = "voice")
            try { assistant.run(userInput) { _, _ -> fail("Oversized response must not execute a tool"); "" }; fail("Limit required") }
            catch (error: PhoneSubscriptionFailure) {
                assertEquals(PhoneSubscriptionFailure.Kind.PROTOCOL, error.kind)
                assertEquals(PhoneSubscriptionStage.RESPONSE_EVENT, error.stage)
                assertEquals(200, error.status)
                assertEquals("response_limit_exceeded", error.code)
                assertTrue(error.diagnostic.orEmpty().contains("V2ResponseLimitException"))
                assertNull(error.cause)
            }
        }
        assertEquals(1, engine.requests.size)
    }

    @Test fun partialDeltaThenEofNeverExecutesAndRetainsInterruption() = runBlocking {
        val partial = "data: " + buildJsonObject {
            put("type", "response.function_call_arguments.delta"); put("delta", "PRIVATE_PARTIAL_TASK")
        } + "\n\n"
        val engine = FixtureEngine { FixtureResponse(partial, headers = streamHeaders) }
        PhoneSubscriptionReasoningApi(json, voiceEngineFactory(engine)).use { api ->
            val assistant = VoiceResponsesAssistant(json, { history ->
                api.assistantResponse("fixture-access", "fixture-model", history) { true }
            }, namespace = "voice")
            try { assistant.run(userInput) { _, _ -> fail("Partial tool must not execute"); "" }; fail("Completion required") }
            catch (error: PhoneSubscriptionFailure) {
                assertEquals(PhoneSubscriptionFailure.Kind.INTERRUPTED, error.kind)
                assertEquals(PhoneSubscriptionStage.RESPONSE_STREAM, error.stage)
                assertEquals(200, error.status)
                assertFalse(error.diagnostic.orEmpty().contains("PRIVATE_PARTIAL_TASK"))
            }
        }
        assertEquals(1, engine.requests.size)
    }

    @Test fun headersAndNamedEventMismatchRemainDistinctWithoutRetainingResponseContents() = runBlocking {
        for ((body, headers, expected) in listOf(
            Triple("PRIVATE_BODY", headersOf(HttpHeaders.ContentType, "application/json"),
                PhoneSubscriptionStage.RESPONSE_HEADERS),
            Triple(event(completed(answer("PRIVATE_BODY")), "response.failed"), streamHeaders,
                PhoneSubscriptionStage.RESPONSE_EVENT),
            Triple("data: {bad PRIVATE_BODY}\n\n", streamHeaders, PhoneSubscriptionStage.RESPONSE_EVENT),
        )) {
            val engine = FixtureEngine { FixtureResponse(body, headers = headers) }
            PhoneSubscriptionReasoningApi(json, voiceEngineFactory(engine)).use { api ->
                try { api.assistantResponse("fixture-access", "fixture-model", JsonArray(emptyList())) { true }; fail("Invalid response") }
                catch (error: PhoneSubscriptionFailure) {
                    assertEquals(PhoneSubscriptionFailure.Kind.PROTOCOL, error.kind)
                    assertEquals(200, error.status); assertEquals(expected, error.stage)
                    val diagnostic = voiceDiagnostic(error)
                    assertEquals(VoiceFault.PROTOCOL, diagnostic.fault)
                    assertEquals(expected, diagnostic.subscriptionStage)
                    assertEquals(PhoneSubscriptionFailure.Kind.PROTOCOL, diagnostic.subscriptionKind)
                    assertFalse((error.diagnostic.orEmpty() + diagnostic.fields()).contains("PRIVATE_BODY"))
                    assertNull(error.cause)
                }
            }
            assertEquals(1, engine.requests.size)
        }
    }

    @Test fun cancellationIsNeverRelabeledAsAProtocolFailure() {
        val cancel = CancellationException("PRIVATE_CANCEL")
        val reader = object : StringReader("") { override fun read(): Int = throw cancel }
        PhoneSubscriptionReasoningApi(json).use { api ->
            try { api.readResponse(reader); fail("Canceled stream") }
            catch (error: CancellationException) { assertSame(cancel, error) }
        }
    }
}
