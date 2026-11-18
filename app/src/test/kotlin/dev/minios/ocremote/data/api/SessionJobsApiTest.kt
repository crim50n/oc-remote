package dev.minios.ocremote.data.api

import dev.minios.ocremote.domain.model.SessionBackgroundResult
import dev.minios.ocremote.ui.screens.sessions.statisticsRange
import io.ktor.http.HttpMethod
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class SessionJobsApiTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val conn = ServerConnection("https://jobs.example", null)

    @Test fun disabledLegacyBackgroundCapabilityNeverSendsMutation() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals(HttpMethod.Get, request.method)
            assertEquals("/experimental/capabilities", request.url.encodedPath)
            FixtureResponse("""{"backgroundSubagents":false}""")
        }
        fixtureClient(engine, json).use { client -> assertEquals(SessionBackgroundResult.UNSUPPORTED, backgroundV1Session(client, json, conn, "s", "/p")) }
        assertEquals(1, engine.requests.size)
    }

    @Test fun legacyBackgroundFalseAcknowledgementMeansNoActiveTask() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals("/p", request.headers["x-opencode-directory"])
            if (request.method == HttpMethod.Get) FixtureResponse("""{"backgroundSubagents":true}""")
            else { assertEquals("/experimental/session/s/background", request.url.encodedPath); FixtureResponse("false") }
        }
        fixtureClient(engine, json).use { client -> assertEquals(SessionBackgroundResult.NO_ACTIVE_TASK, backgroundV1Session(client, json, conn, "s", "/p")) }
    }

    @Test fun outputPaginationUsesAbsoluteByteCursorNotUtf16Length() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals("/api/shell/sh_1/output", request.url.encodedPath)
            assertEquals("4", request.url.parameters["cursor"])
            assertEquals("65536", request.url.parameters["limit"])
            FixtureResponse("""{"data":{"output":"🌍","cursor":8,"size":8,"truncated":false}}""")
        }
        fixtureClient(engine, json).use { client ->
            val output = OpenCodeV2Api(client, json).shellOutput(conn, "/p", "sh_1", 4)
            assertEquals(8L, output.cursor)
            assertEquals("🌍", output.output)
        }
    }

    @Test fun statisticsRangesUseLocalDayBoundariesAcrossDst() {
        val spring = statisticsRange("2026-03-29", "2026-03-30", "Europe/Berlin")
        assertEquals(23L * 60 * 60 * 1000, spring.second!! - spring.first!!)
        val autumn = statisticsRange("2026-10-25", "2026-10-26", "Europe/Berlin")
        assertEquals(25L * 60 * 60 * 1000, autumn.second!! - autumn.first!!)
        try { statisticsRange("2026-10-31", "2026-10-30", "UTC"); fail("Invalid range accepted") }
        catch (_: IllegalArgumentException) { }
    }

    @Test fun statisticsKeepAggregateTokenCountsAboveIntRange() = runBlocking {
        fixtureClient(FixtureEngine { request ->
            assertEquals("p", request.url.parameters["project"])
            assertEquals("UTC", request.url.parameters["timezone"])
            assertEquals("detail", request.url.parameters["tools"])
            FixtureResponse("""{"data":{"range":{"from":0,"to":10},"sessions":1,"subagents":0,"prompts":1,"steps":1,"tokens":{"input":3000000000,"output":2,"reasoning":0,"cache":{"read":0,"write":0}},"cost":0.25,"tools":{"mode":"none"},"activeDays":1,"streak":1,"activity":[],"models":[]}}""")
        }, json).use { client ->
            val stats = OpenCodeV2Api(client, json).sessionStatistics(conn, 0, 10, "p", "UTC")
            assertEquals(3_000_000_002.0, stats.tokens.total, 0.0)
            assertEquals(0.25, stats.cost, 0.0)
        }
    }
}
