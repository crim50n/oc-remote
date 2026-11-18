package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocolRegistry
import dev.minios.ocremote.data.repository.ServerConnectionSnapshot
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Actual production OkHttp over this process's loopback sockets only; no real model/server. */
class VoiceReadRecoverySocketTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val revision = ServerConnectionSnapshot(true, true, 1, 1)
    private val model = """{"id":"fixture-model","providerID":"fixture-provider","variant":"default"}"""
    private val target = """{"id":"ses_fixture","projectID":"fixture-project","agent":"build","model":$model,"location":{"directory":"/fixture"},"time":{"created":1}}"""

    @Test fun unchangedBrokerDoesNotRetryHeaderEofAndOkHttpRetiresOnlyThatFailedConnection() = runBlocking {
        withTimeout(15_000) {
            CodingEndpoint().use { endpoint ->
                voiceBrokerClient().use { client ->
                    val url = "${endpoint.server.url}/api/session/ses_fixture"
                    client.get(url).bodyAsText()
                    endpoint.mode = Mode.ALWAYS_TARGET_EOF
                    try {
                        client.get(url).bodyAsText()
                        fail("The underlying no-retry client must expose header EOF")
                    } catch (error: IOException) {
                        assertTrue(generateSequence<Throwable>(error) { it.cause }.any { it is EOFException })
                    }
                    assertEquals(2, endpoint.server.requests.size) // warm + failed reuse; no implicit recovery
                    val warm = endpoint.server.requests[0]
                    val failed = endpoint.server.requests[1]
                    assertEquals(warm.connection, failed.connection)
                    endpoint.mode = Mode.NONE
                    client.get(url).bodyAsText()
                    assertNotEquals(failed.connection, endpoint.server.requests[2].connection)
                    assertEquals(2, endpoint.server.accepted.get())
                }
            }
        }
    }

    @Test fun preAndPostGenerationTargetGetsRecoverOnAnotherSocketWithoutReplayingGeneration() = runBlocking {
        withTimeout(20_000) {
            for (afterGeneration in listOf(false, true)) {
                ServerProtocolRegistry.clear()
                CodingEndpoint().use { endpoint ->
                    repository().use { repository ->
                        val selected = select(repository, endpoint)
                        val scratch = repository.reasoningSession(selected)
                        val start = endpoint.server.requests.size
                        endpoint.mode = if (afterGeneration) Mode.AFTER_GENERATION_EOF_ONCE else Mode.TARGET_EOF_ONCE
                        assertEquals("fixture answer", repository.reason(selected, scratch, "fixture prompt"))
                        val reads = endpoint.server.requests.drop(start)
                        assertEquals(if (afterGeneration) listOf(
                            "GET /api/session/ses_fixture", "GET /api/session/${scratch.id}",
                            "POST /api/session/${scratch.id}/generate", "GET /api/session/ses_fixture",
                            "GET /api/session/ses_fixture",
                        ) else listOf(
                            "GET /api/session/ses_fixture", "GET /api/session/ses_fixture",
                            "GET /api/session/${scratch.id}", "POST /api/session/${scratch.id}/generate",
                            "GET /api/session/ses_fixture",
                        ), reads.map { "${it.method} ${it.path}" })
                        val dropped = reads.single { it.dropped }
                        val recovery = reads[reads.indexOf(dropped) + 1]
                        assertNotEquals(dropped.connection, recovery.connection)
                        assertEquals(dropped.path, recovery.path)
                        assertEquals(dropped.headers, recovery.headers)
                        assertEquals("Bearer fixture-secret", recovery.headers["authorization"])
                        assertEquals("/fixture", recovery.headers["x-opencode-directory"])
                        assertEquals(1, endpoint.generations.get())
                        assertEquals(1, endpoint.creates.get())
                        assertEquals(2, endpoint.server.accepted.get())
                        assertTrue(endpoint.server.requests.none { it.path.endsWith("/prompt") })
                    }
                }
            }
        }
    }

    @Test fun permanentHeaderEofStopsAfterTwoGetAttempts() = runBlocking {
        withTimeout(15_000) {
            ServerProtocolRegistry.clear()
            CodingEndpoint().use { endpoint ->
                repository().use { repository ->
                    val selected = select(repository, endpoint)
                    val start = endpoint.server.requests.size
                    endpoint.mode = Mode.ALWAYS_TARGET_EOF
                    val failure = preflightFailure(repository, selected)
                    assertEquals(VoiceServerOperation.GET_TARGET_SESSION, failure.diagnostic.serverOperation)
                    assertEquals(VoiceServerPhase.BEFORE_RESPONSE, failure.diagnostic.serverPhase)
                    assertNull(failure.diagnostic.httpStatus)
                    assertTrue(failure.diagnostic.types.contains("java.io.EOFException"))
                    assertEquals(2, endpoint.server.requests.size - start)
                    assertEquals(2, endpoint.server.requests.count { it.dropped })
                    assertEquals(2, endpoint.server.accepted.get())
                    assertEquals(0, endpoint.generations.get())
                }
            }
        }
    }

    @Test fun bodyEofAfterHeadersIsNotRecovered() = runBlocking {
        withTimeout(15_000) {
            ServerProtocolRegistry.clear()
            CodingEndpoint().use { endpoint ->
                repository().use { repository ->
                    val selected = select(repository, endpoint)
                    val start = endpoint.server.requests.size
                    endpoint.mode = Mode.TARGET_BODY_EOF
                    val failure = preflightFailure(repository, selected)
                    assertEquals(VoiceServerPhase.RESPONSE_BODY, failure.diagnostic.serverPhase)
                    assertEquals(200, failure.diagnostic.httpStatus)
                    assertEquals(1, endpoint.server.requests.size - start)
                    assertEquals(1, endpoint.server.accepted.get())
                }
            }
        }
    }

    @Test fun generationPostHeaderEofIsNeverRecoveredOrReplayed() = runBlocking {
        withTimeout(15_000) {
            ServerProtocolRegistry.clear()
            CodingEndpoint().use { endpoint ->
                repository().use { repository ->
                    val selected = select(repository, endpoint)
                    val scratch = repository.reasoningSession(selected)
                    endpoint.mode = Mode.GENERATION_EOF
                    try {
                        repository.reason(selected, scratch, "fixture prompt")
                        fail("Generation must not be recovered")
                    } catch (failure: VoiceDelegationFailure) {
                        assertEquals(VoiceServerOperation.POST_REASONING_GENERATE, failure.diagnostic.serverOperation)
                        assertEquals(VoiceServerPhase.BEFORE_RESPONSE, failure.diagnostic.serverPhase)
                        assertTrue(failure.diagnostic.types.contains("java.io.EOFException"))
                    }
                    assertEquals(1, endpoint.generations.get())
                    assertEquals(1, endpoint.creates.get())
                    assertEquals(1, endpoint.server.requests.count { it.path.endsWith("/generate") })
                    assertEquals(1, endpoint.server.accepted.get())
                }
            }
        }
    }

    @Test fun recoveryDoesNotEvictAnUnrelatedHealthyConnectionInTheSameRepositoryPool() = runBlocking {
        withTimeout(15_000) {
            ServerProtocolRegistry.clear()
            CodingEndpoint().use { failing ->
                CodingEndpoint().use { healthy ->
                    repository().use { repository ->
                        val selected = select(repository, failing)
                        val sibling = select(repository, healthy)
                        val healthyConnection = healthy.server.requests.last().connection
                        failing.mode = Mode.TARGET_EOF_ONCE
                        repository.preflight(selected, false)
                        repository.preflight(sibling, false)
                        assertEquals(healthyConnection, healthy.server.requests.last().connection)
                        assertEquals(1, healthy.server.accepted.get())
                        assertEquals(2, failing.server.accepted.get())
                    }
                }
            }
        }
    }

    private fun repository() = V2VoiceDelegationRepository(json, { _, _ -> revision })
    private suspend fun select(repository: V2VoiceDelegationRepository, endpoint: CodingEndpoint) =
        repository.select(endpoint.server.url, ServerConnection(endpoint.server.url, "Bearer fixture-secret"),
            "/fixture", "ses_fixture")

    private suspend fun preflightFailure(repository: V2VoiceDelegationRepository, selected: VoiceCodingTarget) =
        try {
            repository.preflight(selected, false)
            error("Injected failure must not pass preflight")
        } catch (failure: VoiceDelegationFailure) { failure }

    private enum class Mode {
        NONE, TARGET_EOF_ONCE, AFTER_GENERATION_EOF_ONCE, ALWAYS_TARGET_EOF, TARGET_BODY_EOF, GENERATION_EOF,
    }

    private inner class CodingEndpoint : AutoCloseable {
        @Volatile var mode = Mode.NONE
        private var scratch: JsonObject? = null
        val generations = AtomicInteger()
        val creates = AtomicInteger()
        val server = KeepAliveServer { request ->
            val isTarget = request.path == "/api/session/ses_fixture"
            val generate = request.path.endsWith("/generate")
            if (generate) generations.incrementAndGet()
            val drop = mode == Mode.ALWAYS_TARGET_EOF && isTarget ||
                mode == Mode.GENERATION_EOF && generate ||
                mode == Mode.TARGET_EOF_ONCE && isTarget ||
                mode == Mode.AFTER_GENERATION_EOF_ONCE && isTarget && generations.get() == 1
            if (drop) {
                if (mode in setOf(Mode.TARGET_EOF_ONCE, Mode.AFTER_GENERATION_EOF_ONCE)) mode = Mode.NONE
                request.dropped = true
                null
            } else if (mode == Mode.TARGET_BODY_EOF && isTarget) {
                Reply("""{"data":""", truncate = true)
            } else Reply(when {
                request.path == "/api/info" -> """{"version":"2.3.0"}"""
                isTarget -> """{"data":$target}"""
                request.method == "POST" && request.path == "/api/session" -> {
                    creates.incrementAndGet()
                    val body = json.parseToJsonElement(request.body).jsonObject
                    scratch = JsonObject(body + ("projectID" to JsonPrimitive("fixture-project")) +
                        ("time" to buildJsonObject { put("created", 2) }))
                    buildJsonObject { put("data", requireNotNull(scratch)) }.toString()
                }
                generate -> """{"data":{"text":"fixture answer"}}"""
                request.path == "/api/session/${scratch?.get("id")?.jsonPrimitive?.content}" ->
                    buildJsonObject { put("data", requireNotNull(scratch)) }.toString()
                else -> error("Unexpected fixture endpoint")
            })
        }
        override fun close() = server.close()
    }

    private data class Request(
        val connection: Int,
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: String,
        @Volatile var dropped: Boolean = false,
    )
    private data class Reply(val body: String, val truncate: Boolean = false)

    /** Close only after parsing the next request on a warmed connection: deterministic reuse/EOF race. */
    private class KeepAliveServer(private val handler: (Request) -> Reply?) : AutoCloseable {
        private val listener = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        private val threads = Executors.newCachedThreadPool()
        private val sockets = CopyOnWriteArrayList<Socket>()
        private val failures = CopyOnWriteArrayList<Throwable>()
        val requests = CopyOnWriteArrayList<Request>()
        val accepted = AtomicInteger()
        val url = "http://127.0.0.1:${listener.localPort}"
        @Volatile private var closing = false

        init {
            threads.submit {
                try {
                    while (!closing) {
                        val socket = listener.accept()
                        sockets += socket
                        val connection = accepted.incrementAndGet()
                        threads.submit {
                            try { serve(socket, connection) }
                            catch (failure: Throwable) {
                                if (!closing) failures += failure
                            } finally { socket.close() }
                        }
                    }
                } catch (failure: SocketException) {
                    if (!closing) failures += failure
                }
            }
        }

        private fun serve(socket: Socket, connection: Int) {
            socket.soTimeout = 10_000
            val input = BufferedInputStream(socket.getInputStream())
            while (!closing) {
                val line = line(input) ?: return
                val parts = line.split(' ')
                require(parts.size == 3)
                val headers = linkedMapOf<String, String>()
                while (true) {
                    val header = requireNotNull(line(input))
                    if (header.isEmpty()) break
                    headers[header.substringBefore(':').lowercase()] = header.substringAfter(':').trim()
                }
                require(headers["transfer-encoding"] == null)
                val length = headers["content-length"]?.toInt() ?: 0
                require(length in 0..65536)
                val body = ByteArray(length)
                var offset = 0
                while (offset < length) {
                    val count = input.read(body, offset, length - offset)
                    require(count > 0)
                    offset += count
                }
                val request = Request(connection, parts[0], parts[1], headers, body.toString(Charsets.UTF_8))
                requests += request
                val reply = handler(request) ?: return
                val bytes = reply.body.toByteArray(Charsets.UTF_8)
                socket.getOutputStream().apply {
                    write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                        "Content-Length: ${bytes.size + if (reply.truncate) 32 else 0}\r\n" +
                        "Connection: keep-alive\r\n\r\n").toByteArray(Charsets.US_ASCII))
                    write(bytes)
                    flush()
                }
                if (reply.truncate) return
            }
        }

        override fun close() {
            closing = true
            listener.close()
            sockets.forEach { it.close() }
            threads.shutdown()
            assertTrue("Fixture sockets/threads must close", threads.awaitTermination(12, TimeUnit.SECONDS))
            failures.firstOrNull()?.let { throw AssertionError("Loopback fixture failed", it) }
        }

        private fun line(input: BufferedInputStream): String? = buildString {
            while (true) {
                val value = input.read()
                if (value < 0) {
                    if (isEmpty()) return null
                    error("Incomplete fixture request")
                }
                require(length < 8192)
                if (value == 10) break
                if (value != 13) append(value.toChar())
            }
        }
    }
}
