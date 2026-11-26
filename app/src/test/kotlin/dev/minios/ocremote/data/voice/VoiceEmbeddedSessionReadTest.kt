package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.FixtureEngine
import dev.minios.ocremote.data.api.FixtureResponse
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocolRegistry
import dev.minios.ocremote.data.repository.ServerConnectionSnapshot
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** The embedded tool lease used by VoiceSessionOwner, against fixture V2 HTTP. */
class VoiceEmbeddedSessionReadTest {
    @Test fun linkedReadsAreLazyReadOnlyAndRejectARecreatedOriginalSession(): Unit = runBlocking {
        val json = Json { ignoreUnknownKeys = true }
        val serverId = "original-server"
        val sessionId = "ses_original"
        val directory = "/original/project"
        val connection = ServerConnection("https://original.example", "Bearer ORIGINAL_CODING_FIXTURE")
        val revision = ServerConnectionSnapshot(true, true, 7, 13)
        val historyText = "История исходной сессии: проверка связи завершена."
        var created = 11
        var resolutions = 0
        val engine = FixtureEngine { request ->
            assertEquals("original.example", request.url.host)
            assertEquals(connection.authHeader, request.headers[HttpHeaders.Authorization])
            assertEquals("Voice reads must never submit a prompt or create a session", HttpMethod.Get, request.method)
            if (request.url.encodedPath != "/api/info") assertEquals(directory, request.headers["x-opencode-directory"])
            when (request.url.encodedPath) {
                "/api/info" -> FixtureResponse("""{"version":"2.2.5"}""")
                "/api/session/$sessionId" -> FixtureResponse(
                    """{"data":{"id":"$sessionId","title":"Original chat","projectID":"prj_original",
                       "agent":"build","model":{"id":"original-code-model","providerID":"original-provider"},
                       "location":{"directory":"$directory"},"time":{"created":$created,"busy":12,"idle":13}}}"""
                )
                "/api/permission/request", "/api/form" -> FixtureResponse("""{"data":[]}""")
                "/api/session/$sessionId/message" -> {
                    assertEquals("desc", request.url.parameters["order"])
                    assertEquals("8", request.url.parameters["limit"])
                    FixtureResponse("""{"data":[{"id":"msg_original_answer","type":"assistant",
                        "content":[{"type":"text","text":"$historyText"}]}],"cursor":{"next":"original_older_page"}}""")
                }
                else -> error("Unexpected coding endpoint: ${request.url.encodedPath}")
            }
        }
        val input = VoiceReasoningInput("Прочитай статус и последнюю реплику.", emptyList(),
            typed = true, requestId = "linked-read")
        ServerProtocolRegistry.clear()
        try {
            withTimeout(15_000) {
                V2VoiceDelegationRepository(json, { actualServer, actualConnection ->
                    assertEquals(serverId, actualServer)
                    assertEquals(connection, actualConnection)
                    revision
                }, voiceEngineFactory(engine)).use { repository ->
                    val lease = VoiceEmbeddedToolLease.open(
                        target = null, repository = repository, json = json, current = { true },
                        resolveTarget = {
                            resolutions++
                            repository.select(serverId, connection, directory, sessionId)
                        }, defaultServerId = serverId, originalSessionId = sessionId,
                        grant = VoiceAssistantGrant(VoiceAssistantScope.APPLICATION),
                    )
                    try {
                        assertTrue(engine.requests.isEmpty())
                        assertEquals(0, resolutions)
                        val status = json.parseToJsonElement(lease.execute("session_status", buildJsonObject {}, input)).jsonObject
                        val facts = status.getValue("session").jsonObject
                        assertEquals(JsonPrimitive(serverId), facts["serverID"])
                        assertEquals(JsonPrimitive(sessionId), facts["sessionID"])
                        assertEquals(JsonPrimitive(directory), facts["directory"])
                        assertEquals(JsonPrimitive("original-code-model"), facts.getValue("codingRoute").jsonObject["id"])
                        assertEquals(JsonPrimitive("original-provider"), facts.getValue("codingRoute").jsonObject["providerID"])
                        assertEquals(JsonPrimitive(0), status["pendingPermissions"])
                        assertEquals(JsonPrimitive(0), status["pendingQuestions"])
                        assertEquals(1, resolutions)
                        assertTrue(engine.requests.none { it.url.encodedPath.endsWith("/message") })

                        val page = json.parseToJsonElement(lease.execute("read_session",
                            buildJsonObject { put("cursor", JsonNull) }, input)).jsonObject
                        assertEquals(JsonPrimitive(sessionId), page["sessionID"])
                        assertEquals(JsonPrimitive("newest_first"), page["order"])
                        assertEquals(JsonPrimitive(true), page["historyIsPartial"])
                        assertEquals(JsonPrimitive("original_older_page"), page["nextCursor"])
                        val message = page.getValue("messages").jsonArray.single().jsonObject
                        assertEquals(JsonPrimitive("msg_original_answer"), message["id"])
                        assertEquals(JsonPrimitive(historyText), message["text"])
                        assertEquals(2, resolutions)

                        // The lazy resolver can still return the same address, but not a different incarnation.
                        created = 99
                        val refused = json.parseToJsonElement(lease.execute("session_status", buildJsonObject {},
                            VoiceReasoningInput(input.utterance, emptyList(), typed = true, requestId = "later-read"))).jsonObject
                        assertEquals(JsonPrimitive("target_changed"), refused["reason"])
                        assertNull(refused["session"])
                        assertEquals(3, resolutions)
                    } finally { lease.close() }
                    val requestsAtClose = engine.requests.size
                    val closed = json.parseToJsonElement(lease.execute("session_status", buildJsonObject {}, input)).jsonObject
                    assertEquals(JsonPrimitive("call_closed"), closed["reason"])
                    assertEquals(requestsAtClose, engine.requests.size)
                }
            }
        } finally { ServerProtocolRegistry.clear() }
        assertEquals(1, engine.requests.count { it.url.encodedPath.endsWith("/message") })
        assertTrue(engine.requests.all { it.method == HttpMethod.Get })
    }
}
