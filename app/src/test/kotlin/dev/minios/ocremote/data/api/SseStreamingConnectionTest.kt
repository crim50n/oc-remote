package dev.minios.ocremote.data.api

import dev.minios.ocremote.data.repository.ServerEventStore
import dev.minios.ocremote.domain.model.Part
import dev.minios.ocremote.domain.model.SseEvent
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngineBase
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.callContext
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.*
import io.ktor.util.date.GMTDate
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.Collections

class SseStreamingConnectionTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test fun sameUrlStreamsUseTheirOwnAuthAndCanShareRemoteIds() = runBlocking {
        val endpoint = "https://sse-streaming-shared.example"
        val a = ServerConnection.from(endpoint, "first", "first-password")
        val b = ServerConnection.from(endpoint, "second", "second-password")
        val aBody = ByteChannel(autoFlush = true)
        val bBody = ByteChannel(autoFlush = true)
        val engine = StreamingEngine(v1 = true) { request ->
            when (request.headers[HttpHeaders.Authorization]) {
                a.authHeader -> aBody
                b.authHeader -> bBody
                else -> error("Stream must use its profile's Authorization header")
            }
        }
        fun frame(text: String) = ("data: " +
            """{"directory":"/repo","payload":{"type":"message.part.updated","properties":{"part":{"id":"p","sessionID":"s","messageID":"m","type":"text","text":"$text"}}}}""" +
            "\n\n").toByteArray()
        val firstA = CompletableDeferred<Unit>()
        val firstB = CompletableDeferred<Unit>()
        val secondB = CompletableDeferred<Unit>()
        HttpClient(engine) { install(HttpTimeout) }.use { client ->
            val eventScope = CoroutineScope(coroutineContext + Job())
            val store = ServerEventStore(eventScope)
            val sse = SseClient(client, json)
            val aStream = launch {
                sse.connectToGlobalEvents(a).collect {
                    store.processEvent(it.event, "profile-a", it.directory)
                    firstA.complete(Unit)
                }
            }
            val bStream = launch {
                sse.connectToGlobalEvents(b).collect {
                    store.processEvent(it.event, "profile-b", it.directory)
                    if (!firstB.complete(Unit)) secondB.complete(Unit)
                }
            }
            try {
                withTimeout(5_000) {
                    aBody.writeFully(frame("first"))
                    bBody.writeFully(frame("second"))
                    firstA.await()
                    firstB.await()
                    assertEquals("first", (store.forServer("profile-a").parts.value["m"]?.single() as Part.Text).text)
                    assertEquals("second", (store.forServer("profile-b").parts.value["m"]?.single() as Part.Text).text)

                    aStream.cancelAndJoin()
                    assertTrue(aBody.isClosedForWrite)
                    assertFalse(bBody.isClosedForWrite)
                    bBody.writeFully(frame("second continues"))
                    secondB.await()
                    assertEquals("second continues",
                        (store.forServer("profile-b").parts.value["m"]?.single() as Part.Text).text)
                    assertEquals(listOf("/global/event", "/global/event"), engine.eventPaths)
                }
            } finally {
                eventScope.cancel()
                aStream.cancelAndJoin()
                bStream.cancelAndJoin()
            }
        }
    }

    @Test fun v1FullPartSnapshotBeyondOldLimitIsDeliveredIntact() = runBlocking {
        val text = "x".repeat(2 * 1024 * 1024) + "😀終"
        val body = "data: " + """{"directory":"/repo","payload":{"type":"message.part.updated","properties":{"part":{"id":"p","sessionID":"s","messageID":"m","type":"text","text":"$text"}}}}""" + "\r\n\r\n"
        val engine = StreamingEngine(v1 = true) { ByteReadChannel(body) }
        HttpClient(engine) { install(HttpTimeout) }.use { client ->
            val events = withTimeout(5_000) {
                SseClient(client, json).connectToGlobalEvents(connection("v1")).toList()
            }
            assertEquals(1, events.size)
            assertEquals("/repo", events.single().directory)
            val part = (events.single().event as SseEvent.MessagePartUpdated).part as Part.Text
            assertEquals(text, part.text)
            assertEquals(listOf("/global/event"), engine.eventPaths)
            assertFalse(engine.responseJob!!.isActive)
        }
    }

    @Test fun v2LongCompletedTextIsDeliveredAndWireMetadataDoesNotReplaceJsonIdentity() = runBlocking {
        val text = "x".repeat(100_000) + "😀終"
        val body = "id: wire-id\nretry: 1\nevent: custom\ndata: " + """{"id":"evt_json","type":"session.text.ended","created":1,"data":{"sessionID":"s","assistantMessageID":"m","text":"$text"}}""" + "\n\n"
        val engine = StreamingEngine { ByteReadChannel(body) }
        HttpClient(engine) { install(HttpTimeout) }.use { client ->
            val events = SseClient(client, json).connectToGlobalEvents(connection("v2")).toList()
            assertEquals(text, (events.single().event as SseEvent.NextTextEnded).text)
            assertEquals("evt_json", events.single().eventId)
            assertEquals(listOf("/api/event"), engine.eventPaths)
            assertFalse(engine.responseJob!!.isActive)
        }
    }

    @Test fun capFailureIsNonRetryableClosesResponseAndExplicitReconnectUsesFreshParser() = runBlocking {
        var attempt = 0
        val engine = StreamingEngine {
            if (attempt++ == 0) ByteReadChannel("data: " + "x".repeat(MAX_GLOBAL_SSE_FRAME_BYTES + 1))
            else ByteReadChannel("data: {\"type\":\"server.connected\",\"data\":{}}\n\n")
        }
        HttpClient(engine) { install(HttpTimeout) }.use { client ->
            val sse = SseClient(client, json)
            val conn = connection("cap")
            try {
                withTimeout(10_000) { sse.connectToGlobalEvents(conn).collect { fail("No event expected") } }
                fail("Cap must fail the connection")
            } catch (error: SseConnectionException) {
                assertFalse(error.retryable)
                assertTrue(error.message.orEmpty().contains("${MAX_GLOBAL_SSE_FRAME_BYTES}-byte"))
            }
            assertFalse(engine.responseJob!!.isActive)
            assertTrue(engine.responseBody!!.isClosedForRead)
            // There is no internal retry; service can honor retryable=false without changes.
            assertEquals(1, engine.eventPaths.size)
            val recovered = sse.connectToGlobalEvents(conn).toList()
            assertEquals(SseEvent.ServerConnected, recovered.single().event)
            assertEquals(2, engine.eventPaths.size)
            assertFalse(engine.responseJob!!.isActive)
        }
    }

    @Test fun eofDropsTruncatedEventAndReconnectReceivesCompleteEvent() = runBlocking {
        var attempt = 0
        val engine = StreamingEngine {
            ByteReadChannel(if (attempt++ == 0) "data: {\"type\":\"server.connected\""
                else "data: {\"type\":\"server.connected\",\"data\":{}}\n\n")
        }
        HttpClient(engine) { install(HttpTimeout) }.use { client ->
            val sse = SseClient(client, json)
            val conn = connection("eof")
            assertTrue(sse.connectToGlobalEvents(conn).toList().isEmpty())
            assertFalse(engine.responseJob!!.isActive)
            assertEquals(SseEvent.ServerConnected, sse.connectToGlobalEvents(conn).toList().single().event)
        }
    }

    @Test fun cancellingIdleConnectionClosesBodyAndResponseJobPromptly() = runBlocking {
        val body = ByteChannel(autoFlush = true)
        val opened = CompletableDeferred<Unit>()
        val engine = StreamingEngine { body }
        HttpClient(engine) { install(HttpTimeout) }.use { client ->
            val collector = launch {
                SseClient(client, json).connectToGlobalEvents(connection("cancel"), onOpen = { opened.complete(Unit) })
                    .collect { fail("No event expected") }
            }
            withTimeout(5_000) {
                opened.await()
                collector.cancelAndJoin()
            }
            assertTrue(body.isClosedForWrite)
            assertFalse(engine.responseJob!!.isActive)
            assertEquals(1, engine.eventPaths.size)
        }
    }

    @Test fun earlyCollectorCompletionClosesAnOtherwiseOpenBody() = runBlocking {
        val body = ByteChannel(autoFlush = true)
        val engine = StreamingEngine { body }
        HttpClient(engine) { install(HttpTimeout) }.use { client ->
            val collector = async {
                SseClient(client, json).connectToGlobalEvents(connection("take"))
                    .take(1).toList()
            }
            body.writeFully("data: {\"type\":\"server.connected\",\"data\":{}}\n\n".toByteArray())
            val events = withTimeout(5_000) { collector.await() }
            assertEquals(SseEvent.ServerConnected, events.single().event)
            assertTrue(body.isClosedForWrite)
            assertFalse(engine.responseJob!!.isActive)
        }
    }

    @Test fun networkFailureClosesResponseAndCanReconnect() = runBlocking {
        val body = ByteChannel(autoFlush = true)
        val opened = CompletableDeferred<Unit>()
        var attempt = 0
        val engine = StreamingEngine {
            if (attempt++ == 0) body
            else ByteReadChannel("data: {\"type\":\"server.connected\",\"data\":{}}\n\n")
        }
        HttpClient(engine) { install(HttpTimeout) }.use { client ->
            val sse = SseClient(client, json)
            val conn = connection("disconnect")
            val collector = async {
                try {
                    sse.connectToGlobalEvents(conn, onOpen = { opened.complete(Unit) }).collect { fail("No event expected") }
                    null
                } catch (error: IOException) { error }
            }
            withTimeout(5_000) { opened.await() }
            body.close(IOException("fixture disconnected"))
            assertEquals("fixture disconnected", withTimeout(5_000) { collector.await() }!!.message)
            assertFalse(engine.responseJob!!.isActive)
            assertEquals(SseEvent.ServerConnected, sse.connectToGlobalEvents(conn).toList().single().event)
        }
    }

    private fun connection(suffix: String) = ServerConnection("https://sse-streaming-$suffix.example", null)

    /** In-process, streaming HTTP response; no sockets, server or model calls. */
    @OptIn(io.ktor.util.InternalAPI::class)
    private class StreamingEngine(
        private val v1: Boolean = false,
        private val eventBody: (HttpRequestData) -> ByteReadChannel,
    ) : HttpClientEngineBase("sse-streaming-fixture") {
        override val config = HttpClientEngineConfig()
        override val supportedCapabilities = setOf(HttpTimeout)
        val eventPaths = Collections.synchronizedList(mutableListOf<String>())
        var responseJob: Job? = null
        var responseBody: ByteReadChannel? = null

        override suspend fun execute(data: HttpRequestData): HttpResponseData {
            val path = data.url.encodedPath
            val isEvent = path == "/api/event" || path == "/global/event"
            val status = if (path == "/api/info" && v1) HttpStatusCode.NotFound else HttpStatusCode.OK
            val body = when {
                isEvent -> eventBody(data)
                path == "/api/info" -> ByteReadChannel("""{"version":"2.2.5"}""")
                path == "/global/health" -> ByteReadChannel("""{"healthy":true}""")
                else -> error("Unexpected fixture request: $path")
            }
            val context = callContext()
            if (isEvent) {
                eventPaths += path
                responseJob = context[Job]!!
                responseBody = body
            }
            return HttpResponseData(status, GMTDate(),
                headersOf(HttpHeaders.ContentType, if (isEvent) "text/event-stream" else "application/json"),
                HttpProtocolVersion.HTTP_1_1, body, context)
        }
    }
}
