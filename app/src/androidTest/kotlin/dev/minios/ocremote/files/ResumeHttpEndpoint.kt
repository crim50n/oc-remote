package dev.minios.ocremote.files

import java.io.BufferedReader
import java.io.Closeable
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Released V2 raw range contract, with a deliberately interrupted first body. */
internal class ResumeHttpEndpoint : Closeable {
    val payload = ByteArray(256 * 1024 + 37) { (it * 29 + 3).toByte() }
    private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    val url = "http://127.0.0.1:${server.localPort}"
    val release = CountDownLatch(1)
    val ranges = CopyOnWriteArrayList<String?>()
    val allPaths = CopyOnWriteArrayList<String>()
    @Volatile var dropFirst = true
    @Volatile private var closed = false
    private val failure = AtomicReference<Throwable?>()
    private val sockets = CopyOnWriteArrayList<Socket>()
    private val workers = Executors.newCachedThreadPool()
    init { workers.execute {
        while (!closed) try {
            val socket = server.accept().also(sockets::add)
            workers.execute { socket.use { try { serve(it) }
                catch (_: IOException) { /* explicit pause closes the peer */ }
                catch (e: Throwable) { failure.compareAndSet(null, e) }
                finally { sockets.remove(it) }
            } }
        } catch (e: IOException) { if (!closed) failure.compareAndSet(null, e) }
    } }

    private fun serve(socket: Socket) {
        socket.soTimeout = 10_000
        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.US_ASCII))
        val path = reader.readLine().split(' ')[1]
        val headers = buildMap {
            while (true) {
                val line = reader.readLine() ?: error("Missing headers")
                if (line.isEmpty()) break
                put(line.substringBefore(':').lowercase(), line.substringAfter(':').trim())
            }
        }
        allPaths += path
        val output = socket.getOutputStream()
        if (path == "/api/info") {
            val body = "{\"version\":\"2.2.7\"}".toByteArray()
            output.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n").toByteArray())
            output.write(body); output.flush(); return
        }
        check(path == "/api/fs/read/asset.bin") { "Unexpected fixture path" }
        check(headers["x-opencode-directory"] == "/project")
        check(headers["accept-encoding"] == "identity")
        val range = headers["range"]
        ranges += range
        val start = range?.substringAfter("bytes=")?.substringBefore('-')?.toInt() ?: 0
        if (range != null) check(headers["if-range"] == ETAG)
        val status = if (range == null) 200 else 206
        val body = payload.copyOfRange(start, payload.size)
        output.write(buildString {
            append("HTTP/1.1 $status Fixture\r\nContent-Type: application/octet-stream\r\n")
            append("ETag: $ETAG\r\nAccept-Ranges: bytes\r\nContent-Length: ${body.size}\r\nConnection: close\r\n")
            if (range != null) append("Content-Range: bytes $start-${payload.lastIndex}/${payload.size}\r\n")
            append("\r\n")
        }.toByteArray(Charsets.US_ASCII))
        if (dropFirst && ranges.size == 1 && range == null) {
            output.write(payload, 0, PREFIX); output.flush()
            check(release.await(10, TimeUnit.SECONDS))
        } else { output.write(body); output.flush() }
    }
    fun assertHealthy() { failure.get()?.let { throw AssertionError("Resume fixture failed", it) } }
    override fun close() {
        closed = true; release.countDown(); server.close(); sockets.forEach { it.close() }; workers.shutdownNow()
        check(workers.awaitTermination(5, TimeUnit.SECONDS))
        assertHealthy()
    }
    companion object {
        const val PREFIX = 64 * 1024
        const val ETAG = "W/\"40025-12345678\""
    }
}
