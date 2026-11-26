package dev.minios.ocremote.voice

import org.junit.Assert.assertTrue
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Device-local HTTP, with a held catalog request whose socket must be cancelled by ON_STOP. */
internal class VoiceLoopbackCatalog : Closeable {
    private val listener = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    val url = "http://127.0.0.1:${listener.localPort}"
    val requests = CopyOnWriteArrayList<String>()
    val holdNextModels = AtomicBoolean()
    private val heldRequest = CountDownLatch(1)
    private val cancelledRequest = CountDownLatch(1)
    private val responsePause = AtomicReference<CountDownLatch?>()
    private val failure = AtomicReference<Throwable?>()
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val workers = Executors.newCachedThreadPool { task ->
        Thread(task, "voice-loopback-http").apply { isDaemon = true }
    }
    @Volatile private var closed = false

    init {
        workers.execute {
            try {
                while (!closed) {
                    val socket = listener.accept()
                    sockets.add(socket)
                    workers.execute {
                        try {
                            socket.use { serve(it) }
                        } catch (error: Throwable) {
                            if (!closed) failure.compareAndSet(null, error)
                        } finally {
                            sockets.remove(socket)
                        }
                    }
                }
            } catch (error: Throwable) {
                if (!closed) failure.compareAndSet(null, error)
            }
        }
    }

    private fun serve(socket: Socket) {
        socket.soTimeout = 10_000
        val input = BufferedInputStream(socket.getInputStream())
        val start = line(input).split(' ')
        check(start.size == 3 && start[2] == "HTTP/1.1") { "Invalid request line" }
        val headers = mutableListOf<String>()
        while (true) {
            val header = line(input)
            if (header.isEmpty()) break
            headers += header
            check(headers.size <= 64) { "Too many headers" }
        }
        val request = "${start[0]} ${start[1]}"
        requests.add(request)
        // Any session POST is a failure: this fixture never authorizes starting provider audio.
        check(start[0] == "GET") { "Unexpected voice request: $request" }
        val body = when (val path = start[1]) {
            MODELS_PATH -> {
                check(headers.any {
                    it.substringBefore(':').equals("Authorization", ignoreCase = true) &&
                        it.substringAfter(':').trim() == "Bearer $KEY"
                }) {
                    "The phone catalog must use the saved fixture key"
                }
                if (holdNextModels.compareAndSet(true, false)) {
                    heldRequest.countDown()
                    // No response headers, no timer-driven release. Only client cancellation can
                    // finish this request successfully; a missing lifecycle stop times out/fails.
                    try {
                        check(input.read() == -1) { "Unexpected bytes after held catalog GET" }
                    } catch (error: SocketException) {
                        // Android/OkHttp can cancel with TCP reset instead of a graceful FIN.
                        // SocketTimeoutException is not a SocketException and still fails the test.
                        if (closed) throw error
                    }
                    cancelledRequest.countDown()
                    return
                }
                responsePause.get()?.let { check(it.await(10, TimeUnit.SECONDS)) { "Catalog response not released" } }
                CATALOG
            }
            else -> {
                check(path.startsWith("/shared-health/")) { "Unexpected voice request: $request" }
                path.removePrefix("/shared-health/")
            }
        }
        val bytes = body.toByteArray(Charsets.UTF_8)
        socket.getOutputStream().apply {
            write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
            write(bytes)
            flush()
        }
    }

    fun awaitHeldRequest() {
        assertTrue("Production phone model discovery must reach loopback", heldRequest.await(5, TimeUnit.SECONDS))
        assertHealthy()
    }

    fun awaitCancellation() {
        assertTrue("Android ON_STOP must cancel the actual catalog socket", cancelledRequest.await(5, TimeUnit.SECONDS))
        assertHealthy()
    }

    fun pauseModelResponse(): Closeable {
        val gate = CountDownLatch(1)
        check(responsePause.compareAndSet(null, gate))
        return Closeable {
            responsePause.compareAndSet(gate, null)
            gate.countDown()
        }
    }

    fun assertHealthy() {
        failure.get()?.let { throw AssertionError("Phone model catalog fixture failed", it) }
    }

    override fun close() {
        closed = true
        listener.close()
        sockets.forEach { it.close() }
        workers.shutdownNow()
        assertTrue("Phone catalog fixture threads must terminate", workers.awaitTermination(5, TimeUnit.SECONDS))
        assertHealthy()
    }

    private fun line(input: BufferedInputStream): String {
        val bytes = ByteArrayOutputStream()
        while (bytes.size() < 8192) {
            val value = input.read()
            if (value < 0) throw EOFException("Incomplete HTTP line")
            if (value == '\n'.code) {
                val data = bytes.toByteArray()
                check(data.lastOrNull() == '\r'.code.toByte()) { "Expected HTTP CRLF" }
                return String(data, 0, data.size - 1, Charsets.US_ASCII)
            }
            bytes.write(value)
        }
        error("Oversized HTTP line")
    }

    companion object {
        const val KEY = "fixture-catalog-key"
        const val MODEL = "gpt-live-1"
        const val MODELS_PATH = "/v1/models"
        private const val CATALOG = """{"data":[{"id":"$MODEL"},{"id":"unrelated-model"}]}"""
    }
}
