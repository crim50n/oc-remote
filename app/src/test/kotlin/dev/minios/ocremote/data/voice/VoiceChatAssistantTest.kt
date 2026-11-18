package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.FixtureEngine
import dev.minios.ocremote.data.api.FixtureResponse
import dev.minios.ocremote.data.api.jsonBody
import io.ktor.http.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class VoiceChatAssistantTest {
    private val json = Json { ignoreUnknownKeys = true }
    private fun response(content: String?, tool: Boolean = false) = buildJsonObject {
        putJsonArray("choices") { add(buildJsonObject {
            put("finish_reason", if (tool) "tool_calls" else "stop")
            putJsonObject("message") {
                put("role", "assistant"); put("content", content?.let(::JsonPrimitive) ?: JsonNull)
                if (tool) {
                    put("reasoning_content", "Private continuation metadata")
                    putJsonArray("tool_calls") { add(buildJsonObject {
                        put("id", "call_history"); put("type", "function")
                        putJsonObject("function") { put("name", "read_session"); put("arguments", "{\"cursor\":null}") }
                    }) }
                }
            }
        }) }
    }

    @Test fun compatibleProviderOwnKeyAndModelCompleteReadToolRoundTripWithoutOpenaiRequest() = runBlocking {
        var calls = 0
        val engine = FixtureEngine { request ->
            assertEquals("other-provider.example", request.url.host)
            assertEquals("/v1/chat/completions", request.url.encodedPath)
            assertEquals("Bearer OTHER_PROVIDER_KEY", request.headers[HttpHeaders.Authorization])
            assertNull(request.headers["x-opencode-directory"])
            val body = request.jsonBody(json)
            assertEquals(JsonPrimitive("vendor/text-model"), body["model"])
            val messages = body["messages"]!!.jsonArray
            assertEquals(JsonPrimitive("system"), messages.first().jsonObject["role"])
            if (++calls == 1) FixtureResponse(response("Reading history", true).toString())
            else {
                assertEquals(JsonPrimitive("tool"), messages.last().jsonObject["role"])
                assertEquals(JsonPrimitive("call_history"), messages.last().jsonObject["tool_call_id"])
                assertTrue(messages.last().jsonObject["content"]!!.jsonPrimitive.content.contains("731"))
                val previous = messages[messages.size - 2].jsonObject
                assertEquals(JsonPrimitive("Private continuation metadata"), previous["reasoning_content"])
                assertEquals(1, previous.getValue("tool_calls").jsonArray.size)
                FixtureResponse(response("Verified 731 tests.").toString())
            }
        }
        PhoneVoiceKey.fromUserInput("OTHER_PROVIDER_KEY".toCharArray()).use { key ->
            OpenAiPhoneReasoningApi(json, voiceEngineFactory(engine)).use { api ->
                val backend = VoiceChatAssistant(json) { input ->
                    api.assistantChatResponse(key, "vendor/text-model", "https://other-provider.example/v1", input) { true }
                }
                val answer = backend.run(VoiceReasoningInput("Analyze session", emptyList())) { name, _ ->
                    assertEquals("read_session", name); "Count: 731"
                }
                assertEquals("Verified 731 tests.", answer)
                assertFalse(answer.contains("Private"))
                assertEquals(2, calls)
            }
        }
    }

    @Test fun endpointAndDialectHaveIndependentCredentialRealmsAndNormalizeOnlySyntax() {
        assertEquals("https://api.example/v1", normalizedVoiceTextEndpoint("https://api.example/v1/"))
        val original = endpointKeyScope(OPENAI_TEXT_ENDPOINT, VoiceTextProtocol.RESPONSES)
        assertNotEquals(original, endpointKeyScope("https://api.example/v1", VoiceTextProtocol.RESPONSES))
        assertNotEquals(original, endpointKeyScope(OPENAI_TEXT_ENDPOINT, VoiceTextProtocol.CHAT_COMPLETIONS))
        assertNotEquals(original, endpointKeyScope("https://api.openai.com/other", VoiceTextProtocol.RESPONSES))
        for (unsafe in listOf("http://api.example/v1", "https://user:pass@api.example/v1", "https://api.example/v1?token=x", "https://api.example/v1#fragment")) {
            try { normalizedVoiceTextEndpoint(unsafe); fail("Unsafe endpoint accepted") }
            catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun compatibleProviderHttpFailureIsNotRetriedOrMovedToAnotherEndpoint() = runBlocking {
        val engine = FixtureEngine { FixtureResponse("{}", 307, headersOf(HttpHeaders.Location, "https://elsewhere.example/")) }
        PhoneVoiceKey.fromUserInput("OTHER_PROVIDER_KEY".toCharArray()).use { key ->
            OpenAiPhoneReasoningApi(json, voiceEngineFactory(engine)).use { api ->
                try { api.assistantChatResponse(key, "chosen", "https://api.example/v1", JsonArray(emptyList())) { true }; fail("Redirect") }
                catch (_: VoiceDelegationFailure) { }
            }
        }
        assertEquals(1, engine.requests.size)
    }

    @Test fun incompleteChatResultCannotBeReportedAsSuccessOrRunTools() = runBlocking {
        val incomplete = response("partial").toMutableMap()
        incomplete["choices"] = buildJsonArray { add(buildJsonObject {
            put("finish_reason", "length"); putJsonObject("message") { put("role", "assistant"); put("content", "partial") }
        }) }
        val backend = VoiceChatAssistant(json) { JsonObject(incomplete) }
        try { backend.run(VoiceReasoningInput("Question", emptyList())) { _, _ -> error("No tool") }; fail("Incomplete") }
        catch (_: IllegalArgumentException) { }
    }
}
