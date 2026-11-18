package dev.minios.ocremote.data.api

import io.ktor.http.HttpMethod
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class SavedPermissionsApiTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val conn = ServerConnection("https://permissions.example", "Bearer fixture")
    private val permission = """{"id":"psv_1","projectID":"p","action":"bash","resource":"git status*","time":{"created":1,"updated":2}}"""

    @Test fun listsEditsAndRemovesOnlyTheSelectedSavedRule() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals("Bearer fixture", request.headers["Authorization"])
            when (request.method) {
                HttpMethod.Get -> {
                    assertEquals("/api/permission/saved", request.url.encodedPath)
                    assertEquals("p", request.url.parameters["projectID"])
                    FixtureResponse("""{"data":[$permission]}""")
                }
                HttpMethod.Patch -> {
                    assertEquals("/api/permission/saved/psv_1", request.url.encodedPath)
                    assertEquals(setOf("action", "resource"), request.jsonBody(json).keys)
                    assertEquals("git status*", request.jsonBody(json)["resource"]!!.jsonPrimitive.content)
                    FixtureResponse("""{"data":$permission}""")
                }
                else -> { assertEquals("/api/permission/saved/psv_1", request.url.encodedPath); FixtureResponse("", 204) }
            }
        }
        fixtureClient(engine, json).use { client ->
            val api = OpenCodeV2Api(client, json)
            assertEquals("psv_1", api.savedPermissions(conn, "p").single().id)
            assertEquals("bash", api.updateSavedPermission(conn, "psv_1", "bash", "git status*").action)
            api.removeSavedPermission(conn, "psv_1")
        }
    }

    @Test fun duplicateRuleConflictIsNotHiddenOrRetried() = runBlocking {
        val engine = FixtureEngine { FixtureResponse(status = 409) }
        fixtureClient(engine, json).use { client ->
            try { OpenCodeV2Api(client, json).updateSavedPermission(conn, "psv_1", "bash", "*"); fail("Conflict ignored") }
            catch (e: OpenCodeHttpException) { assertEquals(409, e.statusCode) }
        }
        assertEquals(1, engine.requests.size)
    }
}
