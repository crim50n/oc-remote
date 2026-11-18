package dev.minios.ocremote.files

import kotlinx.serialization.json.*
import java.io.BufferedInputStream
import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Device-local, read-only fixture. It exposes metadata; it never touches a server filesystem. */
internal class FolderLinkHttpEndpoint(private val v2: Boolean) : Closeable {
    data class Request(val uri: URI, val headers: Map<String, String>) {
        val query = uri.rawQuery.orEmpty().split('&').filter { it.isNotEmpty() }.associate {
            val pair = it.split('=', limit = 2)
            URLDecoder.decode(pair[0], "UTF-8") to URLDecoder.decode(pair.getOrElse(1) { "" }, "UTF-8")
        }
    }
    private val listener = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    val url = "http://127.0.0.1:${listener.localPort}"
    val requests = CopyOnWriteArrayList<Request>()
    val discoveryStarted = CountDownLatch(1)
    val releaseDiscovery = CountDownLatch(1)
    @Volatile var holdDiscovery = false
    @Volatile var expectedAuthorization: String? = null
    @Volatile private var closed = false
    private val sockets = java.util.concurrent.ConcurrentHashMap.newKeySet<Socket>()
    private val failure = AtomicReference<Throwable?>()
    private val executor = Executors.newCachedThreadPool()
    init {
        executor.execute {
            try {
                while (!closed) {
                    val socket = listener.accept()
                    sockets.add(socket)
                    executor.execute {
                        try { socket.use(::serve) }
                        catch (e: Throwable) { if (!closed) failure.compareAndSet(null, e) }
                        finally { sockets.remove(socket) }
                    }
                }
            } catch (e: Throwable) { if (!closed) failure.compareAndSet(null, e) }
        }
    }

    private fun serve(socket: Socket) {
        socket.soTimeout = 10_000
        val input = BufferedInputStream(socket.getInputStream())
        fun line(): String {
            val result = StringBuilder()
            while (true) {
                val ch = input.read(); check(ch >= 0)
                if (ch == 10) return result.toString().removeSuffix("\r")
                check(result.length < 16_384); result.append(ch.toChar())
            }
        }
        val start = line().split(' ')
        check(start[0] == "GET" || start[0] == "POST" && v2 && start[1].startsWith("/api/experimental/fs/watch"))
        val headers = buildMap {
            while (true) {
                val value = line(); if (value.isEmpty()) break
                put(value.substringBefore(':').lowercase(), value.substringAfter(':').trim())
            }
        }
        val request = Request(URI(start[1]), headers)
        check(headers["authorization"] == expectedAuthorization) { "Wrong fixture authorization binding" }
        repeat(headers["content-length"]?.toInt() ?: 0) { check(input.read() >= 0) }
        requests += request
        val path = request.uri.path
        val (status, body) = when (path) {
            "/api/info" -> if (v2) 200 to """{"version":"2.2.5"}""" else 404 to "{}"
            "/global/health" -> 200 to """{"healthy":true,"version":"1.19.5"}"""
            "/api/experimental/fs/watch" -> 204 to ""
            "/api/fs/list", "/file" -> {
                check(path == if (v2) "/api/fs/list" else "/file")
                val scope = URLDecoder.decode(headers.getValue("x-opencode-directory"), "UTF-8")
                check(scope == ROOT || scope == EXTERNAL)
                val selected = request.query.getValue("path")
                if (selected == "" && holdDiscovery) {
                    discoveryStarted.countDown()
                    check(releaseDiscovery.await(10, TimeUnit.SECONDS))
                }
                val nodes = when (scope to selected) {
                    ROOT to "" -> listOf("docs.v2/" to "directory", "LICENSE" to "file", "README.md" to "file")
                    ROOT to "docs.v2" -> listOf("docs.v2/inside.txt" to "file")
                    EXTERNAL to "" -> listOf("guide.md" to "file")
                    else -> error("Unexpected listing $selected")
                }
                val entries = buildJsonArray { nodes.forEach { (entry, type) -> add(buildJsonObject {
                    put("path", entry); put("type", type)
                    if (!v2) { put("name", entry.trimEnd('/').substringAfterLast('/')); put("ignored", false) }
                }) } }
                200 to if (v2) """{"data":$entries}""" else entries.toString()
            }
            "/api/fs/read/inside.txt", "/api/fs/read/LICENSE", "/api/fs/read/README.md", "/api/fs/read/guide.md", "/file/content" -> {
                val file = request.query["path"] ?: path.substringAfterLast('/')
                check(file in listOf("inside.txt", "LICENSE", "README.md", "guide.md")) { "A folder was read as a file: $file" }
                val text = when (file) {
                    "README.md" -> "[Open external guide]($EXTERNAL/guide.md)"
                    "guide.md" -> "External fixture guide"
                    else -> "Folder fixture contents"
                }
                200 to if (v2) text else buildJsonObject { put("type", "text"); put("content", text) }.toString()
            }
            else -> error("Unexpected fixture request $path")
        }
        val bytes = body.toByteArray()
        val contentType = if (v2 && path.startsWith("/api/fs/read/")) "text/plain" else "application/json"
        try {
            socket.getOutputStream().apply {
                write(("HTTP/1.1 $status Fixture\r\nContent-Type: $contentType\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray())
                write(bytes); flush()
            }
        } catch (_: java.net.SocketException) { /* A cancelled request may close its socket before the held reply. */ }
    }

    fun assertHealthy() { failure.get()?.let { throw AssertionError("Folder fixture failed", it) } }
    override fun close() {
        closed = true; releaseDiscovery.countDown(); listener.close(); sockets.forEach { it.close() }
        executor.shutdownNow(); check(executor.awaitTermination(5, TimeUnit.SECONDS)); assertHealthy()
    }
    companion object {
        const val ROOT = "/fixture project/100% Отчёт"
        const val EXTERNAL = "/fixture-external"
    }
}
