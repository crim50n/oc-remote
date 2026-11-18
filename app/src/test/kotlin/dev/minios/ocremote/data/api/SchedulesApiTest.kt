package dev.minios.ocremote.data.api

import dev.minios.ocremote.ui.screens.sessions.scheduleRequest
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SchedulesApiTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test fun requestUsesPublicWhenShapeAndPreservesConditionalLimits() {
        val body = scheduleRequest(json, "Task", "Prompt", "cron", "0 9 * * 1-5", "Europe/Berlin",
            """{"if":{"run":"test -f ready"},"ends":{"times":3}}""")
        assertEquals("Europe/Berlin", body["when"]!!.jsonObject["tz"]!!.jsonPrimitive.content)
        assertEquals("0 9 * * 1-5", body["when"]!!.jsonObject["cron"]!!.jsonPrimitive.content)
        assertNull(body["when"]!!.jsonObject["type"])
        assertNull(body["action"])
        assertEquals(3, body["ends"]!!.jsonObject["times"]!!.jsonPrimitive.int)
    }

    @Test fun conditionalUntilMayUseServerDefaultPollingWithoutWhen() {
        val body = scheduleRequest(json, "", "Prompt", "in", "", "", """{"until":{"code":"return false"}}""")
        assertNull(body["when"])
        for (advanced in listOf("""{"sessionID":"other"}""", """{"until":true}""", "[]")) {
            try { scheduleRequest(json, "", "Prompt", "in", "", "", advanced); fail("Invalid extras accepted") }
            catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun creationCannotOverrideOwningSessionAndUsesUntypedPublicRequest() = runBlocking {
        val engine = FixtureEngine { request ->
            val body = request.jsonBody(json)
            assertEquals("/api/experimental/schedule", request.url.encodedPath)
            assertEquals("s", body["sessionID"]!!.jsonPrimitive.content)
            assertEquals("5 minutes", body["when"]!!.jsonObject["every"]!!.jsonPrimitive.content)
            assertNull(body["action"])
            FixtureResponse("""{"data":{"id":"sch_1","sessionID":"s","when":{"type":"every","every":"5 minutes"},"tz":"UTC","status":"active","action":{"type":"prompt","prompt":"Check"},"runCount":0}}""")
        }
        fixtureClient(engine, json).use { client ->
            val request = scheduleRequest(json, "", "Check", "every", "5 minutes", "", "")
            val result = OpenCodeV2Api(client, json).createSchedule(ServerConnection("https://fixture.example", null), "s", request)
            assertEquals("active", result.status)
        }
    }
}
