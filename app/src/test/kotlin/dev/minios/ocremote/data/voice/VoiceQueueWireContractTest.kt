package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.FixtureEngine
import dev.minios.ocremote.data.api.FixtureResponse
import dev.minios.ocremote.data.api.OpenCodeV2Api
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.fixtureClient
import dev.minios.ocremote.data.api.jsonBody
import io.ktor.http.HttpMethod
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

/** Ensures queue tools reuse the actual V2 endpoints, not prompt/interrupt/create calls. */
class VoiceQueueWireContractTest {
    @Test fun queueGetPatchDeleteUseOnlyAuditedV2PathsAndNoPromptReplay() = runBlocking {
        val json = Json { ignoreUnknownKeys = true }
        val conn = ServerConnection("https://queue.example", "Bearer FIXTURE_AUTH")
        val visited = mutableListOf<Pair<HttpMethod, String>>()
        val engine = FixtureEngine { request ->
            val path = request.url.encodedPath
            visited += request.method to path
            assertEquals(conn.authHeader, request.headers[HttpHeaders.Authorization])
            assertTrue(path.startsWith("/api/session/ses_target/inbox"))
            assertTrue(request.url.parameters.isEmpty())
            when (request.method to path) {
                HttpMethod.Get to "/api/session/ses_target/inbox" ->
                    FixtureResponse("""{"data":[{"id":"msg_pending","sessionID":"ses_target","type":"user","payload":{"text":"test"},"delivery":"queue","time":{"created":12}}]}""")
                HttpMethod.Patch to "/api/session/ses_target/inbox/msg_pending" -> {
                    val payload = request.jsonBody(json)
                    assertEquals(setOf("delivery"), payload.keys)
                    assertEquals(JsonPrimitive("steer"), payload["delivery"])
                    FixtureResponse("""{"data":true}""")
                }
                HttpMethod.Delete to "/api/session/ses_target/inbox/msg_pending" ->
                    FixtureResponse("""{"data":true}""")
                else -> error("Unsupported path or method")
            }
        }
        val client = fixtureClient(engine, json)
        try {
            val adapter = OpenCodeV2Api(client, json)
            val queued = adapter.inbox(conn, "ses_target")
            assertEquals("msg_pending", queued.single().jsonObject["id"]!!.toString().trim('"'))
            adapter.changeInboxDelivery(conn, "ses_target", "msg_pending", "steer")
            adapter.cancelInbox(conn, "ses_target", "msg_pending")
            assertEquals(listOf(
                HttpMethod.Get to "/api/session/ses_target/inbox",
                HttpMethod.Patch to "/api/session/ses_target/inbox/msg_pending",
                HttpMethod.Delete to "/api/session/ses_target/inbox/msg_pending",
            ), visited)
        } finally { client.close() }
    }
}
