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
internal class FolderLinkHttpEndpoint(
    private val v2: Boolean,
    private val viewerFixtures: Boolean = false,
    private val screenshotCapture: Boolean = false,
    private val identityCapture: Boolean = false,
    private val nestedFixtures: Boolean = false,
) : Closeable {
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
                check(scope == ROOT || scope == EXTERNAL || screenshotCapture && scope == CAPTURE_ROOT ||
                    identityCapture && scope == CAPTURE_IDENTITY_PARENT)
                val selected = request.query.getValue("path")
                if (selected == "" && holdDiscovery) {
                    discoveryStarted.countDown()
                    check(releaseDiscovery.await(10, TimeUnit.SECONDS))
                }
                val nodes = when (scope to selected) {
                    CAPTURE_IDENTITY_PARENT to "" ->
                        listOf("LICENSE" to "file", CAPTURE_IDENTITY_APK to "file")
                    CAPTURE_ROOT to "" -> listOf(
                        "LICENSE" to "file",
                        (if (v2) "README.md" else "oc-remote-icon.png") to "file",
                        "app/" to "directory",
                    )
                    CAPTURE_ROOT to "app" -> listOf("app/build/" to "directory")
                    CAPTURE_ROOT to "app/build" -> listOf("app/build/outputs/" to "directory")
                    CAPTURE_ROOT to "app/build/outputs" -> listOf("app/build/outputs/apk/" to "directory")
                    CAPTURE_ROOT to "app/build/outputs/apk" -> listOf("app/build/outputs/apk/full/" to "directory")
                    CAPTURE_ROOT to "app/build/outputs/apk/full" -> listOf("app/build/outputs/apk/full/debug/" to "directory")
                    CAPTURE_ROOT to CAPTURE_RELATIVE_APK_DIRECTORY ->
                        listOf("$CAPTURE_RELATIVE_APK_DIRECTORY/$CAPTURE_APK_NAME" to "file")
                    ROOT to "" -> listOf("docs.v2/" to "directory", "LICENSE" to "file", "README.md" to "file") +
                        if (viewerFixtures) listOf("image.png" to "file", "sample-build.apk" to "file") else emptyList()
                    ROOT to "docs.v2" -> listOf("docs.v2/inside.txt" to "file") +
                        if (nestedFixtures) listOf("docs.v2/deeper/" to "directory") else emptyList()
                    ROOT to "docs.v2/deeper" -> emptyList()
                    EXTERNAL to "" -> listOf("guide.md" to "file")
                    else -> error("Unexpected listing $selected")
                }
                val entries = buildJsonArray { nodes.forEach { (entry, type) -> add(buildJsonObject {
                    put("path", entry); put("type", type)
                    if (!v2) { put("name", entry.trimEnd('/').substringAfterLast('/')); put("ignored", false) }
                    if (entry == "sample-build.apk") put("size", 5_242_880)
                    if (entry.endsWith("/$CAPTURE_APK_NAME") || entry == CAPTURE_IDENTITY_APK) {
                        val size = androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("viewerApkBytes")
                        put("size", requireNotNull(size).toLong())
                    }
                }) } }
                200 to if (v2) """{"data":$entries}""" else entries.toString()
            }
            "/api/fs/find" -> {
                check(v2 && request.query["query"] == "README" && request.query["type"] == "file")
                check(URLDecoder.decode(headers.getValue("x-opencode-directory"), "UTF-8") == ROOT)
                200 to """{"data":[{"path":"README.md","type":"file"}]}"""
            }
            "/api/fs/read/inside.txt", "/api/fs/read/LICENSE", "/api/fs/read/README.md", "/api/fs/read/guide.md", "/file/content" -> {
                val file = request.query["path"] ?: path.substringAfterLast('/')
                if (screenshotCapture && file == "oc-remote-icon.png") {
                    200 to buildJsonObject {
                        put("type", "binary")
                        put("encoding", "base64")
                        put("mimeType", "image/png")
                        put("content", android.util.Base64.encodeToString(captureAsset("oc-remote-icon.png"), android.util.Base64.NO_WRAP))
                    }.toString()
                } else if (viewerFixtures && file == "image.png" && !v2) {
                    200 to buildJsonObject {
                        put("type", "binary")
                        put("encoding", "base64")
                        put("mimeType", "image/png")
                        put("content", "iVBORw0KGgoAAAANSUhEUgAAABgAAAAUCAIAAAAY12rUAAAAH0lEQVR4nGMUS97CQA3ARBVTRg0aNWjUoFGDRg3CAwAp2QFVH4CTkQAAAABJRU5ErkJggg==")
                    }.toString()
                } else {
                    check(file in listOf("inside.txt", "LICENSE", "README.md", "guide.md")) { "A folder was read as a file: $file" }
                    val text = when (file) {
                        "LICENSE" -> if (screenshotCapture) captureAsset("LICENSE").decodeToString() else "Folder fixture contents"
                        "README.md" -> if (screenshotCapture && v2) CAPTURE_MARKDOWN
                            else "[Open external guide]($EXTERNAL/guide.md)"
                        "guide.md" -> "External fixture guide"
                        else -> "Folder fixture contents"
                    }
                    200 to if (v2) text else buildJsonObject {
                        put("type", "text"); put("content", text)
                    }.toString()
                }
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
    private fun captureAsset(name: String): ByteArray {
        val cache = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        return java.io.File(cache, "viewer-capture-input/$name").readBytes()
    }
    override fun close() {
        closed = true; releaseDiscovery.countDown(); listener.close(); sockets.forEach { it.close() }
        executor.shutdownNow(); check(executor.awaitTermination(5, TimeUnit.SECONDS)); assertHealthy()
    }
    companion object {
        const val ROOT = "/fixture project/100% Отчёт"
        const val EXTERNAL = "/fixture-external"
        const val CAPTURE_ROOT = "/fixture-workspace/oc-remote"
        const val CAPTURE_RELATIVE_APK_DIRECTORY = "app/build/outputs/apk/full/debug"
        const val CAPTURE_APK_NAME = "app-full-debug.apk"
        const val CAPTURE_IDENTITY_PARENT =
            "/fixture-workspace/apks"
        const val CAPTURE_IDENTITY_APK = "OC-Remote-full-debug.apk"
        const val CAPTURE_MARKDOWN_HEADING = "Проверка предпросмотра"
        const val CAPTURE_MARKDOWN = "# $CAPTURE_MARKDOWN_HEADING\n\n" +
            "Это **форматированный текст**. В режиме исходника видны символы Markdown.\n\n" +
            "1. Предпросмотр\n2. Исходный текст\n\n```kotlin\nval preview = true\n```"
    }
}
