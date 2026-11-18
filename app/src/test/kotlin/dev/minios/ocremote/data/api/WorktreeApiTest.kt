package dev.minios.ocremote.data.api

import dev.minios.ocremote.domain.model.Project
import io.ktor.http.HttpMethod
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.boolean
import org.junit.Assert.*
import org.junit.Test

class WorktreeApiTest {
    @Test fun sessionReloadIncludesWorktreeScopes() {
        val projects = listOf(Project(id = "p", worktree = "/project", sandboxes = listOf("/other", "/other")))
        assertEquals(listOf("/project", "/other"), sessionCheckoutScopes(false, projects))
        assertEquals(listOf<String?>(null), sessionCheckoutScopes(true, projects))
        assertEquals(listOf<String?>(null), sessionCheckoutScopes(false, emptyList()))
    }
    private val json = Json { ignoreUnknownKeys = true }
    private val conn = ServerConnection("https://worktree.example", "Bearer fixture")
    private val project = Project(id = "p1", worktree = "/project")

    @Test fun legacyMoveUsesRootControlPlaneAndExplicitChangeTransfer() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals("/experimental/control-plane/move-session", request.url.encodedPath)
            val body = request.jsonBody(json)
            assertEquals("s", body["sessionID"]!!.jsonPrimitive.content)
            assertEquals("/other", body["destination"]!!.jsonObject["directory"]!!.jsonPrimitive.content)
            assertEquals(false, body["moveChanges"]!!.jsonPrimitive.boolean)
            assertNull(body["delivery"])
            FixtureResponse("", 204)
        }
        fixtureClient(engine, json).use { client -> moveV1Session(client, conn, "s", "/other") }
        assertTrue(supportsV1SessionMove("1.19.5"))
        assertFalse(supportsV1SessionMove("1.18.0"))
        assertFalse(supportsV1SessionMove("dev"))
    }

    @Test fun v1UsesDirectoryScopeAndStringInventory() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals("/experimental/worktree", request.url.encodedPath)
            assertEquals("/project", request.headers["x-opencode-directory"])
            assertEquals("Bearer fixture", request.headers["Authorization"])
            if (request.method == HttpMethod.Get) FixtureResponse("""["/worktrees/one"]""")
            else {
                assertEquals("feature", request.jsonBody(json)["name"]!!.jsonPrimitive.content)
                assertNull(request.jsonBody(json)["projectID"])
                FixtureResponse("""{"directory":"/worktrees/feature","name":"feature","branch":"opencode/feature"}""")
            }
        }
        fixtureClient(engine, json).use { client ->
            val api = WorktreeApi(client, json)
            assertEquals("/worktrees/one", api.list(conn, project, false).single().directory)
            assertEquals("opencode/feature", api.create(conn, project, false, "feature").branch)
        }
    }

    @Test fun v2UsesProjectIdAndRawResponses() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals("/api/worktree", request.url.encodedPath)
            when (request.method) {
                HttpMethod.Get -> {
                    assertEquals("p1", request.url.parameters["projectID"])
                    FixtureResponse("""[{"directory":"/worktrees/one","strategy":"git"}]""")
                }
                HttpMethod.Post -> {
                    assertEquals("p1", request.jsonBody(json)["projectID"]!!.jsonPrimitive.content)
                    FixtureResponse("""{"directory":"/worktrees/two"}""")
                }
                else -> {
                    assertEquals("false", request.jsonBody(json)["force"]!!.jsonPrimitive.content)
                    FixtureResponse("", 204)
                }
            }
        }
        fixtureClient(engine, json).use { client ->
            val api = WorktreeApi(client, json)
            assertEquals("git", api.list(conn, project, true).single().strategy)
            assertEquals("/worktrees/two", api.create(conn, project, true, "two").directory)
            api.remove(conn, project, true, "/worktrees/two")
        }
    }

    @Test fun v2MoveQueuesRequestWithoutPretendingMoveHasFinished() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals(HttpMethod.Post, request.method)
            assertEquals("/api/session/s1/move", request.url.encodedPath)
            assertEquals("/worktrees/one", request.jsonBody(json)["directory"]!!.jsonPrimitive.content)
            assertEquals("queue", request.jsonBody(json)["delivery"]!!.jsonPrimitive.content)
            FixtureResponse("", 204)
        }
        fixtureClient(engine, json).use { client -> OpenCodeV2Api(client, json).moveSession(conn, "s1", "/worktrees/one") }
        assertEquals(1, engine.requests.size)
    }

    @Test fun canonicalProjectDirectoryCannotBeRemoved() = runBlocking {
        val engine = FixtureEngine { error("Must not send a delete request") }
        fixtureClient(engine, json).use { client ->
            try { WorktreeApi(client, json).remove(conn, project, true, "/project/"); fail("Root accepted") }
            catch (_: IllegalArgumentException) { }
        }
        assertTrue(engine.requests.isEmpty())
    }

    @Test fun windowsRootCannotBeRemovedWithDifferentSlashesAndCase() = runBlocking {
        val engine = FixtureEngine { error("Must not send a delete request") }
        fixtureClient(engine, json).use { client ->
            try { WorktreeApi(client, json).remove(conn, Project(id = "p", worktree = "C:\\Project"), true, "c:/project/"); fail("Root accepted") }
            catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun removalFailureDoesNotRetryWithForce() = runBlocking {
        val engine = FixtureEngine {
            FixtureResponse("""{"name":"WorktreeError","data":{"message":"Local changes require force","forceRequired":true}}""", 400)
        }
        fixtureClient(engine, json).use { client ->
            try { WorktreeApi(client, json).remove(conn, project, true, "/other"); fail("Failure ignored") }
            catch (e: IllegalStateException) { assertEquals("Local changes require force", e.message) }
        }
        assertEquals(1, engine.requests.size)
    }

    @Test fun v1RemovalUsesItsOwnPayloadAndRequiresTrueResponse() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals(HttpMethod.Delete, request.method)
            assertEquals("/experimental/worktree", request.url.encodedPath)
            assertEquals(setOf("directory"), request.jsonBody(json).keys)
            FixtureResponse("false")
        }
        fixtureClient(engine, json).use { client ->
            try { WorktreeApi(client, json).remove(conn, project, false, "/other"); fail("False response accepted") }
            catch (_: IllegalStateException) { }
        }
    }

    @Test fun v2RefreshRequestsDiscoveryForSelectedProject() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals(HttpMethod.Post, request.method)
            assertEquals("/api/worktree/refresh", request.url.encodedPath)
            assertEquals("p1", request.jsonBody(json)["projectID"]!!.jsonPrimitive.content)
            FixtureResponse("", 204)
        }
        fixtureClient(engine, json).use { client -> WorktreeApi(client, json).refresh(conn, project) }
    }

    @Test fun extendedCreationPreservesServerPathsAndBranch() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals(HttpMethod.Post, request.method)
            val body = request.jsonBody(json)
            assertEquals("feature/test", body["branch"]!!.jsonPrimitive.content)
            assertEquals("/checkouts/source", body["from"]!!.jsonPrimitive.content)
            assertEquals("/worktrees", body["directory"]!!.jsonPrimitive.content)
            assertNull(body["name"])
            FixtureResponse("""{"directory":"/worktrees/generated"}""")
        }
        fixtureClient(engine, json).use { client ->
            WorktreeApi(client, json).create(conn, project, true, " ", "feature/test", "/checkouts/source", "/worktrees")
            try {
                WorktreeApi(client, json).create(conn, project, false, "", "feature/test")
                fail("V1 accepted unsupported options")
            } catch (_: IllegalArgumentException) { }
        }
        assertEquals(1, engine.requests.size)
    }

    @Test fun legacyResetIsScopedAndRequiresPositiveAcknowledgement() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals(HttpMethod.Post, request.method)
            assertEquals("/experimental/worktree/reset", request.url.encodedPath)
            assertEquals("/project", request.headers["x-opencode-directory"])
            assertEquals("/worktrees/one", request.jsonBody(json)["directory"]!!.jsonPrimitive.content)
            FixtureResponse("false")
        }
        fixtureClient(engine, json).use { client ->
            val api = WorktreeApi(client, json)
            try { api.reset(conn, project, "/project/"); fail("Root reset accepted") }
            catch (_: IllegalArgumentException) { }
            try { api.reset(conn, Project(id = "p", worktree = "C:\\Project"), "c:/project/"); fail("Windows root reset accepted") }
            catch (_: IllegalArgumentException) { }
            try { api.reset(conn, project, "/worktrees/one"); fail("False acknowledgement accepted") }
            catch (_: IllegalStateException) { }
        }
        assertEquals(1, engine.requests.size)
    }
}
