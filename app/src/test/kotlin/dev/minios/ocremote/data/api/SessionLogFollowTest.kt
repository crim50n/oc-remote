package dev.minios.ocremote.data.api

import dev.minios.ocremote.domain.model.SessionLogPage
import io.ktor.http.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class SessionLogFollowTest {
    private val json = Json { ignoreUnknownKeys = true }
    private fun event(sequence: Long, aggregate: String = "s") = """{"id":"evt_$sequence","type":"session.renamed","created":1,"durable":{"aggregateID":"$aggregate","seq":$sequence},"data":{"title":"Fixture"}}"""

    @Test fun replayWatermarkDoesNotEndLiveStreamAndBecomesReconnectCursor() = runBlocking {
        val body = listOf(event(1), """{"type":"log.synced","aggregateID":"s","seq":2}""", event(3)).joinToString("") { "data: $it\n\n" }
        val engine = FixtureEngine { request ->
            assertEquals("true", request.url.parameters["follow"])
            assertEquals("0", request.url.parameters["after"])
            FixtureResponse(body, headers = headersOf(HttpHeaders.ContentType, "text/event-stream"))
        }
        val updates = mutableListOf<SessionLogPage.Update>()
        fixtureClient(engine, json, withTimeouts = true).use { client ->
            try { followV2SessionLog(client, json, ServerConnection("https://log.example", null), "s", 0) { updates += it }; fail("EOF must request reconnection") }
            catch (_: java.io.IOException) { }
        }
        assertEquals(listOf(1L, 2L, 3L), updates.map { it.cursor })
        assertEquals(listOf(1L, 3L), updates.mapNotNull { it.entry?.sequence })
        assertTrue(updates[1].synced)
    }

    @Test fun reconnectRejectsDuplicateOrForeignAggregateWithoutAdvancingCursor() {
        val cursor = SessionLogCursor("s", 5)
        for (frame in listOf(event(5), event(6, "other"), """{"type":"log.synced","aggregateID":"s","seq":4}""")) {
            try { cursor.accept(json, frame); fail("Invalid log transition accepted") }
            catch (_: IllegalStateException) { assertEquals(5L, cursor.cursor) }
        }
        assertEquals(6L, cursor.accept(json, event(6)).cursor)
    }
}
