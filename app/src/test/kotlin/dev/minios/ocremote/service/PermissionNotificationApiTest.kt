package dev.minios.ocremote.service

import dev.minios.ocremote.data.api.FixtureEngine
import dev.minios.ocremote.data.api.FixtureResponse
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.fixtureClient
import dev.minios.ocremote.data.api.jsonBody
import io.ktor.http.HttpMethod
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class PermissionNotificationApiTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val conn = ServerConnection("https://permissions.example", "Bearer fixture-only")

    @Test fun v1ButtonsPreserveReplyAndDirectoryWorkspaceAuthScope() = runBlocking {
        for (decision in PermissionNotificationDecision.entries) {
            val engine = FixtureEngine { request ->
                assertEquals(HttpMethod.Post, request.method)
                assertEquals("/permission/per_shared/reply", request.url.encodedPath)
                assertEquals("Bearer fixture-only", request.headers["Authorization"])
                assertEquals("/project", request.headers["x-opencode-directory"])
                assertEquals("/project", request.url.parameters["directory"])
                assertEquals("workspace-a", request.url.parameters["workspace"])
                assertEquals(setOf("reply"), request.jsonBody(json).keys)
                assertEquals(decision.wireValue, request.jsonBody(json)["reply"]!!.jsonPrimitive.content)
                FixtureResponse("true")
            }
            fixtureClient(engine, json).use { client ->
                assertTrue(PermissionNotificationApi(client, json).reply(conn, permissionRecord(conn = conn), decision))
            }
            assertEquals(1, engine.requests.size)
        }
    }

    @Test fun v2ButtonsPreserveDecisionAndPinnedSessionWithoutRequestIdRelookup() = runBlocking {
        for (decision in PermissionNotificationDecision.entries) {
            val engine = FixtureEngine { request ->
                assertEquals(HttpMethod.Post, request.method)
                assertEquals("/api/session/ses_shared/permission/per_shared/reply", request.url.encodedPath)
                assertEquals("Bearer fixture-only", request.headers["Authorization"])
                assertNull(request.url.parameters["workspace"])
                assertEquals(setOf("decision"), request.jsonBody(json).keys)
                assertEquals(decision.wireValue, request.jsonBody(json)["decision"]!!.jsonPrimitive.content)
                FixtureResponse("", 204)
            }
            fixtureClient(engine, json).use { client ->
                assertTrue(PermissionNotificationApi(client, json).reply(conn, permissionRecord(protocol = "V2", conn = conn), decision))
            }
            assertEquals(1, engine.requests.size)
        }
    }

    @Test fun errorsAreNotAcknowledgementsAndNoAutomaticPostRetryOccurs() = runBlocking {
        for (protocol in listOf("V1", "V2")) {
            val engine = FixtureEngine { FixtureResponse("{}", 503) }
            fixtureClient(engine, json).use { client ->
                val result = runCatching { PermissionNotificationApi(client, json).reply(conn,
                    permissionRecord(protocol = protocol, conn = conn), PermissionNotificationDecision.ALWAYS) }
                assertTrue(result.isFailure || result.getOrNull() == false)
            }
            assertEquals(1, engine.requests.size)
        }
    }

    @Test fun pendingReadPreservesScopeAndOnlyASuccessfulEmptyListMeansResolved() = runBlocking {
        var status = 200
        val engine = FixtureEngine { request ->
            assertEquals(HttpMethod.Get, request.method)
            assertEquals("/permission", request.url.encodedPath)
            assertEquals("Bearer fixture-only", request.headers["Authorization"])
            assertEquals("/project", request.headers["x-opencode-directory"])
            assertEquals("/project", request.url.parameters["directory"])
            assertEquals("workspace-a", request.url.parameters["workspace"])
            FixtureResponse("[]", status)
        }
        fixtureClient(engine, json).use { client ->
            val api = PermissionNotificationApi(client, json)
            val record = permissionRecord(conn = conn)
            assertTrue(api.pending(conn, record).isEmpty())
            for (failure in listOf(401, 403, 404, 503)) {
                status = failure
                assertTrue(runCatching { api.pending(conn, record) }.isFailure)
            }
        }
    }
}
