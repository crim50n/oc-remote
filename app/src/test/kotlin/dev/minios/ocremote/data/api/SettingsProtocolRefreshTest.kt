package dev.minios.ocremote.data.api

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class SettingsProtocolRefreshTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val conn = ServerConnection("https://settings.example", "Bearer fixture")

    @Before fun reset() = ServerProtocolRegistry.clear()
    @After fun cleanup() = ServerProtocolRegistry.clear()

    @Test fun reconnectProbeBypassesUnexpiredProtocolCache() = runBlocking {
        var modern = false
        var reads = 0
        fixtureClient(FixtureEngine { request ->
            reads++
            assertEquals("Bearer fixture", request.headers["Authorization"])
            when (request.url.encodedPath) {
                "/api/info" -> if (modern) FixtureResponse("""{"version":"2.2.5"}""") else FixtureResponse("{}", 404)
                "/global/health" -> FixtureResponse("""{"healthy":true,"version":"1.19.5"}""")
                else -> error("Unexpected feature request")
            }
        }, json).use { client ->
            assertEquals(ServerProtocol.V1, ServerProtocolRegistry.resolve(client, json, conn))
            modern = true
            assertEquals(ServerProtocol.V1, ServerProtocolRegistry.resolve(client, json, conn))
            assertEquals(2, reads)
            assertEquals(ServerProtocol.V2, ServerProtocolRegistry.resolve(client, json, conn, refresh = true))
            assertEquals(3, reads)
            assertEquals(ServerProtocol.V2, ServerProtocolRegistry.knownProtocol(conn))
            assertNull(ServerProtocolRegistry.knownProtocol(conn.copy(authHeader = "Bearer changed")))
        }
    }

    @Test fun retiredProbeCannotWarmOfflineCache() = runBlocking {
        var current = true
        fixtureClient(FixtureEngine {
            current = false
            FixtureResponse("""{"version":"2.2.5"}""")
        }, json).use { client ->
            try {
                ServerProtocolRegistry.resolve(client, json, conn, refresh = true, current = { current })
                fail("Retired result accepted")
            } catch (_: CancellationException) { }
            assertNull(ServerProtocolRegistry.knownProtocol(conn))
        }
    }

    @Test fun failedRefreshRetainsLastConfirmedProtocolRatherThanGuessingV1() = runBlocking {
        var failed = false
        fixtureClient(FixtureEngine {
            if (failed) FixtureResponse("{}", 503) else FixtureResponse("""{"version":"2.2.5"}""")
        }, json).use { client ->
            assertEquals(ServerProtocol.V2, ServerProtocolRegistry.resolve(client, json, conn))
            failed = true
            try {
                ServerProtocolRegistry.resolve(client, json, conn, refresh = true)
                fail("Outage accepted as protocol")
            } catch (_: ServerHealthHttpException) { }
            assertEquals(ServerProtocol.V2, ServerProtocolRegistry.knownProtocol(conn))
        }
    }
}
