package dev.minios.ocremote.data.api

import dev.minios.ocremote.di.NetworkModule
import dev.minios.ocremote.di.TransferNetworkModule
import io.ktor.client.request.get
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Both production client factories must cancel a held native read, not merely its destination/UI.
 * The peer observes EOF/reset before teardown and a second in-flight call must remain healthy. */
class OwnedStreamCallTest {
    @Test fun ordinaryDownloadCancellationClosesSocketWithoutCancelingAnotherCall() = runBlocking { verify(range = false) }
    @Test fun rangeDownloadCancellationClosesSocketWithoutCancelingAnotherCall() = runBlocking { verify(range = true) }
    @Test fun blockingInputCancellationClosesSocketWithoutCancelingAnotherCall() = runBlocking { verify(range = false, blocking = true) }

    private suspend fun verify(range: Boolean, blocking: Boolean = false) {
        val json = NetworkModule.provideJson()
        val client = if (range) TransferNetworkModule.provideTransferHttpClient() else NetworkModule.provideHttpClient(json)
        val endpoint = Endpoint()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val conn = ServerConnection.from(endpoint.url)
            val ordinary = OpenCodeV2Api(client, json)
            val ranges = V2RawFileRanges(client, json)
            suspend fun download(path: String, out: ByteArrayOutputStream, ready: CompletableDeferred<Unit>) {
                if (blocking) client.withOwnedStreamCall { owner ->
                    client.prepareGet("${endpoint.url}/api/fs/read/$path") {
                        owner.tag(this); directoryHeader("/project")
                    }.execute { response ->
                        owner.consume(response) {
                            withContext(Dispatchers.IO) {
                                response.bodyAsChannel().toInputStream().use { input ->
                                    val prefix = ByteArray(PREFIX)
                                    var offset = 0
                                    while (offset < prefix.size) {
                                        val count = input.read(prefix, offset, prefix.size - offset)
                                        check(count > 0); offset += count
                                    }
                                    out.write(prefix); ready.complete(Unit)
                                    input.copyTo(out) // Deliberately blocked until native call cancellation or release.
                                }
                            }
                        }
                    }
                }
                else if (!range) ordinary.downloadFile(conn, path, "/project", out) { bytes, _ -> if (bytes >= PREFIX) ready.complete(Unit) }
                else ranges.read(conn, path, "/project", null, null, null) { head, body ->
                    assertEquals(200, head.status)
                    val buffer = ByteArray(8192)
                    while (true) {
                        val count = body.readAvailable(buffer)
                        if (count < 0) break
                        out.write(buffer, 0, count)
                        if (out.size() >= PREFIX) ready.complete(Unit)
                    }
                }
            }
            val firstReady = CompletableDeferred<Unit>()
            val otherReady = CompletableDeferred<Unit>()
            val firstOutput = ByteArrayOutputStream()
            val otherOutput = ByteArrayOutputStream()
            val first = scope.launch { download("blocked.bin", firstOutput, firstReady) }
            val other = scope.async { download("other.bin", otherOutput, otherReady) }
            withTimeout(5000) { firstReady.await(); otherReady.await() }
            first.cancel()
            withTimeout(5000) { endpoint.closedRead.await(); first.join() }
            assertTrue(first.isCancelled)
            assertTrue("Cancel must not affect the other active call", other.isActive)
            assertTrue(client.coroutineContext[Job]!!.isActive)
            endpoint.releaseOther.countDown()
            withTimeout(5000) { other.await() }
            assertEquals(PREFIX * 2, otherOutput.size())
            assertEquals("ok", withTimeout(5000) { client.get("${endpoint.url}/health").bodyAsText() })
            endpoint.assertHealthy()
        } finally {
            // Closing the fixture on a failed assertion also releases any old leaking reader,
            // so a regression fails within its deadline rather than hanging the JVM worker.
            endpoint.close()
            scope.cancel(); client.close()
            withTimeout(5000) { scope.coroutineContext[Job]!!.join() }
        }
    }

    private class Endpoint : Closeable {
        private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val url = "http://127.0.0.1:${server.localPort}"
        val closedRead = CompletableDeferred<Unit>()
        val releaseOther = CountDownLatch(1)
        private val sockets = CopyOnWriteArrayList<Socket>()
        private val workers = Executors.newCachedThreadPool()
        private val failure = AtomicReference<Throwable?>()
        @Volatile private var closed = false
        init { workers.execute {
            while (!closed) try {
                val socket = server.accept().also(sockets::add)
                workers.execute { socket.use {
                    try { serve(it) }
                    catch (e: Throwable) { if (!closed) failure.compareAndSet(null, e) }
                    finally { sockets.remove(it) }
                } }
            } catch (e: IOException) { if (!closed) failure.compareAndSet(null, e) }
        } }
        private fun serve(socket: Socket) {
            socket.soTimeout = 15_000
            val input = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.US_ASCII))
            val path = input.readLine().split(' ')[1]
            val headers = buildMap {
                while (true) {
                    val line = input.readLine() ?: error("Missing fixture headers")
                    if (line.isEmpty()) break
                    put(line.substringBefore(':').lowercase(), line.substringAfter(':').trim())
                }
            }
            check(OWNED_STREAM_OWNER_HEADER.lowercase() !in headers) { "Internal cancellation marker leaked" }
            val output = socket.getOutputStream()
            if (path == "/health") {
                output.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".toByteArray())
                output.flush(); return
            }
            check(path in listOf("/api/fs/read/blocked.bin", "/api/fs/read/other.bin"))
            check(headers["x-opencode-directory"] == "/project")
            output.write(("HTTP/1.1 200 OK\r\nContent-Length: ${PREFIX * 2}\r\n" +
                "Content-Type: application/octet-stream\r\nConnection: close\r\n\r\n").toByteArray())
            output.write(ByteArray(PREFIX) { 7 }); output.flush()
            if (path.endsWith("blocked.bin")) {
                try {
                    check(input.read() == -1)
                    closedRead.complete(Unit)
                } catch (_: SocketException) { closedRead.complete(Unit) }
            } else {
                check(releaseOther.await(10, TimeUnit.SECONDS))
                output.write(ByteArray(PREFIX) { 7 }); output.flush()
            }
        }
        fun assertHealthy() { failure.get()?.let { throw AssertionError("Held-read fixture failed", it) } }
        override fun close() {
            closed = true; releaseOther.countDown(); server.close(); sockets.forEach { it.close() }; workers.shutdownNow()
            check(workers.awaitTermination(5, TimeUnit.SECONDS))
        }
    }
    private companion object { const val PREFIX = 64 * 1024 }
}
