package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.FixtureEngine
import dev.minios.ocremote.data.api.FixtureResponse
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocolRegistry
import dev.minios.ocremote.data.api.jsonBody
import dev.minios.ocremote.data.repository.ServerConnectionSnapshot
import io.ktor.http.HttpMethod
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** Offline HTTP fixtures: the server assistant has an actual helper identity, never a made-up user session. */
class V2VoiceReasoningServerScopeTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val connection = ServerConnection("https://fixture.invalid", "Bearer SERVER_FIXTURE")
    private val revision = ServerConnectionSnapshot(true, true, 3, 4)
    private val selected = buildJsonObject { put("id", "chosen-model"); put("providerID", "chosen-provider") }
    private fun scope() = VoiceReasoningServerScope("server", connection, "/project", revision, "project")

    private inner class Fixture {
        var currentRevision = revision
        var helper: JsonObject? = null
        var prompt: JsonObject? = null
        var replaced = false
        var delivery = "steer"
        val engine = FixtureEngine { request ->
            val path = request.url.encodedPath
            assertEquals("Bearer SERVER_FIXTURE", request.headers["Authorization"])
            if (path != "/api/info") assertEquals("/project", request.headers["x-opencode-directory"])
            val id = helper?.get("id")?.jsonPrimitive?.content
            when {
                path == "/api/info" -> FixtureResponse("""{"version":"2.3.0"}""")
                path == "/api/session" && request.method == HttpMethod.Post -> {
                    assertNull(helper)
                    val body = request.jsonBody(json)
                    assertNull(body["parentID"])
                    assertEquals(JsonPrimitive(true), body["metadata"]!!.jsonObject["ocRemoteVoiceReasoning"])
                    assertEquals(voiceReasoningRequestModel(selected), body["model"])
                    helper = JsonObject(body + mapOf("projectID" to JsonPrimitive("project"),
                        "time" to buildJsonObject { put("created", 101); put("busy", 102); put("idle", 103) }))
                    envelope(requireNotNull(helper))
                }
                id != null && path == "/api/session/" + id && request.method == HttpMethod.Get -> {
                    val value = requireNotNull(helper)
                    envelope(if (replaced) JsonObject(value + ("time" to buildJsonObject { put("created", 999) })) else value)
                }
                id != null && path == "/api/session/" + id + "/prompt" -> {
                    assertEquals(HttpMethod.Post, request.method)
                    assertNull(prompt)
                    prompt = request.jsonBody(json)
                    assertEquals(JsonPrimitive("steer"), prompt!!["delivery"])
                    envelope(buildJsonObject {
                        put("id", prompt!!["id"]!!); put("sessionID", id); put("type", "user")
                        put("delivery", delivery)
                        putJsonObject("payload") { put("text", prompt!!["text"]!!) }
                    })
                }
                id != null && path == "/api/session/" + id + "/message" -> {
                    assertEquals(HttpMethod.Get, request.method)
                    envelope(buildJsonArray {
                        add(buildJsonObject { put("id", "msg_idle"); put("type", "idle"); put("outcome", "succeeded") })
                        add(buildJsonObject {
                            put("id", "msg_answer"); put("type", "assistant")
                            putJsonObject("time") { put("completed", 105) }
                            putJsonArray("content") { add(buildJsonObject { put("type", "text"); put("text", "Helper answer") }) }
                        })
                        add(buildJsonObject { put("id", prompt!!["id"]!!); put("type", "user"); put("text", prompt!!["text"]!!) })
                    })
                }
                id != null && path == "/api/session/" + id && request.method == HttpMethod.Delete -> envelope(JsonPrimitive(true))
                id != null && path == "/api/session/" + id + "/interrupt" && request.method == HttpMethod.Post -> envelope(JsonPrimitive(true))
                else -> error("No existing user session, project mutation, account or fallback endpoint is authorized: " + path)
            }
        }
        private fun envelope(data: JsonElement) = FixtureResponse(buildJsonObject { put("data", data) }.toString())
        fun repository() = V2VoiceDelegationRepository(json, { _, _ -> currentRevision }, voiceEngineFactory(engine))
    }

    @Test fun serverOnlyAssistantCreatesReadsPromptsAndCleansOnlyItsActualIsolatedHelper() = runBlocking {
        ServerProtocolRegistry.clear()
        val fixture = Fixture()
        val scope = scope()
        fixture.repository().use { repository ->
            val helper = repository.reasoningSession(scope, selected, "voice_" + "a".repeat(24))
            val observer = requireNotNull(helper.observer)
            assertEquals(helper.id, observer.sessionId)
            assertEquals(101L, observer.identity.created)
            assertEquals("project", observer.identity.projectId)
            assertEquals("/project", observer.directory)
            assertEquals("Helper answer", repository.askAssistant(scope, helper, "Read saved sessions"))
            repository.stopAssistant(scope, helper)
            repository.closeReasoning(scope, helper)
            assertFalse(scope.toString().contains("SERVER_FIXTURE"))
            assertFalse(helper.toString().contains("chosen-provider"))
            assertTrue(fixture.engine.requests.filter { it.url.encodedPath.startsWith("/api/session/") }
                .all { it.url.encodedPath.startsWith("/api/session/" + helper.id) })
        }
        assertEquals(1, fixture.engine.requests.count { it.method == HttpMethod.Post && it.url.encodedPath == "/api/session" })
        assertEquals(1, fixture.engine.requests.count { it.url.encodedPath.endsWith("/prompt") })
    }

    @Test fun helperIdentityReplacementAndCrossServerOwnershipCannotAuthorizeAnotherPrompt() = runBlocking {
        ServerProtocolRegistry.clear()
        val fixture = Fixture()
        fixture.repository().use { repository ->
            val helper = repository.reasoningSession(scope(), selected)
            val before = fixture.engine.requests.size
            val other = VoiceReasoningServerScope("other", connection, "/project", revision, "project")
            rejected(VoiceDelegationFailure.Reason.STALE_SCOPE) { repository.askAssistant(other, helper, "blocked") }
            assertEquals(before, fixture.engine.requests.size)
            fixture.replaced = true
            rejected(VoiceDelegationFailure.Reason.TARGET_CHANGED) { repository.askAssistant(scope(), helper, "blocked") }
            assertNull(fixture.prompt)
        }
    }

    @Test fun retiredServerScopeCannotCreateAndWrongDeliveryAckIsNotReplayed() = runBlocking {
        ServerProtocolRegistry.clear()
        val fixture = Fixture()
        fixture.repository().use { repository ->
            fixture.currentRevision = revision.copy(configurationRevision = 99)
            rejected(VoiceDelegationFailure.Reason.STALE_SCOPE) { repository.reasoningSession(scope(), selected) }
            assertTrue(fixture.engine.requests.isEmpty())
            fixture.currentRevision = revision
            val helper = repository.reasoningSession(scope(), selected)
            fixture.delivery = "queue"
            rejected(VoiceDelegationFailure.Reason.UNCERTAIN_ADMISSION) { repository.askAssistant(scope(), helper, "one request") }
            assertEquals(1, fixture.engine.requests.count { it.url.encodedPath.endsWith("/prompt") })
            assertTrue(fixture.engine.requests.none { it.url.encodedPath.endsWith("/message") })
        }
    }

    @Test fun serverProjectCatalogNeverSelectsOrCreatesAUserSession() = runBlocking {
        ServerProtocolRegistry.clear()
        val engine = FixtureEngine { request ->
            assertEquals(HttpMethod.Get, request.method)
            when (request.url.encodedPath) {
                "/api/info" -> FixtureResponse("""{"version":"2.3.0"}""")
                "/api/provider" -> FixtureResponse("""{"data":[{"id":"chosen-provider","name":"Chosen","activation":"enabled","settings":{"secret":"omit"}},{"id":"off","activation":"disabled"}]}""")
                "/api/model" -> {
                    assertEquals("chat", request.url.parameters["types"])
                    assertEquals("/project", request.headers["x-opencode-directory"])
                    FixtureResponse("""{"data":[{"id":"chosen-model","providerID":"chosen-provider","name":"Chosen model","enabled":true,"type":"chat"},{"id":"image","providerID":"chosen-provider","enabled":true,"type":"image"}]}""")
                }
                else -> error("A server-only catalog must not borrow or create a session")
            }
        }
        V2VoiceDelegationRepository(json, { _, _ -> revision }, voiceEngineFactory(engine)).use { repository ->
            val providers = repository.reasoningProviders(scope())
            assertEquals("chosen-provider", providers.single().id)
            assertEquals(setOf("chosen-model"), providers.single().models.keys)
            assertNull(providers.single().key)
            assertTrue(providers.single().options.isEmpty())
        }
    }

    private suspend fun rejected(reason: VoiceDelegationFailure.Reason, operation: suspend () -> Unit) {
        try { operation(); fail("Expected exact scope or admission rejection") }
        catch (error: VoiceDelegationFailure) { assertEquals(reason, error.reason) }
    }
}
