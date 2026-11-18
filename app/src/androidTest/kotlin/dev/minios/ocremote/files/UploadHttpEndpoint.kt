package dev.minios.ocremote.files

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URI
import java.net.URLDecoder
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Small HTTP/1.1 fixture, deliberately using the actual network engine and capturing raw body bytes. */
internal class UploadHttpEndpoint(private val label: String) : Closeable {
    data class Request(
        val method: String,
        val uri: URI,
        val headers: Map<String, String>,
        val body: ByteArray,
    )

    private val socket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    val url = "http://127.0.0.1:${socket.localPort}"
    val requests = CopyOnWriteArrayList<Request>()
    val listings = AtomicInteger()
    val downloadClosed = CountDownLatch(1)
    @Volatile var uploadStatus = 500
    @Volatile private var closed = false
    @Volatile private var accepted: Socket? = null
    private val failure = AtomicReference<Throwable?>()
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "upload-scope-http-$label").apply { isDaemon = true }
    }

    init {
        executor.execute {
            try {
                while (!closed) {
                    socket.accept().use { connection ->
                        accepted = connection
                        connection.soTimeout = 10_000
                        serve(connection)
                        accepted = null
                    }
                }
            } catch (error: Throwable) {
                if (!closed) failure.compareAndSet(null, error)
            }
        }
    }

    private fun serve(connection: Socket) {
        val input = BufferedInputStream(connection.getInputStream())
        val start = line(input).split(' ')
        check(start.size == 3 && start[2] == "HTTP/1.1") { "Invalid request line: $start" }
        val headers = buildMap {
            while (true) {
                val value = line(input)
                if (value.isEmpty()) break
                val separator = value.indexOf(':')
                check(separator > 0) { "Invalid HTTP header" }
                put(value.substring(0, separator).lowercase(Locale.US), value.substring(separator + 1).trim())
            }
        }
        val output = connection.getOutputStream()
        if (headers["expect"].equals("100-continue", ignoreCase = true)) {
            output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.US_ASCII))
            output.flush()
        }
        val body = when {
            headers["transfer-encoding"].equals("chunked", ignoreCase = true) -> readChunked(input)
            headers.containsKey("content-length") -> readExactly(input, headers.getValue("content-length").toInt())
            else -> byteArrayOf()
        }
        val request = Request(start[0], URI(start[1]), headers, body)
        requests += request
        if (request.method == "GET" && request.uri.path == "/api/fs/read/held.bin") {
            assertEquals("/project", request.headers["x-opencode-directory"])
            output.write(("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\n" +
                "Content-Length: 131072\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
            output.write(ByteArray(65536) { 7 }); output.flush()
            // Keep the response incomplete. Real OkHttp cancellation must close this socket.
            try {
                check(input.read() == -1) { "Unexpected extra download request bytes" }
                downloadClosed.countDown()
            } catch (_: SocketException) {
                // FIN and reset both prove closure. A socket timeout must NOT satisfy the latch.
                downloadClosed.countDown()
            }
            return
        }
        val (status, json) = when (request.method to request.uri.path) {
            "GET" to "/api/info" -> 200 to """{"version":"2.2.4"}"""
            "GET" to "/api/fs/list" -> {
                val sequence = listings.incrementAndGet()
                200 to """{"data":[{"path":"$label-$sequence","type":"file"}]}"""
            }
            "POST" to WRITE_PATH -> uploadStatus.let { status ->
                status to if (status == 204) "" else """{"name":"FixtureFailure","data":{"message":"retry me"}}"""
            }
            else -> {
                failure.compareAndSet(null, AssertionError("Unexpected $label request: ${request.method} ${request.uri}"))
                404 to """{"message":"Unexpected fixture endpoint"}"""
            }
        }
        val bytes = json.toByteArray(Charsets.UTF_8)
        val reason = when (status) { 200 -> "OK"; 204 -> "No Content"; 500 -> "Internal Server Error"; else -> "Not Found" }
        output.write(("HTTP/1.1 $status $reason\r\n" +
            "Content-Type: application/json\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
        output.write(bytes)
        output.flush()
    }

    fun assertUploads(vararg bodies: ByteArray) {
        assertHealthy()
        val uploads = requests.filter { it.method == "POST" && it.uri.path == WRITE_PATH }
        assertEquals("$label upload count", bodies.size, uploads.size)
        uploads.zip(bodies.asList()).forEachIndexed { index, (request, expected) ->
            assertArrayEquals("$label upload $index must contain the original binary bytes", expected, request.body)
            assertEquals("/project", request.headers["x-opencode-directory"])
            assertEquals("application/octet-stream", request.headers["content-type"])
            val query = request.uri.rawQuery.split('&').associate { parameter ->
                val pair = parameter.split('=', limit = 2)
                URLDecoder.decode(pair[0], "UTF-8") to URLDecoder.decode(pair[1], "UTF-8")
            }
            assertEquals("/project/uploaded.bin", query["path"])
        }
    }

    fun assertHealthy() {
        failure.get()?.let { throw AssertionError("Loopback endpoint $label failed", it) }
    }

    override fun close() {
        closed = true
        socket.close()
        accepted?.close()
        executor.shutdownNow()
        assertTrue("HTTP fixture $label must terminate", executor.awaitTermination(5, TimeUnit.SECONDS))
    }

    private fun readChunked(input: InputStream): ByteArray = ByteArrayOutputStream().use { body ->
        while (true) {
            val size = line(input).substringBefore(';').toInt(16)
            check(size >= 0 && body.size() + size <= MAX_BODY_BYTES) { "Invalid/oversized chunked request" }
            if (size == 0) {
                while (line(input).isNotEmpty()) { /* Consume trailers. */ }
                break
            }
            body.write(readExactly(input, size))
            check(line(input).isEmpty()) { "Missing chunk terminator" }
        }
        body.toByteArray()
    }

    private fun readExactly(input: InputStream, count: Int): ByteArray {
        check(count in 0..MAX_BODY_BYTES) { "Invalid/oversized HTTP body" }
        val bytes = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read = input.read(bytes, offset, count - offset)
            if (read < 0) throw EOFException("Incomplete HTTP body")
            offset += read
        }
        return bytes
    }

    private fun line(input: InputStream): String {
        val buffer = ByteArrayOutputStream()
        while (buffer.size() < 8192) {
            val value = input.read()
            if (value < 0) throw EOFException("Incomplete HTTP line")
            if (value == '\n'.code) {
                val bytes = buffer.toByteArray()
                check(bytes.lastOrNull() == '\r'.code.toByte()) { "HTTP line must end with CRLF" }
                return String(bytes, 0, bytes.size - 1, Charsets.US_ASCII)
            }
            buffer.write(value)
        }
        error("Oversized HTTP line")
    }

    private companion object {
        const val WRITE_PATH = "/api/experimental/fs/write"
        const val MAX_BODY_BYTES = 1024 * 1024
    }
}
