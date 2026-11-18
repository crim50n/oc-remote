package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.FixtureEngine
import dev.minios.ocremote.data.api.FixtureResponse
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocolRegistry
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpRedirect
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod
import io.ktor.http.headersOf
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.*
import org.junit.Test
import java.io.BufferedInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class VoiceBrokerClientTest {
    private val json = Json { ignoreUnknownKeys = true }

    /** Production-equivalent base: factory-owned engine + EXPLICIT redirect plugin from NetworkModule. */
    private fun sharedClient(factory: HttpClientEngineFactory<*> = OkHttp) = HttpClient(factory) {
        install(HttpRedirect) { checkHttpMethod = false }
        install(HttpTimeout) {
            requestTimeoutMillis = 5000
            connectTimeoutMillis = 3000
            socketTimeoutMillis = 5000
        }
    }

    @Test fun closingUnusedAndUsedProductionVoiceApiLeavesSharedOwnedOkHttpEngineWorking() = runBlocking {
        ServerProtocolRegistry.clear()
        Endpoint { exchange ->
            when (exchange.path) {
                "/api/info" -> respond(exchange, 200, """{"version":"2.2.5"}""")
                "/api/experimental/voice/models" -> respond(exchange, 200, """{"data":{"models":[]}}""")
                else -> respond(exchange, 200, "shared-client-alive")
            }
        }.use { endpoint ->
            sharedClient().use { shared ->
                val sharedJob = requireNotNull(shared.engine.coroutineContext[Job])
                assertEquals("shared-client-alive", shared.get("${endpoint.url}/before").bodyAsText())
                // Mirrors constructing/clearing VoiceViewModel without ever opening its dialog.
                repeat(2) { VoiceApi(json).close() }
                assertTrue(sharedJob.isActive)
                assertEquals("shared-client-alive", shared.get("${endpoint.url}/after-unused-voice").bodyAsText())

                // The production helper must create and own a genuinely separate native engine.
                val dedicated = voiceBrokerClient()
                val dedicatedJob = requireNotNull(dedicated.engine.coroutineContext[Job])
                assertNotSame(shared.engine, dedicated.engine)
                dedicated.close()
                withTimeout(5000) { dedicatedJob.join() }
                assertFalse(dedicatedJob.isActive)
                assertTrue(sharedJob.isActive)

                VoiceApi(json).use { api ->
                    assertTrue(api.models(ServerConnection(endpoint.url, null)) { true }.models.isEmpty())
                }
                assertTrue(sharedJob.isActive)
                assertEquals("shared-client-alive", shared.get("${endpoint.url}/after-used-voice").bodyAsText())
            }
        }
    }

    @Test fun productionBrokerNeverReplays307Or308PostWhileSharedExplicitRedirectStillWorks() = runBlocking {
        val collected = CopyOnWriteArrayList<Pair<String, String>>()
        val status = AtomicInteger(307)
        val sourcePosts = CopyOnWriteArrayList<String>()
        Endpoint { exchange ->
            collected += exchange.method to exchange.body
            respond(exchange, 200, "redirect-target")
        }.use { target ->
            Endpoint { exchange ->
                when (exchange.path) {
                    "/api/info" -> respond(exchange, 200, """{"version":"2.2.5"}""")
                    "/api/experimental/voice/session" -> {
                        sourcePosts += exchange.body
                        exchange.location = "${target.url}/collect"
                        respond(exchange, status.get(), "")
                    }
                    else -> respond(exchange, 200, "shared-client-alive")
                }
            }.use { source ->
                for (code in listOf(307, 308)) {
                    val engineCloses = AtomicInteger()
                    sharedClient(trackingOkHttpFactory(engineCloses)).use { shared ->
                        ServerProtocolRegistry.clear()
                        status.set(code)
                        collected.clear(); sourcePosts.clear()
                        // Negative control: the old client.config approach REALLY inherits the explicit
                        // plugin and replays the SDP body despite setting the followRedirects flag false.
                        val legacyCopy = shared.config { followRedirects = false }
                        try {
                            assertEquals("redirect-target", legacyCopy.post("${source.url}/api/experimental/voice/session") {
                                setBody("private-sdp-control")
                            }.bodyAsText())
                            assertEquals(listOf("POST" to "private-sdp-control"), collected.toList())

                            collected.clear(); sourcePosts.clear()
                            VoiceApi(json).use { api ->
                                val error = try {
                                    api.session(ServerConnection(source.url, "Bearer server-secret"), "gpt-live-1",
                                        buildJsonObject {}, "webrtc", "private-sdp-voice") { true }
                                    null
                                } catch (e: VoiceFailure) { e }
                                assertEquals(VoiceFailure.Reason.CONNECTION, error?.reason)
                            }
                            assertEquals(1, sourcePosts.size)
                            assertTrue(sourcePosts.single().contains("private-sdp-voice"))
                            assertTrue("Redirect $code must not reach the second endpoint", collected.isEmpty())
                            assertEquals(0, engineCloses.get())
                            assertEquals("shared-client-alive", shared.get("${source.url}/still-alive").bodyAsText())
                        } finally {
                            // The old config copy calls close() on the original owned engine. Observe
                            // that call directly: asynchronous native shutdown may await other clients.
                            legacyCopy.close()
                        }
                        assertEquals(1, engineCloses.get())
                    }
                }
            }
        }
    }

    @Test fun loopbackBrokerCannotRedirectPostToRemoteCleartextEvenWithRedirectingBasePresent() = runBlocking {
        for (code in listOf(307, 308)) {
            ServerProtocolRegistry.clear()
            val baseEngine = FixtureEngine { FixtureResponse("base-still-alive") }
            // Factory ownership is intentional; HttpClient(existingEngine) would hide the close regression.
            HttpClient(voiceEngineFactory(baseEngine)) {
                install(HttpRedirect) { checkHttpMethod = false }
            }.use { base ->
                val engine = FixtureEngine { request ->
                    when (request.url.encodedPath) {
                        "/api/info" -> FixtureResponse("""{"version":"2.2.5"}""")
                        "/api/experimental/voice/session" -> FixtureResponse("", code,
                            headersOf("Location", "http://remote-cleartext.example/collect"))
                        else -> FixtureResponse("would-have-leaked-sdp")
                    }
                }
                VoiceApi(json, voiceEngineFactory(engine)).use { api ->
                    val error = try {
                        api.session(ServerConnection("http://127.0.0.1:4096", "Bearer server-secret"), "gpt-live-1",
                            buildJsonObject {}, "webrtc", "private-sdp") { true }
                        null
                    } catch (e: VoiceFailure) { e }
                    assertEquals(VoiceFailure.Reason.CONNECTION, error?.reason)
                }
                assertEquals(listOf("/api/info", "/api/experimental/voice/session"), engine.requests.map { it.url.encodedPath })
                assertEquals(1, engine.requests.count { it.method == HttpMethod.Post })
                assertTrue(engine.requests.all { it.url.host == "127.0.0.1" })
                assertTrue(requireNotNull(base.engine.coroutineContext[Job]).isActive)
                assertEquals("base-still-alive", base.get("https://shared.example/health").bodyAsText())
            }
        }
    }

    /** Preserve the real OkHttp engine/transport, observing only ownership-related close calls. */
    private fun trackingOkHttpFactory(closes: AtomicInteger) = object : HttpClientEngineFactory<HttpClientEngineConfig> {
        override fun create(block: HttpClientEngineConfig.() -> Unit): HttpClientEngine {
            val delegate = OkHttp.create { block(this) }
            return object : HttpClientEngine by delegate {
                override fun close() { closes.incrementAndGet(); delegate.close() }
            }
        }
    }

    /** JVM-only, bound to loopback; no provider, device or external server is contacted. */
    private class Endpoint(handler: (Exchange) -> Unit) : AutoCloseable {
        private val server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        private val executor = Executors.newSingleThreadExecutor()
        @Volatile private var failure: Throwable? = null
        val url = "http://127.0.0.1:${server.localPort}"

        init {
            executor.submit {
                try {
                    while (!server.isClosed) {
                        server.accept().use { socket ->
                            socket.soTimeout = 5000
                            val input = BufferedInputStream(socket.getInputStream())
                            val request = line(input).split(' ')
                            require(request.size == 3)
                            val headers = mutableMapOf<String, String>()
                            while (true) {
                                val header = line(input)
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
                            val exchange = Exchange(request[0], request[1], body.toString(Charsets.UTF_8))
                            handler(exchange)
                            val bytes = exchange.responseBody.toByteArray(Charsets.UTF_8)
                            val response = buildString {
                                append("HTTP/1.1 ${exchange.status} Response\r\n")
                                append("Content-Length: ${bytes.size}\r\nConnection: close\r\n")
                                append("Content-Type: application/json\r\n")
                                exchange.location?.let { append("Location: $it\r\n") }
                                append("\r\n")
                            }
                            socket.getOutputStream().apply {
                                write(response.toByteArray(Charsets.US_ASCII)); write(bytes); flush()
                            }
                        }
                    }
                } catch (error: Throwable) {
                    if (!(error is SocketException && server.isClosed)) failure = error
                }
            }
        }

        override fun close() {
            server.close()
            executor.shutdown()
            assertTrue("Loopback endpoint did not stop", executor.awaitTermination(6, TimeUnit.SECONDS))
            failure?.let { throw AssertionError("Loopback fixture failed", it) }
        }

        private fun line(input: BufferedInputStream): String = buildString {
            while (true) {
                val value = input.read()
                require(value >= 0 && length < 8192)
                if (value == 10) break
                if (value != 13) append(value.toChar())
            }
        }
    }

    private class Exchange(val method: String, val path: String, val body: String) {
        var location: String? = null
        var status: Int = 200
        var responseBody: String = ""
    }

    companion object {
        private fun respond(exchange: Exchange, status: Int, body: String) {
            exchange.status = status
            exchange.responseBody = body
        }
    }
}
