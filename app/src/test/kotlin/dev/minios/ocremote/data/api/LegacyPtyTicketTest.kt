package dev.minios.ocremote.data.api

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class LegacyPtyTicketTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val conn = ServerConnection("https://pty.example", "Bearer fixture")

    @Test fun ticketIsIssuedInTheSameDirectoryAndWorkspaceAsTheSocket(): Unit = runBlocking {
        fixtureClient(FixtureEngine { request ->
            assertEquals("/pty/pty_1/connect-token", request.url.encodedPath)
            assertEquals("%2Fproject%2Freports%252Fraw", request.headers["x-opencode-directory"])
            assertNull(request.url.parameters["directory"])
            assertEquals("wrk_1", request.url.parameters["workspace"])
            assertEquals("1", request.headers["x-opencode-ticket"])
            assertEquals("Bearer fixture", request.headers["Authorization"])
            FixtureResponse("""{"ticket":"one-use","expires_in":30}""")
        }, json).use { client ->
            assertEquals("one-use", legacyPtyTicket(client, json, conn, "pty_1", "/project/reports%2Fraw", "wrk_1"))
        }
    }

    @Test fun olderServersMayFallbackButAuthorizationFailureCannot(): Unit = runBlocking {
        fixtureClient(FixtureEngine { request -> if (request.url.encodedPath.endsWith("connect-token")) FixtureResponse(status = 404) else FixtureResponse("{}") }, json).use { client ->
            assertNull(legacyPtyTicket(client, json, conn, "pty_1", null, null))
        }
        for (status in listOf(401, 403, 502)) {
            fixtureClient(FixtureEngine { FixtureResponse(status = status) }, json).use { client ->
                val failure = runCatching { legacyPtyTicket(client, json, conn, "pty_1", null, null) }.exceptionOrNull()
                val actual = if (status == 401) (failure as? ServerAuthenticationException)?.statusCode
                else (failure as? OpenCodeHttpException)?.statusCode
                assertEquals(status, actual)
            }
        }
    }
}
