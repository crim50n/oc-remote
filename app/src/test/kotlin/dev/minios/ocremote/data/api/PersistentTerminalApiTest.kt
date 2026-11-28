package dev.minios.ocremote.data.api

import io.ktor.http.*
import io.ktor.websocket.CloseReason
import io.ktor.websocket.DefaultWebSocketSession
import io.ktor.websocket.Frame
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer

class PersistentTerminalApiTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val conn = ServerConnection("https://pty.example", "Bearer fixture")
    private val terminal = """{"id":"pty_1","sessionID":"s","title":"Shell","cwd":"/project","status":"running","pid":12,"size":{"cols":80,"rows":24},"output":{"head":0,"tail":10},"foregroundProcess":"sh"}"""

    @Test fun sessionScopedCreateRequiresExplicitArgsAndEnvironment() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals("/api/experimental/session/s/terminal", request.url.encodedPath)
            if (request.method == HttpMethod.Get) FixtureResponse("""{"data":[$terminal]}""")
            else {
                val body = request.jsonBody(json)
                assertEquals(JsonArray(emptyList()), body["args"])
                assertEquals(JsonObject(emptyMap()), body["env"])
                assertEquals("/project", body["cwd"]!!.jsonPrimitive.content)
                FixtureResponse("""{"data":$terminal}""")
            }
        }
        fixtureClient(engine, json).use { client ->
            val api = OpenCodeV2Api(client, json)
            assertEquals("pty_1", api.persistentTerminals(conn, "s").single().id)
            assertEquals("s", api.createPersistentTerminal(conn, "s", "Shell", "/project").sessionId)
        }
    }

    @Test fun snapshotIncludesVtCheckpointForNativeRestoration() = runBlocking {
        fixtureClient(FixtureEngine { request ->
            assertEquals("/api/experimental/persistent-pty/pty_1/snapshot", request.url.encodedPath)
            FixtureResponse("""{"data":{"info":$terminal,"text":"prompt","checkpoint":"cHJvbXB0","cursor":{"x":6,"y":0}}}""")
        }, json).use { client ->
            assertEquals("prompt", OpenCodeV2Api(client, json).persistentSnapshot(conn, "pty_1").text)
        }
    }

    @Test fun preAttachedCloseKeepsOnlyNumericCodeWithAndWithoutAFilteredCloseFrame() = runTest {
        val reason = CloseReason(4404.toShort(), "fixture private close text")
        for (session in listOf(PtyFixtureSession(reason = reason), PtyFixtureSession(listOf(Frame.Close(reason))))) {
            val event = PersistentTerminalSocket(session, json, "fixture").readEvent()
            assertEquals(PersistentTerminalSocket.Event.Closed(4404), event)
            assertFalse(event.toString().contains(reason.message))
        }
    }

    @Test fun preAttachedEofWithoutCloseReasonReportsUnknownWithinABound() = runTest {
        val session = object : DefaultWebSocketSession by PtyFixtureSession() {
            override val closeReason = CompletableDeferred<CloseReason?>()
        }
        val event = withTimeout(1_000L) { PersistentTerminalSocket(session, json, "fixture").readEvent() }
        assertEquals(PersistentTerminalSocket.Event.Closed(null), event)
    }

    @Test fun framedInputUsesBigEndianGridAndUtf8Bytes() {
        val frame = persistentInputFrame(80, 24, "тест\r")
        val buffer = ByteBuffer.wrap(frame)
        assertEquals(1, buffer.get().toInt())
        assertEquals(80, buffer.short.toInt())
        assertEquals(24, buffer.short.toInt())
        assertEquals("тест\r", String(frame, 5, frame.size - 5, Charsets.UTF_8))
    }

    @Test fun observerOrChangedOwnerDoesNotRetainInputControl() {
        fun event(text: String) = json.parseToJsonElement(text).jsonObject
        assertFalse(persistentControlGranted(event("""{"type":"attached","attachmentID":"mine","role":"observer"}"""), "mine", false))
        assertTrue(persistentControlGranted(event("""{"type":"attached","attachmentID":"mine","role":"controller"}"""), "mine", false))
        assertTrue(persistentControlGranted(event("""{"type":"controller_changed","attachmentID":"mine"}"""), "mine", false))
        assertFalse(persistentControlGranted(event("""{"type":"controller_changed","attachmentID":"other"}"""), "mine", true))
        assertFalse(persistentControlGranted(event("""{"type":"controller_changed"}"""), "mine", true))
        assertFalse(persistentControlGranted(event("""{"type":"exited"}"""), "mine", true))
    }

    @Test fun initialRoleCanOmitIdsButExplicitMismatchesAreRejected() {
        fun event(text: String) = json.parseToJsonElement(text).jsonObject
        val controller = event("""{"type":"attached","role":"controller","info":{"size":{"cols":80,"rows":24}}}""")
        assertTrue(persistentAttachmentMatches(controller, "pty_1", "mine"))
        assertTrue(persistentControlGranted(controller, "mine", false))
        assertFalse(persistentControlGranted(JsonObject(controller - "role"), "mine", true))
        val wrongTerminal = JsonObject(controller + ("info" to buildJsonObject { put("id", "pty_2") }))
        assertFalse(persistentAttachmentMatches(wrongTerminal, "pty_1", "mine"))
        val wrongAttachment = JsonObject(controller + ("attachmentID" to JsonPrimitive("other")))
        assertFalse(persistentAttachmentMatches(wrongAttachment, "pty_1", "mine"))
        assertFalse(persistentControlGranted(wrongAttachment, "mine", false))
    }

    @Test fun replayUsesByteRangeAfterRetentionGapAndNeedsProofBeyondTheLastReplayByte() {
        val replay = requireNotNull(PersistentReplay.from(buildJsonObject {
            put("requestedOffset", 800)
            put("availableOffset", 900)
            put("endOffset", 905)
        }, 800))

        assertFalse(replay.acceptOutput(2))
        assertFalse(replay.acceptOutput(3)) // All replay bytes rendered, but no evidence of live output yet.
        assertFalse(replay.acceptOutput(0))
        assertTrue(replay.acceptOutput(1))
    }

    @Test fun incompleteOrInconsistentOffsetsDisableByteBasedReadiness() {
        val range = buildJsonObject {
            put("requestedOffset", 128)
            put("availableOffset", 128)
            put("endOffset", 256)
        }
        assertNull(PersistentReplay.from(null, 128))
        assertNull(PersistentReplay.from(range, 129))
        assertNull(PersistentReplay.from(JsonObject(range - "endOffset"), 128))
        assertNull(PersistentReplay.from(JsonObject(range + ("availableOffset" to JsonPrimitive(0))), 128))
        assertNull(PersistentReplay.from(JsonObject(range + ("endOffset" to JsonArray(emptyList()))), 128))
        assertNull(PersistentReplay.from(JsonObject(range + ("truncated" to JsonPrimitive(true))), 128))

        val replay = requireNotNull(PersistentReplay.from(range, 128))
        assertFalse(replay.acceptOutput(129))
        assertFalse(replay.acceptOutput(128))
        assertFalse(replay.acceptOutput(1))
    }

    @Test fun logUsesExclusiveDurableCursorAndStopsAtSyncedMarker() = runBlocking {
        val body = "data: {\"id\":\"e\",\"type\":\"session.renamed\",\"created\":1,\"durable\":{\"aggregateID\":\"s\",\"seq\":12},\"data\":{\"title\":\"New\"}}\n\ndata: {\"type\":\"log.synced\",\"aggregateID\":\"s\",\"seq\":12}\n\n"
        val engine = FixtureEngine { request ->
            assertEquals("/api/experimental/session/s/log", request.url.encodedPath)
            assertEquals("10", request.url.parameters["after"])
            assertEquals("false", request.url.parameters["follow"])
            FixtureResponse(body, headers = headersOf(HttpHeaders.ContentType, "text/event-stream"))
        }
        fixtureClient(engine, json).use { client ->
            val page = readV2SessionLog(client, json, conn, "s", 10)
            assertEquals(12L, page.next)
            assertEquals("session.renamed", page.entries.single().type)
            assertFalse(page.hasMore)
        }
    }

    @Test fun boundedLogPageKeepsLastConsumedSequenceInsteadOfSkippingToWatermark() = runBlocking {
        val events = (1..3).joinToString("") { index ->
            "data: {\"id\":\"e$index\",\"type\":\"session.renamed\",\"durable\":{\"aggregateID\":\"s\",\"seq\":${index * 10}},\"data\":{}}\n\n"
        } + "data: {\"type\":\"log.synced\",\"aggregateID\":\"s\",\"seq\":30}\n\n"
        fixtureClient(FixtureEngine { FixtureResponse(events, headers = headersOf(HttpHeaders.ContentType, "text/event-stream")) }, json).use { client ->
            val page = readV2SessionLog(client, json, conn, "s", null, maxEvents = 2)
            assertEquals(listOf(10L, 20L), page.entries.map { it.sequence })
            assertEquals(20L, page.next)
            assertTrue(page.hasMore)
        }
    }

    @Test fun emptyLogAtEndOfFileKeepsAnAbsentCursor() = runBlocking {
        val body = "data: {\"type\":\"log.synced\",\"aggregateID\":\"s\"}"
        fixtureClient(FixtureEngine { FixtureResponse(body, headers = headersOf(HttpHeaders.ContentType, "text/event-stream")) }, json).use { client ->
            val page = readV2SessionLog(client, json, conn, "s", null)
            assertTrue(page.entries.isEmpty())
            assertNull(page.next)
            assertFalse(page.hasMore)
        }
    }

    @Test fun logRejectsAnotherSessionsWatermark() = runBlocking {
        val body = "data: {\"type\":\"log.synced\",\"aggregateID\":\"other\",\"seq\":10}\n\n"
        fixtureClient(FixtureEngine { FixtureResponse(body, headers = headersOf(HttpHeaders.ContentType, "text/event-stream")) }, json).use { client ->
            try { readV2SessionLog(client, json, conn, "s", null); fail("Wrong scope accepted") }
            catch (_: IllegalStateException) { }
        }
    }

    @Test fun historyReadPreservesNullWithoutTakingControl() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals(HttpMethod.Get, request.method)
            assertEquals("/api/experimental/session/s/terminal/read", request.url.encodedPath)
            assertEquals("500", request.url.parameters["lines"])
            FixtureResponse("""{"data":null}""")
        }
        fixtureClient(engine, json).use { client -> assertNull(OpenCodeV2Api(client, json).persistentRead(conn, "s")) }
        assertEquals(1, engine.requests.size)
    }

    @Test fun removalTargetsOnlyOneTerminal() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals(HttpMethod.Delete, request.method)
            assertEquals("/api/experimental/persistent-pty/pty_1", request.url.encodedPath)
            FixtureResponse("", 204)
        }
        fixtureClient(engine, json).use { client -> OpenCodeV2Api(client, json).removePersistentTerminal(conn, "pty_1") }
        assertEquals(1, engine.requests.size)
    }

    @Test fun inputRejectsInvalidDimensionsAndOversizedMessages() {
        for ((cols, rows, input) in listOf(Triple(0, 24, "x"), Triple(80, 65536, "x"), Triple(80, 24, "x".repeat(65537)))) {
            try { persistentInputFrame(cols, rows, input); fail("Invalid input frame accepted") }
            catch (_: IllegalArgumentException) { }
        }
    }
}
