package dev.minios.ocremote.data.api

import io.ktor.http.HttpMethod
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class LegacyWorkspacesApiTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val conn = ServerConnection("https://workspace.example", "Bearer fixture")

    @Test fun scopedInventoryAcceptsNullableBranchAndDirectory(): Unit = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals("/project", request.url.parameters["directory"])
            assertEquals("wrk_source", request.url.parameters["workspace"])
            assertEquals("Bearer fixture", request.headers["Authorization"])
            FixtureResponse("""[{"id":"wrk_remote","type":"remote","name":"Remote","branch":null,"directory":null,"projectID":"p","timeUsed":1}]""")
        }
        fixtureClient(engine, json).use { client ->
            val entry = LegacyWorkspacesApi(client, json).list(conn, "/project", "wrk_source").single()
            assertNull(entry.branch); assertNull(entry.directory)
        }
    }

    @Test fun createUsesCallerAttemptIdAndLeavesProjectInferenceToServer(): Unit = runBlocking {
        fixtureClient(FixtureEngine { request ->
            assertEquals(HttpMethod.Post, request.method)
            val body = request.jsonBody(json)
            assertEquals("wrk_attempt", body["id"]!!.jsonPrimitive.content)
            assertEquals("worktree", body["type"]!!.jsonPrimitive.content)
            assertEquals(JsonNull, body["branch"])
            assertNull(body["projectID"])
            FixtureResponse("""{"id":"wrk_attempt","type":"worktree","name":"Generated","projectID":"p","directory":"/worktree","timeUsed":1}""")
        }, json).use { client ->
            assertEquals("wrk_attempt", LegacyWorkspacesApi(client, json).create(conn, "/project", null, "wrk_attempt", "worktree", null, JsonNull).id)
        }
    }

    @Test fun detachUsesNullableIdAndExplicitCopyChoice(): Unit = runBlocking {
        fixtureClient(FixtureEngine { request ->
            assertEquals("/experimental/workspace/warp", request.url.encodedPath)
            assertEquals("wrk_source", request.url.parameters["workspace"])
            assertEquals(JsonNull, request.jsonBody(json)["id"])
            assertEquals(JsonPrimitive(false), request.jsonBody(json)["copyChanges"])
            assertNull(request.jsonBody(json)["workspaceID"])
            FixtureResponse("", 204)
        }, json).use { client -> LegacyWorkspacesApi(client, json).warp(conn, "/project", "wrk_source", "s", null, false) }
    }
}
