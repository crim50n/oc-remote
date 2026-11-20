package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.FixtureEngine
import dev.minios.ocremote.data.api.FixtureResponse
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocolRegistry
import dev.minios.ocremote.data.api.jsonBody
import dev.minios.ocremote.data.repository.ServerConnectionSnapshot
import io.ktor.http.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** Real call lease, subscription HTTP/SSE and V2 read tools; only transport/storage are fixtures. */
class VoiceSubscriptionSessionReadTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun tool(name: String, callId: String, arguments: JsonObject) = buildJsonObject {
        put("type", "function_call"); put("status", "completed"); put("namespace", "voice")
        put("name", name); put("call_id", callId); put("arguments", arguments.toString())
    }

    private fun completed(item: JsonObject): FixtureResponse {
        val event = buildJsonObject {
            put("type", "response.completed")
            putJsonObject("response") {
                put("status", "completed"); putJsonArray("output") { add(item) }
            }
        }
        // The documented direct subscription route may return SSE without a Content-Type header.
        return FixtureResponse("data: " + event + "\n\n", headers = Headers.Empty)
    }

    @Test fun subscriptionLeaseLazilyReadsStatusAndHistoryFromTheOriginalServerAndSession() = runBlocking {
        exerciseLazyOriginal(checkRecreated = false)
    }

    @Test fun lazyOriginalWithoutEagerAddressPinsFirstIdentityAndRejectsRecreatedSession() = runBlocking {
        exerciseLazyOriginal(checkRecreated = true)
    }

    private suspend fun exerciseLazyOriginal(checkRecreated: Boolean) {
        val now = 1_800_000_000_000L
        val serverId = "original-server"
        val sessionId = "ses_original"
        val directory = "/original/project"
        val connection = ServerConnection("https://original.example", "Bearer ORIGINAL_CODING_FIXTURE")
        val revision = ServerConnectionSnapshot(true, true, 7, 13)
        val input = "Что подключено в чате? Прочитай статус и последнюю реплику."
        val historyText = "История исходной сессии: проверка связи завершена."
        val answer = "Подключена исходная сессия. В последней реплике проверка связи завершена."
        var session = """{"id":"ses_original","title":"Original chat","projectID":"prj_original","agent":"build","model":{"id":"original-code-model","providerID":"original-provider"},"location":{"directory":"/original/project"},"time":{"created":11,"busy":12,"idle":13}}"""
        val resolutions = AtomicInteger()
        val subscriptionRequests = AtomicInteger()
        val codingEngine = FixtureEngine { request ->
            assertEquals("original.example", request.url.host)
            assertEquals("Bearer ORIGINAL_CODING_FIXTURE", request.headers[HttpHeaders.Authorization])
            assertEquals("Read tools must never create sessions or submit prompts", HttpMethod.Get, request.method)
            if (request.url.encodedPath != "/api/info")
                assertEquals(directory, request.headers["x-opencode-directory"])
            when (request.url.encodedPath) {
                "/api/info" -> FixtureResponse("""{"version":"2.2.5"}""")
                "/api/session/ses_original" -> FixtureResponse("""{"data":""" + session + "}")
                "/api/permission/request", "/api/form" -> FixtureResponse("""{"data":[]}""")
                "/api/session/ses_original/message" -> {
                    assertEquals("desc", request.url.parameters["order"])
                    assertEquals("8", request.url.parameters["limit"])
                    FixtureResponse(buildJsonObject {
                        putJsonArray("data") { add(buildJsonObject {
                            put("id", "msg_original_answer"); put("type", "assistant")
                            putJsonArray("content") { add(buildJsonObject {
                                put("type", "text"); put("text", historyText)
                            }) }
                        }) }
                        putJsonObject("cursor") { put("next", "original_older_page") }
                    }.toString())
                }
                else -> error("Unexpected coding endpoint: " + request.url.encodedPath)
            }
        }
        val subscriptionEngine = FixtureEngine { request ->
            assertEquals("api.openai.com", request.url.host)
            assertEquals("/v1/responses", request.url.encodedPath)
            assertEquals(HttpMethod.Post, request.method)
            assertEquals("Bearer SUBSCRIPTION_ACCESS_FIXTURE", request.headers[HttpHeaders.Authorization])
            assertNull(request.headers["x-opencode-directory"])
            val body = request.jsonBody(json)
            assertEquals(JsonPrimitive("chosen-subscription-model"), body["model"])
            assertEquals(JsonPrimitive(true), body["stream"])
            assertEquals(JsonPrimitive(false), body["store"])
            assertFalse(body.toString().contains("ORIGINAL_CODING_FIXTURE"))
            val namespace = body.getValue("tools").jsonArray.single().jsonObject
            assertEquals(JsonPrimitive("voice"), namespace["name"])
            val tools = namespace.getValue("tools").jsonArray
                .map { it.jsonObject.getValue("name").jsonPrimitive.content }.toSet()
            assertEquals(VoiceAssistantProtocol.tools.map { it.getValue("name").jsonPrimitive.content }.toSet(), tools)
            assertTrue(tools.containsAll(setOf("session_status", "read_session", "delegate", "list_requests")))
            assertFalse(tools.contains("shell"))
            val history = body.getValue("input").jsonArray
            val outputs = history.map { it.jsonObject }
                .filter { it["type"] == JsonPrimitive("function_call_output") }
            when (subscriptionRequests.incrementAndGet()) {
                1 -> {
                    assertTrue("Opening the phone lease must not access OpenCode", codingEngine.requests.isEmpty())
                    assertEquals(0, resolutions.get())
                    val submitted = json.parseToJsonElement(history.single().jsonObject
                        .getValue("content").jsonPrimitive.content).jsonObject
                    assertEquals(JsonPrimitive(input), submitted["latestUserUtterance"])
                    assertEquals(JsonPrimitive("typed_user_message"), submitted["inputMode"])
                    completed(tool("session_status", "status_call", buildJsonObject {}))
                }
                2 -> {
                    assertEquals(listOf("status_call"), outputs.map { it.getValue("call_id").jsonPrimitive.content })
                    val status = json.parseToJsonElement(outputs.single().getValue("output").jsonPrimitive.content).jsonObject
                    val facts = status.getValue("session").jsonObject
                    assertEquals(JsonPrimitive(serverId), facts["serverID"])
                    assertEquals(JsonPrimitive(sessionId), facts["sessionID"])
                    assertEquals(JsonPrimitive(directory), facts["directory"])
                    assertEquals(JsonPrimitive("original-code-model"), facts.getValue("codingRoute").jsonObject["id"])
                    assertEquals(JsonPrimitive("original-provider"), facts.getValue("codingRoute").jsonObject["providerID"])
                    assertEquals(JsonPrimitive(0), status["pendingPermissions"])
                    assertEquals(JsonPrimitive(0), status["pendingQuestions"])
                    assertEquals(1, resolutions.get())
                    assertTrue(codingEngine.requests.none { it.url.encodedPath.endsWith("/message") })
                    completed(tool("read_session", "history_call", buildJsonObject { put("cursor", JsonNull) }))
                }
                3 -> {
                    assertEquals(listOf("status_call", "history_call"),
                        outputs.map { it.getValue("call_id").jsonPrimitive.content })
                    val page = json.parseToJsonElement(outputs.last().getValue("output").jsonPrimitive.content).jsonObject
                    assertEquals(JsonPrimitive(sessionId), page["sessionID"])
                    assertEquals(JsonPrimitive("newest_first"), page["order"])
                    assertEquals(JsonPrimitive(true), page["historyIsPartial"])
                    assertEquals(JsonPrimitive("original_older_page"), page["nextCursor"])
                    val message = page.getValue("messages").jsonArray.single().jsonObject
                    assertEquals(JsonPrimitive("msg_original_answer"), message["id"])
                    assertEquals(JsonPrimitive(historyText), message["text"])
                    assertEquals(2, resolutions.get())
                    completed(buildJsonObject {
                        put("type", "message"); put("role", "assistant"); put("status", "completed")
                        putJsonArray("content") { add(buildJsonObject {
                            put("type", "output_text"); put("text", answer)
                        }) }
                    })
                }
                4 -> {
                    assertTrue(checkRecreated)
                    completed(tool("session_status", "changed_status_call", buildJsonObject {}))
                }
                5 -> {
                    assertTrue(checkRecreated)
                    val output = outputs.last()
                    assertEquals(JsonPrimitive("changed_status_call"), output["call_id"])
                    val failure = json.parseToJsonElement(output.getValue("output").jsonPrimitive.content).jsonObject
                    assertEquals(JsonPrimitive("failed"), failure["status"])
                    assertEquals(JsonPrimitive("target_changed"), failure["reason"])
                    assertNull(failure["session"])
                    assertEquals(3, resolutions.get())
                    completed(buildJsonObject {
                        put("type", "message"); put("role", "assistant"); put("status", "completed")
                        putJsonArray("content") { add(buildJsonObject {
                            put("type", "output_text"); put("text", "Original session identity changed.")
                        }) }
                    })
                }
                else -> error("Unexpected retry or assistant round")
            }
        }
        val records = PhoneSubscriptionRecords(hostId = "fixture-host", accounts = listOf(
            PhoneSubscriptionAccount("chosen-account", "fixture-client", SUBSCRIPTION_ISSUER, "fixture-subject",
                null, PhoneSubscriptionTokens("SUBSCRIPTION_ACCESS_FIXTURE", "REFRESH_FIXTURE", "ID_FIXTURE",
                    setOf(DIRECT_SCOPE), now + 3_600_000, now + 86_400_000, null)),
        ))
        val store = object : PhoneSubscriptionPersistence {
            override fun read() = records
            override fun write(records: PhoneSubscriptionRecords) = error("Fresh fixture must not refresh or persist")
            override fun forget(key: String) = error("No logout requested")
            override fun allow(key: String) = error("No sign-in requested")
            override fun beginRotation(key: String) = error("Fresh fixture must not rotate")
        }
        val accounts = PhoneSubscriptionRepository(store,
            PhoneSubscriptionAuth(json, clientProvider = { error("No OAuth network calls expected") }, now = { now }),
            now = { now })
        val unusedApiEngine = FixtureEngine { error("Subscription must not fall back to an API key") }
        ServerProtocolRegistry.clear()
        try {
            V2VoiceDelegationRepository(json, { actualServer, actualConnection ->
                assertEquals(serverId, actualServer)
                assertEquals(connection, actualConnection)
                revision
            }, voiceEngineFactory(codingEngine)).use { repository ->
                PhoneSubscriptionReasoningApi(json, voiceEngineFactory(subscriptionEngine)).use { subscriptionApi ->
                    OpenAiPhoneReasoningApi(json, voiceEngineFactory(unusedApiEngine)).use { phone ->
                        val lease = VoiceReasoningLease.open(
                            selection = VoiceReasoningSelection(source = VoiceReasoningSource.PHONE_SUBSCRIPTION,
                                subscriptionAccount = "chosen-account",
                                subscriptionModels = mapOf("chosen-account" to "chosen-subscription-model")),
                            target = null, repository = repository, phone = phone, json = json,
                            acquireKey = { error("No API-key acquisition for subscription") }, current = { true },
                            subscription = accounts, subscriptionApi = subscriptionApi,
                            resolveTarget = {
                                resolutions.incrementAndGet()
                                repository.select(serverId, connection, directory, sessionId)
                            }, codingCurrent = { true },
                        )
                        try {
                            assertTrue(codingEngine.requests.isEmpty())
                            val result = withTimeout(15_000) {
                                lease.agent.decide(VoiceReasoningInput(input, emptyList(), typed = true))
                            } as VoiceReasoningDecision.Answer
                            assertEquals(answer, result.text)
                            assertTrue("Answer must be marked as backed by an actual session read", result.sessionBound)
                            if (checkRecreated) {
                                // No eager server/session IDs were supplied. The first explicit resolver
                                // result is still immutable authority for all subsequent original reads.
                                session = session.replace("\"created\":11", "\"created\":99")
                                val refused = withTimeout(15_000) {
                                    lease.agent.decide(VoiceReasoningInput("Read status again", emptyList(), typed = true))
                                } as VoiceReasoningDecision.Answer
                                assertEquals("Original session identity changed.", refused.text)
                                assertFalse("A refused read must not claim a session-backed result", refused.sessionBound)
                            }
                        } finally { lease.close() }
                    }
                }
            }
        } finally { ServerProtocolRegistry.clear() }
        assertEquals(if (checkRecreated) 5 else 3, subscriptionRequests.get())
        assertEquals(if (checkRecreated) 3 else 2, resolutions.get())
        assertEquals(1, codingEngine.requests.count { it.url.encodedPath == "/api/session/ses_original/message" })
        assertTrue(codingEngine.requests.all { it.method == HttpMethod.Get })
        assertTrue(unusedApiEngine.requests.isEmpty())
        assertNull(accounts.state.value.error)
    }
}
