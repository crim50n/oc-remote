package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.FixtureEngine
import dev.minios.ocremote.data.api.FixtureResponse
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocolRegistry
import dev.minios.ocremote.data.api.jsonBody
import dev.minios.ocremote.data.repository.ServerConnectionSnapshot
import io.ktor.http.*
import kotlinx.coroutines.*
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.writeFully
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class VoiceReasoningHttpTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val connection = ServerConnection("https://coding.example", "Bearer SERVER_ONLY")
    private val revision = ServerConnectionSnapshot(true, true, 1, 1)
    private val model = """{"id":"current-model","providerID":"subscription-route","variant":"high"}"""
    private val session = """{"id":"ses_original","projectID":"project","agent":"build","model":$model,"location":{"directory":"/project"},"time":{"created":1}}"""

    @Test fun serverReasoningCopiesCurrentSessionRefIntoUnlinkedDenyAllScratchNeverMainPrompt() = runBlocking {
        ServerProtocolRegistry.clear()
        var scratch: JsonObject? = null
        var generation = 0
        val engine = FixtureEngine { request ->
            assertEquals("Bearer SERVER_ONLY", request.headers[HttpHeaders.Authorization])
            when {
                request.url.encodedPath == "/api/info" -> FixtureResponse("""{"version":"2.3.0"}""")
                request.url.encodedPath == "/api/session/ses_original" -> FixtureResponse("""{"data":$session}""")
                request.url.encodedPath == "/api/session" -> {
                    val body = request.jsonBody(json)
                    assertNull(body["parentID"])
                    assertEquals(json.parseToJsonElement(model), body["model"])
                    assertEquals(json.parseToJsonElement("""[{"action":"*","resource":"*","effect":"deny"}]"""), body["permissions"])
                    assertEquals("/project", body["location"]!!.jsonObject["directory"]!!.jsonPrimitive.content)
                    scratch = JsonObject(body + ("projectID" to JsonPrimitive("project")) +
                        ("time" to buildJsonObject { put("created", 2) }))
                    FixtureResponse(buildJsonObject { put("data", scratch) }.toString())
                }
                request.url.encodedPath.endsWith("/generate") -> {
                    generation++
                    assertFalse(request.url.encodedPath.contains("ses_original"))
                    val prompt = request.jsonBody(json)["prompt"]!!.jsonPrimitive.content
                    assertTrue(prompt.contains("Hello"))
                    assertTrue(prompt.contains("delegate"))
                    FixtureResponse("""{"data":{"text":"{\"type\":\"answer\",\"text\":\"Hello there\"}"}}""")
                }
                request.method == HttpMethod.Delete ->
                    FixtureResponse("", status = 204)
                scratch?.get("id")?.jsonPrimitive?.content?.let { request.url.encodedPath.endsWith(it) } == true ->
                    FixtureResponse(buildJsonObject { put("data", scratch) }.toString())
                else -> error("No main prompt, auth export, activation, account fallback or tool execution allowed")
            }
        }
        V2VoiceDelegationRepository(json, { _, _ -> revision }, voiceEngineFactory(engine)).use { repository ->
            val target = repository.select("server", connection, "/project", "ses_original")
            val isolated = repository.reasoningSession(target)
            assertEquals(json.parseToJsonElement(model), isolated.model)
            val text = repository.reason(target, isolated,
                VoiceReasoningProtocol(json).serverPrompt(VoiceReasoningInput("Hello", emptyList())))
            assertTrue(VoiceReasoningProtocol(json).serverDecision(text) is VoiceReasoningDecision.Answer)
            repository.closeReasoning(target, isolated)
        }
        assertEquals(1, generation)
        assertTrue(engine.requests.none { it.url.encodedPath.endsWith("/prompt") || "/credential" in it.url.encodedPath })
    }

    @Test fun absentCurrentSessionModelIsUnsupportedNotGlobalOrLastMessageFallback() = runBlocking {
        ServerProtocolRegistry.clear()
        val engine = FixtureEngine { request ->
            when (request.url.encodedPath) {
                "/api/info" -> FixtureResponse("""{"version":"2.3.0"}""")
                "/api/session/ses_original" -> FixtureResponse("""{"data":${session.replace(model, "null")}}""")
                else -> error("Must not create scratch, read stale messages, query defaults or change credentials")
            }
        }
        V2VoiceDelegationRepository(json, { _, _ -> revision }, voiceEngineFactory(engine)).use { repository ->
            val target = repository.select("server", connection, "/project", "ses_original")
            try { repository.reasoningSession(target); fail("Missing current model must fail") }
            catch (e: VoiceDelegationFailure) { assertEquals(VoiceDelegationFailure.Reason.UNSUPPORTED, e.reason) }
        }
        assertTrue(engine.requests.all { it.method == HttpMethod.Get })
    }

    @Test fun modelBearingReadMustMatchExactTargetEvenWhenSurroundingPreflightsReturnOriginal() = runBlocking {
        for (wrong in listOf(
            session.replace("ses_original", "ses_other"),
            session.replace("current-model", "different-model"),
            session.replace("/project", "/elsewhere"),
        )) {
            ServerProtocolRegistry.clear()
            var reads = 0
            val engine = FixtureEngine { request ->
                when (request.url.encodedPath) {
                    "/api/info" -> FixtureResponse("""{"version":"2.3.0"}""")
                    "/api/session/ses_original" -> {
                        // select=A, preflight=A, model-bearing read=B, hypothetical next=A.
                        reads++
                        FixtureResponse("""{"data":${if (reads == 3) wrong else session}}""")
                    }
                    else -> error("A/B/A must fail before scratch creation, generation or any fallback")
                }
            }
            V2VoiceDelegationRepository(json, { _, _ -> revision }, voiceEngineFactory(engine)).use { repository ->
                val target = repository.select("server", connection, "/project", "ses_original")
                try { repository.reasoningSession(target); fail("Middle response identity must be validated") }
                catch (e: VoiceDelegationFailure) { assertEquals(VoiceDelegationFailure.Reason.TARGET_CHANGED, e.reason) }
            }
            assertEquals(3, reads)
            assertTrue(engine.requests.all { it.method == HttpMethod.Get })
        }
    }

    @Test fun reasoningPickerUsesScopedChatCatalogAndDisplayNamesWithoutCredentialsOrDefaultSelection() = runBlocking {
        ServerProtocolRegistry.clear()
        val engine = FixtureEngine { request ->
            when (request.url.encodedPath) {
                "/api/info" -> FixtureResponse("""{"version":"2.3.0"}""")
                "/api/session/ses_original" -> FixtureResponse("""{"data":$session}""")
                "/api/provider" -> {
                    assertEquals("/project", request.headers["x-opencode-directory"])
                    FixtureResponse("""{"data":[{"id":"subscription-route","name":"My provider","activation":"enabled","settings":{"private":"never UI"}},{"id":"disabled","name":"Disabled","activation":"disabled"}]}""")
                }
                "/api/model" -> {
                    assertEquals("chat", request.url.parameters["types"])
                    assertEquals("/project", request.headers["x-opencode-directory"])
                    FixtureResponse("""{"data":[{"id":"current-model","modelID":"native-id","providerID":"subscription-route","name":"Friendly model","enabled":true,"type":"chat"},{"id":"image","providerID":"subscription-route","name":"Image model","enabled":true,"type":"image"},{"id":"off","providerID":"subscription-route","name":"Off","enabled":false}]}""")
                }
                else -> error("No default model, account auth, mutation, generation or voice call is permitted")
            }
        }
        V2VoiceDelegationRepository(json, { _, _ -> revision }, voiceEngineFactory(engine)).use { repository ->
            val target = repository.select("server", connection, "/project", "ses_original")
            val models = repository.reasoningProviders(target)
            assertEquals("My provider", models.single().name)
            assertEquals(setOf("current-model"), models.single().models.keys)
            assertEquals("Friendly model", models.single().models.getValue("current-model").name)
            assertNull(models.single().key)
            assertTrue(models.single().options.isEmpty())
        }
        assertTrue(engine.requests.all { it.method == HttpMethod.Get })
    }

    @Test fun separatePhoneKeyUsesOnlySelectedResponsesModelAndNativeToolNeverAudioOrServerCredential() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals("https://api.openai.com/v1/responses", request.url.toString())
            assertEquals("Bearer REASONING_ONLY", request.headers[HttpHeaders.Authorization])
            val body = request.jsonBody(json)
            assertEquals("explicit-model", body["model"]!!.jsonPrimitive.content)
            assertEquals(JsonPrimitive(false), body["store"])
            assertEquals("delegate", body["tools"]!!.jsonArray.single().jsonObject["name"]!!.jsonPrimitive.content)
            FixtureResponse("""{"status":"completed","output":[{"type":"function_call","status":"completed","name":"delegate","arguments":"{\"text\":\"Inspect only; no changes\"}"}]}""")
        }
        OpenAiPhoneReasoningApi(json, voiceEngineFactory(engine)).use { api ->
            PhoneVoiceKey.fromUserInput("REASONING_ONLY".toCharArray()).use { key ->
                val decision = api.decide(key, "explicit-model", VoiceReasoningInput("Inspect only", emptyList())) { true }
                assertEquals("Inspect only; no changes", (decision as VoiceReasoningDecision.Delegate).text)
            }
        }
        assertEquals(1, engine.requests.size)
    }

    @Test fun phoneAuthFailureNeverRetriesOrFallsBackToAnotherModelSourceOrAccount() = runBlocking {
        val engine = FixtureEngine { FixtureResponse("""{"error":"private"}""", status = 403) }
        OpenAiPhoneReasoningApi(json, voiceEngineFactory(engine)).use { api ->
            PhoneVoiceKey.fromUserInput("REASONING_ONLY".toCharArray()).use { key ->
                try {
                    api.decide(key, "explicit-model", VoiceReasoningInput("hello", emptyList())) { true }
                    fail("Forbidden must not answer or admit coding")
                } catch (e: VoiceDelegationFailure) { assertEquals(VoiceDelegationFailure.Reason.AUTH, e.reason) }
            }
        }
        assertEquals(1, engine.requests.size)
    }

    @Test fun serverResponseReaderCancellationDisposesAnAlreadyEnteredStalledBody() = runBlocking {
        withTimeout(10_000) {
            val body = ByteChannel(autoFlush = true)
            val entered = CompletableDeferred<Unit>()
            val observed = object : ByteReadChannel by body {
                override suspend fun readAvailable(dst: ByteArray, offset: Int, length: Int): Int {
                    entered.complete(Unit)
                    return body.readAvailable(dst, offset, length)
                }
            }
            var published = false
            try {
                body.writeFully("""{"data":""".toByteArray())
                val operation = launch(Dispatchers.Default) {
                    readVoiceServerObject(observed, json)
                    published = true
                }
                entered.await()
                operation.cancelAndJoin()
                assertTrue(operation.isCancelled)
                assertFalse(published)
                assertTrue(body.isClosedForWrite)
            } finally { body.cancel(null) }
        }
    }
}
