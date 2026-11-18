package dev.minios.ocremote.data.api

import io.ktor.http.HttpMethod
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class V224CompatibilityTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val conn = ServerConnection("https://compat.example", null)

    @Test fun capabilitiesRemainUnknownOnOlderServersAndAreNotPermanentlyCached() = runBlocking {
        var info = """{"version":"2.0.30"}"""
        fixtureClient(FixtureEngine { FixtureResponse(info) }, json).use { client ->
            val api = OpenCodeV2Api(client, json)
            assertNull(api.persistentTerminalCapability(conn))
            info = """{"version":"2.2.4","capabilities":{"persistentPty":false}}"""
            assertEquals(false, api.persistentTerminalCapability(conn))
            info = """{"version":"2.2.4","capabilities":{"persistentPty":true}}"""
            assertEquals(true, api.persistentTerminalCapability(conn))
        }
    }

    @Test fun featureForbiddenIsNotReportedAsInvalidServerCredentials() = runBlocking {
        fixtureClient(FixtureEngine { FixtureResponse(status = 403) }, json).use { client ->
            try { OpenCodeV2Api(client, json).skills(conn, null); fail("Forbidden accepted") }
            catch (e: OpenCodeHttpException) { assertEquals(403, e.statusCode) }
        }
        fixtureClient(FixtureEngine { FixtureResponse(status = 401) }, json).use { client ->
            try { OpenCodeV2Api(client, json).skills(conn, null); fail("Unauthenticated accepted") }
            catch (e: ServerAuthenticationException) { assertEquals(401, e.statusCode) }
        }
    }

    @Test fun projectionRetainsExecutionTimesAndToleratesFutureFields() = runBlocking {
        fixtureClient(FixtureEngine { FixtureResponse("""{"data":{"id":"s","time":{"created":1,"updated":2,"busy":3,"idle":4,"viewed":5},"future":{"nested":true}}}""") }, json).use { client ->
            val session = OpenCodeV2Api(client, json).session(conn, "s")
            assertEquals(3L, session.time.busy)
            assertEquals(4L, session.time.idle)
            assertEquals(5L, session.time.viewed)
        }
    }

    @Test fun renamingNullClearsUserTitleWithoutResizingOrClaimingInput() = runBlocking {
        fixtureClient(FixtureEngine { request ->
            assertEquals(HttpMethod.Put, request.method)
            assertEquals(setOf("title"), request.jsonBody(json).keys)
            assertEquals(JsonNull, request.jsonBody(json)["title"])
            FixtureResponse("""{"data":{"id":"pty","sessionID":"s","title":"shell","userTitle":null,"cwd":"/p","status":"running","pid":1,"size":{"cols":80,"rows":24},"output":{"head":0,"tail":1}}}""")
        }, json).use { client ->
            assertNull(OpenCodeV2Api(client, json).renamePersistentTerminal(conn, "pty", null).userTitle)
        }
    }
}
