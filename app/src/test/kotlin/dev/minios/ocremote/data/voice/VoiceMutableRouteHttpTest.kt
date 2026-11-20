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

/** Actual V2 wire adapters with offline responses, no provider or OpenCode process. */
class VoiceMutableRouteHttpTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val connection = ServerConnection("https://fixture.invalid", null)
    private val revision = ServerConnectionSnapshot(true, true, 1, 1)
    private fun model(id: String) = buildJsonObject {
        put("id", id); put("providerID", "provider"); put("variant", "default")
    }
    private fun original() = buildJsonObject {
        put("id", "ses_original"); put("projectID", "project"); put("agent", "agent-a")
        put("model", model("model-a"))
        putJsonObject("location") { put("directory", "/repo") }
        putJsonObject("time") { put("created", 1); put("busy", 2); put("idle", 3) }
    }
    private fun envelope(data: JsonElement) = FixtureResponse(buildJsonObject { put("data", data) }.toString())
    private suspend fun rejected(reason: VoiceDelegationFailure.Reason, operation: suspend () -> Unit) {
        try { operation(); fail("Expected immutable identity or scratch route rejection") }
        catch (failure: VoiceDelegationFailure) { assertEquals(reason, failure.reason) }
    }

    @Test fun codingObservationAllowsOnlyMutableModelAndAgentWhileNewAdmissionStillRequiresFreshSnapshot() = runBlocking {
        ServerProtocolRegistry.clear()
        var session = original()
        val engine = FixtureEngine { request ->
            assertEquals(HttpMethod.Get, request.method)
            when (request.url.encodedPath) {
                "/api/info" -> FixtureResponse("""{"version":"2.3.0"}""")
                "/api/session/ses_original" -> envelope(session)
                else -> error("No mutation or unrelated lookup")
            }
        }
        V2VoiceDelegationRepository(json, { _, _ -> revision }, voiceEngineFactory(engine)).use { repository ->
            val a = repository.select("server", connection, "/repo", "ses_original")
            session = JsonObject(session + mapOf("agent" to JsonPrimitive("agent-b"), "model" to model("model-b")))
            repository.preflightObservation(a)
            rejected(VoiceDelegationFailure.Reason.TARGET_CHANGED) { repository.preflight(a, false) }
            val b = repository.select("server", connection, "/repo", "ses_original")
            assertEquals("agent-a", a.identity.agent)
            assertEquals(model("model-a"), a.identity.model)
            assertEquals("agent-b", b.identity.agent)
            assertEquals(model("model-b"), b.identity.model)
            repository.preflight(b, false)
            repository.preflightObservation(a)
        }
    }

    @Test fun observationStillRejectsReplacedMovedArchivedAndHelperSessions() = runBlocking {
        val unchanged = original()
        val wrong = listOf(
            JsonObject(unchanged + ("id" to JsonPrimitive("ses_other"))) to VoiceDelegationFailure.Reason.TARGET_CHANGED,
            JsonObject(unchanged + ("projectID" to JsonPrimitive("other-project"))) to VoiceDelegationFailure.Reason.TARGET_CHANGED,
            JsonObject(unchanged + ("location" to buildJsonObject { put("directory", "/moved") })) to VoiceDelegationFailure.Reason.TARGET_CHANGED,
            JsonObject(unchanged + ("time" to buildJsonObject { put("created", 99) })) to VoiceDelegationFailure.Reason.TARGET_CHANGED,
            JsonObject(unchanged + ("time" to buildJsonObject { put("created", 1); put("archived", 99) })) to VoiceDelegationFailure.Reason.TARGET_DELETED,
            JsonObject(unchanged + ("metadata" to buildJsonObject { put("ocRemoteVoiceReasoning", true) })) to VoiceDelegationFailure.Reason.UNSUPPORTED,
        )
        for ((replacement, expected) in wrong) {
            ServerProtocolRegistry.clear()
            var session = unchanged
            val engine = FixtureEngine { request ->
                assertEquals(HttpMethod.Get, request.method)
                when (request.url.encodedPath) {
                    "/api/info" -> FixtureResponse("""{"version":"2.3.0"}""")
                    "/api/session/ses_original" -> envelope(session)
                    else -> error("No other operation")
                }
            }
            V2VoiceDelegationRepository(json, { _, _ -> revision }, voiceEngineFactory(engine)).use { repository ->
                val picked = repository.select("server", connection, "/repo", "ses_original")
                session = replacement
                rejected(expected) { repository.preflightObservation(picked) }
            }
        }
    }

    @Test fun acknowledgedQueuePromptRemainsWaitingUntilProjectedAndNeverBecomesAmbiguousJustForQueueDelivery() = runBlocking {
        ServerProtocolRegistry.clear()
        var session = original()
        var delivery = "queue"
        var inboxSession = "ses_original"
        var projected = false
        var posts = 0
        val engine = FixtureEngine { request ->
            when (request.url.encodedPath) {
                "/api/info" -> FixtureResponse("""{"version":"2.3.0"}""")
                "/api/session/ses_original" -> envelope(session)
                "/api/session/ses_original/prompt" -> {
                    posts++
                    assertEquals(HttpMethod.Post, request.method)
                    assertEquals(JsonPrimitive("queue"), request.jsonBody(json)["delivery"])
                    FixtureResponse("""{"data":{"id":"msg_queue","sessionID":"ses_original","type":"user","delivery":"queue","payload":{"text":"later"}}}""")
                }
                "/api/session/ses_original/message" -> if (!projected) FixtureResponse("""{"data":[],"cursor":{}}""")
                    else FixtureResponse("""{"data":[{"id":"msg_idle","type":"idle","outcome":"succeeded"},{"id":"msg_answer","type":"assistant","time":{"completed":9},"content":[{"type":"text","text":"Queued task result"}]},{"id":"msg_queue","type":"user","text":"later"}],"cursor":{}}""")
                "/api/session/ses_original/inbox" -> envelope(buildJsonArray {
                    add(buildJsonObject {
                        put("id", "msg_queue"); put("sessionID", inboxSession); put("type", "user")
                        put("delivery", delivery); putJsonObject("payload") { put("text", "later") }
                    })
                })
                else -> error("No retry, interrupt, model mutation or fallback")
            }
        }
        V2VoiceDelegationRepository(json, { _, _ -> revision }, voiceEngineFactory(engine)).use { repository ->
            val target = repository.select("server", connection, "/repo", "ses_original")
            repository.admit(target, "msg_queue", "later", "queue")
            session = JsonObject(session + mapOf("agent" to JsonPrimitive("agent-b"), "model" to model("model-b")))
            repository.preflightObservation(target)
            assertSame(VoiceCodingReply.Waiting, repository.reply(target, "msg_queue"))
            delivery = "steer"
            assertSame(VoiceCodingReply.Waiting, repository.reply(target, "msg_queue"))
            delivery = "invalid"
            rejected(VoiceDelegationFailure.Reason.AMBIGUOUS_REPLY) { repository.reply(target, "msg_queue") }
            delivery = "queue"; inboxSession = "ses_other"
            rejected(VoiceDelegationFailure.Reason.AMBIGUOUS_REPLY) { repository.reply(target, "msg_queue") }
            inboxSession = "ses_original"; projected = true
            assertEquals("Queued task result", (repository.reply(target, "msg_queue") as VoiceCodingReply.Final).text)
        }
        assertEquals(1, posts)
    }

    @Test fun linkedReasonerUsesConfirmedHelperIdentityAndStillRejectsChangedHelperRouteBeforeAnotherPrompt() = runBlocking {
        ServerProtocolRegistry.clear()
        var coding = original()
        var scratch: JsonObject? = null
        var prompt: JsonObject? = null
        var helperPosts = 0
        var creates = 0
        val selected = model("explicit-assistant")
        val engine = FixtureEngine { request ->
            val path = request.url.encodedPath
            val helperId = scratch?.get("id")?.jsonPrimitive?.content
            when {
                path == "/api/info" -> FixtureResponse("""{"version":"2.3.0"}""")
                path == "/api/session/ses_original" -> envelope(coding)
                path == "/api/session" && request.method == HttpMethod.Post -> {
                    creates++
                    val body = request.jsonBody(json)
                    assertEquals(selected, body["model"])
                    scratch = JsonObject(body + mapOf("projectID" to JsonPrimitive("project"),
                        "agent" to JsonPrimitive("assistant-agent"),
                        "time" to buildJsonObject { put("created", 20); put("busy", 21); put("idle", 22) }))
                    envelope(requireNotNull(scratch))
                }
                helperId != null && path == "/api/session/" + helperId -> envelope(requireNotNull(scratch))
                helperId != null && path == "/api/session/" + helperId + "/prompt" -> {
                    helperPosts++
                    prompt = request.jsonBody(json)
                    envelope(buildJsonObject {
                        put("id", prompt!!["id"]!!); put("sessionID", helperId); put("type", "user")
                        put("delivery", "steer"); putJsonObject("payload") { put("text", prompt!!["text"]!!) }
                    })
                }
                helperId != null && path == "/api/session/" + helperId + "/message" -> envelope(buildJsonArray {
                    add(buildJsonObject { put("id", "msg_idle"); put("type", "idle"); put("outcome", "succeeded") })
                    add(buildJsonObject {
                        put("id", "msg_answer"); put("type", "assistant")
                        putJsonObject("time") { put("completed", 25) }
                        putJsonArray("content") { add(buildJsonObject { put("type", "text"); put("text", "Selected helper answer") }) }
                    })
                    add(buildJsonObject { put("id", prompt!!["id"]!!); put("type", "user"); put("text", prompt!!["text"]!!) })
                })
                else -> error("No original-session prompt or automatic helper replacement")
            }
        }
        V2VoiceDelegationRepository(json, { _, _ -> revision }, voiceEngineFactory(engine)).use { repository ->
            val target = repository.select("server", connection, "/repo", "ses_original")
            val helper = repository.reasoningSession(target, selected)
            val observer = requireNotNull(helper.observer)
            assertEquals(helper.id, observer.sessionId)
            assertEquals(20L, observer.identity.created)
            assertEquals("assistant-agent", observer.identity.agent)
            assertEquals(selected, observer.identity.model)
            coding = JsonObject(coding + mapOf("agent" to JsonPrimitive("agent-b"), "model" to model("model-b")))
            assertEquals("Selected helper answer", repository.askAssistant(target, helper, "Read existing history"))
            val valid = requireNotNull(scratch)
            scratch = JsonObject(valid + ("model" to model("unexpected-model")))
            try {
                repository.askAssistant(target, helper, "blocked")
                fail("A changed helper route must be rejected before another prompt")
            } catch (failure: VoiceDelegationFailure) {
                assertEquals(VoiceDelegationFailure.Reason.TARGET_CHANGED, failure.reason)
                val validation = requireNotNull(failure.diagnostic.scratchValidation)
                assertEquals(VoiceScratchOperation.GENERATE_READ, validation.operation)
                assertFalse(validation.modelExact)
                assertTrue(validation.idMatch)
            }
            scratch = JsonObject(valid + ("agent" to JsonPrimitive("unexpected-agent")))
            rejected(VoiceDelegationFailure.Reason.TARGET_CHANGED) { repository.askAssistant(target, helper, "blocked") }
        }
        assertEquals(1, creates)
        assertEquals(1, helperPosts)
        assertTrue(engine.requests.none { it.url.encodedPath == "/api/session/ses_original/prompt" })
    }
}
