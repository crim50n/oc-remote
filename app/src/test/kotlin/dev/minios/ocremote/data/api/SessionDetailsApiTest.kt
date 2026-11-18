package dev.minios.ocremote.data.api

import io.ktor.http.HttpMethod
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SessionDetailsApiTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val conn = ServerConnection("https://details.example", null)

    @Test fun instructionEntriesKeepJsonValuesAndEnforceKeysAndUtf8Budget() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals("/api/experimental/session/s/instructions/entries/fixture.key", request.url.encodedPath)
            assertEquals(JsonPrimitive(true), request.jsonBody(json)["value"]!!.jsonObject["enabled"])
            FixtureResponse("", 204)
        }
        fixtureClient(engine, json).use { client ->
            val api = OpenCodeV2Api(client, json)
            api.putInstruction(conn, "s", "fixture.key", buildJsonObject { put("enabled", true) })
            for ((key, value) in listOf("../escape" to JsonPrimitive("test"), "valid" to JsonPrimitive("€".repeat(90_000)))) {
                try { api.putInstruction(conn, "s", key, value); fail("Invalid entry accepted") }
                catch (_: IllegalArgumentException) { }
            }
        }
        assertEquals(1, engine.requests.size)
    }

    @Test fun missingGoalPluginIsNormalButOtherRpcFailuresRemainErrors() = runBlocking {
        var kind = "rpc.unavailable"
        val engine = FixtureEngine { request ->
            assertEquals("/api/rpc/opencode.goal/get", request.url.encodedPath)
            assertEquals("/project", request.headers["x-opencode-directory"])
            assertEquals("s", request.jsonBody(json)["input"]!!.jsonObject["sessionID"]!!.jsonPrimitive.content)
            FixtureResponse("""{"type":"$kind","message":"SECRET_FIXTURE_DO_NOT_LOG"}""", 400)
        }
        fixtureClient(engine, json).use { client ->
            val api = OpenCodeV2Api(client, json)
            assertNull(api.sessionGoal(conn, "s", "/project"))
            kind = "rpc.invalid_input"
            try { api.sessionGoal(conn, "s", "/project"); fail("Invalid RPC input hidden") }
            catch (e: OpenCodeHttpException) { assertEquals(kind, e.kind); assertFalse(e.message!!.contains("SECRET_FIXTURE")) }
        }
    }

    @Test fun goalUsesOutputEnvelopeAndNeverCallsMutationMethods() = runBlocking {
        fixtureClient(FixtureEngine { request ->
            assertEquals(HttpMethod.Post, request.method)
            assertTrue(request.url.encodedPath.endsWith("/get"))
            FixtureResponse("""{"output":{"id":"goal","objective":"Finish","status":"paused","reason":"Waiting","rounds":2,"maxRounds":10,"updatedAt":1}}""")
        }, json).use { client ->
            val goal = OpenCodeV2Api(client, json).sessionGoal(conn, "s", "/p")!!
            assertEquals("Finish", goal.objective)
            assertEquals("paused", goal.status)
        }
    }
}
