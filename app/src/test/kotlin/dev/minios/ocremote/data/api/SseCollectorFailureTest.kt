package dev.minios.ocremote.data.api

import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class SseCollectorFailureTest {
    @Test fun downstreamFailureIsNotSwallowedAsMalformedServerJson() = runBlocking {
        val json = Json { ignoreUnknownKeys = true }
        val conn = ServerConnection("https://sse-collector.example", null)
        fixtureClient(FixtureEngine { request ->
            when (request.url.encodedPath) {
                "/api/info" -> FixtureResponse("""{"version":"2.2.5"}""")
                "/api/event" -> FixtureResponse("data: {\"type\":\"server.connected\",\"data\":{}}\n\n")
                else -> FixtureResponse("{}", 404)
            }
        }, json, withTimeouts = true).use { client ->
            try {
                withTimeout(5_000) {
                    SseClient(client, json).connectToGlobalEvents(conn).collect {
                        throw IllegalStateException("collector failure")
                    }
                }
                fail("Collector failure must propagate")
            } catch (e: IllegalStateException) {
                assertEquals("collector failure", e.message)
            }
        }
    }
}
