package dev.minios.ocremote.data.api

import io.ktor.http.HttpMethod
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class SessionArchiveApiTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val conn = ServerConnection("https://archive.example", "Bearer fixture")
    private fun session(archived: Boolean) = """{"id":"s1","directory":"/project","time":{"created":1,"updated":2${if (archived) ",\"archived\":123" else ""}}}"""

    @Test fun v1ArchivesWithTimestampAndProjectScope() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals(HttpMethod.Patch, request.method)
            assertEquals("/session/s1", request.url.encodedPath)
            assertEquals("Bearer fixture", request.headers["Authorization"])
            assertEquals("/project", request.headers["x-opencode-directory"])
            assertEquals("123", request.jsonBody(json)["time"]!!.jsonObject["archived"]!!.jsonPrimitive.content)
            FixtureResponse(session(true))
        }
        fixtureClient(engine, json).use { client ->
            assertTrue(archiveV1Session(client, json, conn, "s1", "/project", 123).isArchived)
        }
    }

    @Test fun v1ArchiveListFiltersActiveSessions() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals("/experimental/session", request.url.encodedPath)
            assertEquals("true", request.url.parameters["archived"])
            assertEquals("true", request.url.parameters["roots"])
            FixtureResponse("[${session(false)},${session(true).replace("s1", "s2")}]")
        }
        fixtureClient(engine, json).use { client ->
            assertEquals(listOf("s2"), listV1ArchivedSessions(client, json, conn).map { it.id })
        }
    }

    @Test fun v2RestoresWithBooleanAndReadsAuthoritativeResult() = runBlocking {
        val engine = FixtureEngine { request ->
            if (request.method == HttpMethod.Patch) {
                assertEquals("false", request.jsonBody(json)["archived"]!!.jsonPrimitive.content)
                FixtureResponse("", 204)
            } else FixtureResponse("""{"data":${session(false)}}""")
        }
        fixtureClient(engine, json).use { client ->
            assertFalse(OpenCodeV2Api(client, json).setSessionArchived(conn, "s1", false).isArchived)
        }
        assertEquals(listOf(HttpMethod.Patch, HttpMethod.Get), engine.requests.map { it.method })
    }

    @Test fun v1ArchiveListFollowsPaginationEvenWhenFirstPageContainsOnlyActiveSessions() = runBlocking {
        val engine = FixtureEngine { request ->
            if (request.url.parameters["cursor"] == null) FixtureResponse("[${session(false)}]",
                headers = io.ktor.http.headersOf("x-next-cursor", "2"))
            else {
                assertEquals("2", request.url.parameters["cursor"])
                FixtureResponse("[${session(true)}]")
            }
        }
        fixtureClient(engine, json).use { client ->
            assertEquals(listOf("s1"), listV1ArchivedSessions(client, json, conn).map { it.id })
        }
        assertEquals(2, engine.requests.size)
    }

    @Test fun v2ArchiveFilterUsesCursorPagination() = runBlocking {
        val engine = FixtureEngine { request ->
            if (request.url.parameters["cursor"] == null) {
                assertEquals("true", request.url.parameters["archived"])
                FixtureResponse("""{"data":[${session(true)}],"cursor":{"next":"page2"}}""")
            } else {
                assertEquals("page2", request.url.parameters["cursor"])
                FixtureResponse("""{"data":[${session(true).replace("s1", "s2")}]}""")
            }
        }
        fixtureClient(engine, json).use { client ->
            assertEquals(listOf("s1", "s2"), OpenCodeV2Api(client, json).sessions(conn, archived = true).map { it.id })
        }
    }

    @Test fun v2DoesNotReportSuccessWhenServerIgnoresRestore() = runBlocking {
        val engine = FixtureEngine { request ->
            if (request.method == HttpMethod.Patch) FixtureResponse("", 204)
            else FixtureResponse("""{"data":${session(true)}}""")
        }
        fixtureClient(engine, json).use { client ->
            try {
                OpenCodeV2Api(client, json).setSessionArchived(conn, "s1", false)
                fail("Ignored mutation must not be reported as restored")
            } catch (_: IllegalStateException) { }
        }
    }
}
