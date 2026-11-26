package dev.minios.ocremote.data.api

import dev.minios.ocremote.domain.model.SseEvent
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.BufferedInputStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Real Ktor/OkHttp sockets; only this process's loopback HTTP fixtures are contacted. */
class SseTransportFailureTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Before fun clearProtocolCache() { ServerProtocolRegistry.clear() }

    @Test fun unguardedLaunchPositiveControlReportsRefusalOnMain() = runBlocking {
        java.nio.channels.SocketChannel.open().use { refused ->
            refused.bind(InetSocketAddress("127.0.0.1", 0))
            val conn = ServerConnection("http://127.0.0.1:${(refused.localAddress as InetSocketAddress).port}", null)
            withConnectionScope { scope, uncaught ->
                client().use { client ->
                    // Intentional positive control, NOT the service's guarded connection loop.
                    val job = scope.launch {
                        SseClient(client, json).connectToGlobalEvents(conn).collect {}
                    }
                    withTimeout(5_000) { job.join() }
                    assertTrue(job.isCancelled)
                    assertTrue(uncaught.single() is ConnectException)
                    assertTrue(scope.isActive)
                }
            }
        }
    }

    @Test fun refusedProtocolDiscoveryIsCaughtInsideLazyConnectionJob() = runBlocking {
        // Bound but not listening: the kernel refuses connect without a close/rebind port race.
        java.nio.channels.SocketChannel.open().use { refused ->
            refused.bind(InetSocketAddress("127.0.0.1", 0))
            val conn = ServerConnection("http://127.0.0.1:${(refused.localAddress as InetSocketAddress).port}", null)
            withConnectionScope { scope, uncaught ->
                client().use { client ->
                    val failure = CompletableDeferred<Exception>()
                    val job = scope.launch(start = CoroutineStart.LAZY) {
                        try {
                            SseClient(client, json).connectToGlobalEvents(conn).collect { fail("No event expected") }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            failure.complete(e)
                        }
                    }
                    assertFalse(job.isActive)
                    job.start()
                    withTimeout(5_000) { job.join() }
                    assertTrue(withTimeout(5_000) { failure.await() } is ConnectException)
                    assertFalse(job.isCancelled)
                    assertTrue(scope.isActive)
                    assertTrue(uncaught.isEmpty())
                    assertNull(ServerProtocolRegistry.knownProtocol(conn))
                }
            }
        }
    }

    @Test fun refusedSseStartupAfterV1AndV2NegotiationLeavesHealthySiblingWorking() = runBlocking {
        for (v1 in listOf(false, true)) {
            Fixture(v1).use { failing ->
                Fixture(v1).use { healthy ->
                    withConnectionScope { scope, uncaught ->
                        client().use { client ->
                            val sse = SseClient(client, json)
                            ServerProtocolRegistry.resolve(client, json, failing.conn)
                            failing.close()
                            val failure = CompletableDeferred<Exception>()
                            val failed = scope.launch(start = CoroutineStart.LAZY) {
                                try { sse.connectToGlobalEvents(failing.conn).collect {} }
                                catch (e: CancellationException) { throw e }
                                catch (e: Exception) { failure.complete(e) }
                            }
                            val delivered = CompletableDeferred<List<ScopedSseEvent>>()
                            val sibling = scope.launch {
                                delivered.complete(sse.connectToGlobalEvents(healthy.conn).take(1).toList())
                            }
                            failed.start()
                            withTimeout(5_000) { failed.join(); sibling.join() }
                            val error = withTimeout(5_000) { failure.await() }
                            assertTrue("Expected refused SSE socket, got $error", error is ConnectException)
                            assertEquals(SseEvent.ServerConnected, withTimeout(5_000) { delivered.await() }.single().event)
                            assertFalse(failed.isCancelled)
                            assertFalse(sibling.isCancelled)
                            assertTrue(scope.isActive)
                            assertTrue(uncaught.isEmpty())
                            // A failed attempt does not poison the shared HttpClient or sibling connection.
                            assertEquals(SseEvent.ServerConnected,
                                withTimeout(5_000) { sse.connectToGlobalEvents(healthy.conn).take(1).toList() }.single().event)
                        }
                    }
                }
            }
        }
    }

    @Test fun cancellationDuringProtocolStartupDoesNotPublishOrBecomeConnectionFailure() = runBlocking {
        Fixture(holdInfo = true).use { fixture ->
            withConnectionScope { scope, uncaught ->
                client().use { client ->
                    val failures = CopyOnWriteArrayList<Exception>()
                    val job = scope.launch(start = CoroutineStart.LAZY) {
                        try { SseClient(client, json).connectToGlobalEvents(fixture.conn).collect {} }
                        catch (e: CancellationException) { throw e }
                        catch (e: Exception) { failures += e }
                    }
                    job.start()
                    withTimeout(5_000) { fixture.infoEntered.await(); job.cancelAndJoin() }
                    assertTrue(job.isCancelled)
                    assertTrue(failures.isEmpty())
                    assertTrue(uncaught.isEmpty())
                    assertNull(ServerProtocolRegistry.knownProtocol(fixture.conn))
                    assertEquals(0, fixture.eventRequests.get())
                }
            }
        }
    }

    @Test fun refusedStructuredChildDuringOnOpenReachesCollectorCatchAndLeavesSiblingHealthy() = runBlocking {
        java.nio.channels.SocketChannel.open().use { refused ->
            refused.bind(InetSocketAddress("127.0.0.1", 0))
            val conn = ServerConnection("http://127.0.0.1:${(refused.localAddress as InetSocketAddress).port}", null)
            Fixture().use { healthy ->
                withConnectionScope { scope, uncaught ->
                    client().use { client ->
                        val sse = SseClient(client, json)
                        val failure = CompletableDeferred<Exception>()
                        val job = scope.launch {
                            try {
                                sse.connectToGlobalEvents(healthy.conn, onOpen = {
                                    coroutineScope {
                                        launch { sse.connectToGlobalEvents(conn).collect {} }
                                    }
                                }).collect {}
                            } catch (e: CancellationException) { throw e }
                            catch (e: Exception) { failure.complete(e) }
                        }
                        withTimeout(5_000) { job.join() }
                        assertTrue(withTimeout(5_000) { failure.await() } is ConnectException)
                        assertFalse(job.isCancelled)
                        assertTrue(uncaught.isEmpty())
                        assertTrue(scope.isActive)
                        assertEquals(SseEvent.ServerConnected, withTimeout(5_000) {
                            sse.connectToGlobalEvents(healthy.conn).take(1).toList()
                        }.single().event)
                    }
                }
            }
        }
    }

    @Test fun securityFailureInOnOpenIsNotSwallowedOrConvertedToTransportSuccess() = runBlocking {
        Fixture().use { fixture ->
            client().use { client ->
                // Retain identity even when Gradle enables coroutine stack-trace recovery:
                // state-bearing exceptions cannot be reflectively copied by coroutines.
                val expected = FixtureSecurityException()
                val error = try {
                    withTimeout(5_000) {
                        SseClient(client, json).connectToGlobalEvents(fixture.conn, onOpen = { throw expected }).collect {}
                    }
                    null
                } catch (e: SecurityException) { e }
                assertSame(expected, error)
            }
        }
    }

    @Test fun cancellationOfOpenIdleStreamTerminatesItsJobAndKeepsSiblingClientUsable() = runBlocking {
        Fixture(holdEvents = true).use { idle ->
            Fixture().use { healthy ->
                withConnectionScope { scope, uncaught ->
                    client().use { client ->
                        val opened = CompletableDeferred<Unit>()
                        val job = scope.launch {
                            SseClient(client, json).connectToGlobalEvents(idle.conn, onOpen = { opened.complete(Unit) })
                                .collect {}
                        }
                        withTimeout(5_000) { opened.await(); job.cancelAndJoin() }
                        assertTrue(job.isCancelled)
                        assertTrue(uncaught.isEmpty())
                        assertEquals(SseEvent.ServerConnected, withTimeout(5_000) {
                            SseClient(client, json).connectToGlobalEvents(healthy.conn).take(1).toList()
                        }.single().event)
                    }
                }
            }
        }
    }

    @Test fun authenticationAndHttpRetryabilityRemainTypedAtDiscoveryAndStreamStartup() = runBlocking {
        for (status in listOf(401, 403)) {
            for (atDiscovery in listOf(false, true)) {
                Fixture(infoStatus = if (atDiscovery) status else 200,
                    eventStatus = if (atDiscovery) 200 else status).use { fixture ->
                    client().use { client ->
                        val error = try {
                            withTimeout(5_000) { SseClient(client, json).connectToGlobalEvents(fixture.conn).collect {} }
                            null
                        } catch (e: Exception) { e }
                        if (status == 401) {
                            assertTrue("discovery=$atDiscovery: $error", error is SseAuthException)
                        } else {
                            assertTrue("discovery=$atDiscovery: $error", error is SseConnectionException)
                            assertTrue(!(error as SseConnectionException).retryable)
                        }
                    }
                }
            }
        }
        for (status in listOf(404, 408, 429, 502)) {
            Fixture(eventStatus = status).use { fixture ->
                client().use { client ->
                    val error = try {
                        withTimeout(5_000) { SseClient(client, json).connectToGlobalEvents(fixture.conn).collect {} }
                        null
                    } catch (e: SseConnectionException) { e }
                    assertNotNull(error)
                    assertEquals(status != 404, error!!.retryable)
                    // Production OkHttp retryOnConnectionFailure retries one HTTP 408 itself.
                    assertEquals(if (status == 408) 2 else 1, fixture.eventRequests.get())
                }
            }
        }
    }

    private fun client() = HttpClient(OkHttp) {
        install(HttpTimeout) { requestTimeoutMillis = 5_000 }
        engine { config { proxy(java.net.Proxy.NO_PROXY); retryOnConnectionFailure(true) } }
    }

    private class FixtureSecurityException : SecurityException("fixture denied") {
        val identity = Any()
    }

    // Observation-only handler makes an uncaught launch failure a test assertion. Production has no added handler.
    private suspend fun withConnectionScope(block: suspend (CoroutineScope, List<Throwable>) -> Unit) {
        Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "main") }.asCoroutineDispatcher().use { main ->
            val uncaught = CopyOnWriteArrayList<Throwable>()
            val root = SupervisorJob()
            val scope = CoroutineScope(root + main + CoroutineExceptionHandler { _, error -> uncaught += error })
            try { block(scope, uncaught) }
            finally { withTimeout(5_000) { root.cancelAndJoin() } }
        }
    }

    private class Fixture(
        private val v1: Boolean = false,
        private val holdInfo: Boolean = false,
        private val holdEvents: Boolean = false,
        private val infoStatus: Int = 200,
        private val eventStatus: Int = 200,
    ) : AutoCloseable {
        private val executor = Executors.newSingleThreadExecutor()
        private val release = CountDownLatch(1)
        private val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        private val lock = Any()
        @Volatile private var closed = false
        @Volatile private var failure: Throwable? = null
        private var active: Socket? = null // Guarded by lock, including acceptance during shutdown.
        val conn = ServerConnection("http://127.0.0.1:${server.localPort}", null)
        val infoEntered = CompletableDeferred<Unit>()
        val eventRequests = AtomicInteger()

        init {
            executor.submit {
                try {
                    while (!closed) {
                        server.accept().use { socket ->
                            synchronized(lock) {
                                if (closed) return@submit
                                active = socket
                            }
                            try { respond(socket) }
                            finally { synchronized(lock) { active = null } }
                        }
                    }
                } catch (error: Throwable) {
                    if (!(closed && error is SocketException)) failure = error
                }
            }
        }

        /** HTTP/1 uses only APIs exposed by Android's unit-test compilation bootclasspath. */
        private fun respond(socket: Socket) {
            val input = BufferedInputStream(socket.getInputStream())
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            var bytesRead = 0
            fun byte(): Int {
                val remaining = deadline - System.nanoTime()
                check(remaining > 0) { "SSE fixture request deadline exceeded" }
                require(bytesRead++ < 16_384) { "SSE fixture request headers exceed limit" }
                socket.soTimeout = TimeUnit.NANOSECONDS.toMillis(remaining).coerceIn(1, 1000).toInt()
                return input.read().also { require(it >= 0) { "Incomplete SSE fixture request" } }
            }
            fun line(): String {
                val value = StringBuilder()
                while (true) {
                    val next = byte()
                    if (next == 13) {
                        require(byte() == 10) { "Expected HTTP CRLF" }
                        return value.toString()
                    }
                    require(next in 32..126 || next == 9)
                    value.append(next.toChar())
                }
            }
            val request = line().split(' ')
            require(request.size == 3 && request[0] == "GET" && request[2] == "HTTP/1.1")
            while (line().isNotEmpty()) Unit
            when (request[1]) {
                "/api/info" -> {
                    infoEntered.complete(Unit)
                    if (holdInfo) {
                        check(release.await(10, TimeUnit.SECONDS)) { "Held info fixture was not released" }
                        if (closed) return
                    }
                    reply(socket, if (v1) 404 else infoStatus, """{"version":"2.2.5"}""")
                }
                "/global/health" -> reply(socket, 200, """{"healthy":true}""")
                "/api/event", "/global/event" -> {
                    eventRequests.incrementAndGet()
                    if (holdEvents) {
                        // Close-delimited SSE remains open until fixture shutdown, without a false EOF.
                        socket.getOutputStream().apply {
                            write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n" +
                                "Connection: close\r\n\r\n: waiting\n\n").toByteArray(Charsets.US_ASCII))
                            flush()
                        }
                        check(release.await(10, TimeUnit.SECONDS)) { "Held SSE fixture was not released" }
                    } else reply(socket, eventStatus, if (v1)
                        "data: {\"type\":\"server.connected\",\"properties\":{}}\n\n"
                        else "data: {\"type\":\"server.connected\",\"data\":{}}\n\n",
                        contentType = "text/event-stream")
                }
                else -> reply(socket, 404, "{}")
            }
        }

        private fun reply(socket: Socket, status: Int, body: String, contentType: String = "application/json") {
            val bytes = body.toByteArray(Charsets.UTF_8)
            socket.getOutputStream().apply {
                write(("HTTP/1.1 $status Fixture\r\nContent-Type: $contentType\r\n" +
                    "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
                write(bytes)
                flush()
            }
        }

        override fun close() {
            try {
                synchronized(lock) {
                    closed = true
                    release.countDown()
                    try { server.close() } finally { active?.close() }
                }
            } finally {
                executor.shutdown()
                if (!executor.awaitTermination(6, TimeUnit.SECONDS)) {
                    executor.shutdownNow()
                    throw AssertionError("SSE fixture did not stop")
                }
            }
            failure?.let { throw AssertionError("SSE fixture failed", it) }
        }
    }
}
