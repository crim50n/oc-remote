package dev.minios.ocremote.chat

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertTrue
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Strict, device-local V2 peer. REST and SSE use separate actual OkHttp sockets. */
internal class NativeChatLoopbackServer(
    private val json: Json,
    private val modelPickerChecks: Boolean = false,
    private val offlineTabChecks: Boolean = false,
    private val revertImages: RevertImages? = null,
) : Closeable {
    data class Request(val method: String, val uri: URI, val headers: Map<String, String>, val body: String)

    private class Stream(val socket: Socket) {
        val released = CountDownLatch(1)
    }

    class HeldRequest(
        private val operation: String,
        private val onClose: (HeldRequest) -> Unit = {},
    ) : Closeable {
        val captured = CountDownLatch(1)
        private val released = CountDownLatch(1)

        fun awaitRelease() {
            captured.countDown()
            check(released.await(30, TimeUnit.SECONDS)) { "$operation was not released" }
        }

        override fun close() {
            released.countDown()
            onClose(this)
        }
    }

    private val listener = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    val url = "http://127.0.0.1:${listener.localPort}"
    val port: Int get() = listener.localPort
    val webPath = "/server/${Base64.getUrlEncoder().withoutPadding().encodeToString(url.toByteArray())}/session/$SESSION_ID"
    val requests = CopyOnWriteArrayList<Request>()
    val historyResponses = CopyOnWriteArrayList<String>()
    val streamOpens = AtomicInteger()
    val streamDrops = AtomicInteger()
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val failure = AtomicReference<Throwable?>()
    private val nextRunningStatusHold = AtomicReference<HeldRequest?>()
    private val nextSseOpenHold = AtomicReference<HeldRequest?>()
    private val nextRootCatalogHold = AtomicReference<HeldRequest?>()
    private val sessionMetadataHold = AtomicReference<HeldRequest?>()
    private val nextHistoryHold = AtomicReference<HeldRequest?>()
    private val olderHistoryHold = AtomicReference<HeldRequest?>()
    private val nextHistoryStatus = AtomicReference<String?>()
    private val nextPromptStatus = AtomicReference<String?>()
    private val nextRevertStageHold = AtomicReference<HeldRequest?>()
    private var rejectRevert = false
    private val workers = Executors.newCachedThreadPool { task ->
        Thread(task, "native-chat-loopback").apply { isDaemon = true }
    }
    private val monitor = Any()
    private var stream: Stream? = null
    private var prompt: JsonObject? = null
    private var legacyRevertPrompt: JsonObject? = null
    private var delivered = false
    private var interrupted = false
    private var recovered = false
    private var sequence = 0
    private var tabSessionJson = SESSION_JSON
    private data class InboxEntry(val id: String, val delivery: String, val payload: JsonObject, val created: Long)
    private val externalInbox = linkedMapOf<String, InboxEntry>()
    val externalQueueMutation = CountDownLatch(1)
    private val releaseExternalQueueMutation = CountDownLatch(1)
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
        // A cancelled OkHttp call can close a newly connected socket without sending a request.
        // Once a byte arrives, incomplete request lines, headers and bodies remain errors.
        input.mark(1)
        if (input.read() == -1) return
        input.reset()
        val start = line(input).split(' ')
        check(start.size == 3 && start[2] == "HTTP/1.1")
        val headers = buildMap {
            var count = 0
            while (true) {
                val value = line(input)
                if (value.isEmpty()) break
                check(++count <= 64)
                val separator = value.indexOf(':')
                check(separator > 0)
                put(value.substring(0, separator).lowercase(Locale.US), value.substring(separator + 1).trim())
            }
        }
        if (headers["expect"].equals("100-continue", true)) {
            socket.getOutputStream().apply {
                write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.US_ASCII))
                flush()
            }
        }
        val body = if (headers["transfer-encoding"].equals("chunked", true)) {
            ByteArrayOutputStream().use { output ->
                while (true) {
                    val count = line(input).substringBefore(';').toInt(16)
                    check(count >= 0 && output.size() + count <= MAX_BODY)
                    if (count == 0) {
                        while (line(input).isNotEmpty()) { /* Trailers. */ }
                        break
                    }
                    output.write(exactly(input, count))
                    check(line(input).isEmpty())
                }
                output.toByteArray()
            }
        } else exactly(input, headers["content-length"]?.toInt() ?: 0)
        val request = Request(start[0], URI(start[1]), headers, body.toString(Charsets.UTF_8))
        requests += request

        if (offlineTabChecks && request.method == "GET") {
            val title = when (request.uri.path) {
                webPath -> WEB_SESSION_TITLE
                // WebView still probes this legacy path. V2 serves its SPA shell here, not health JSON.
                WEB_BOOTSTRAP_PATH, "/favicon.ico" -> "Loopback web shell"
                else -> null
            }
            if (title != null) {
                try {
                    respond(socket, "200 OK", "<!doctype html><title>$title</title>", "text/html")
                } catch (error: java.net.SocketException) {
                    // Chromium may abandon a document or favicon during navigation. The tab test
                    // separately requires the real session document to finish loading.
                    if (error.message != "Broken pipe" && error.message != "Connection reset by peer") throw error
                }
                return
            }
        }
        if (request.method == "GET" && request.uri.path == if (revertImages?.legacy == true) "/global/event" else "/api/event") {
            nextSseOpenHold.getAndSet(null)?.awaitRelease()
            val opened = Stream(socket)
            synchronized(monitor) {
                check(stream == null) { "Only one SSE subscriber is expected" }
                socket.getOutputStream().apply {
                    write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n" +
                        "Connection: close\r\n\r\n: ready\n\n").toByteArray(Charsets.US_ASCII))
                    flush()
                }
                stream = opened
                streamOpens.incrementAndGet()
            }
            // Explicitly released by dropSse()/close(); no sleeps, heartbeat timer or retry loop.
            val streamTimeout = if (revertImages == null) 60L else 240L
            check(opened.released.await(streamTimeout, TimeUnit.SECONDS)) { "SSE fixture was not released" }
            return
        }

        if (revertImages != null) {
            try {
                if (serveRevertScenario(socket, request, revertImages)) return
            } catch (error: java.net.SocketException) {
                if (!backgroundReadCancelled(request, error)) throw error
                return
            }
        }

        if (request.method == "POST" && request.uri.path == "$SESSION_PATH/prompt") {
            nextPromptStatus.getAndSet(null)?.let { status ->
                respond(socket, status, """{"type":"invalid","message":"Rejected quote fixture"}""")
                return
            }
        }

        if (request.method == "PATCH" && request.uri.path == "$SESSION_PATH/inbox/$REST_QUEUE_ID") {
            externalQueueMutation.countDown()
            check(releaseExternalQueueMutation.await(30, TimeUnit.SECONDS))
        }
        val status = when (request.method to request.uri.path) {
            "GET" to "$SESSION_PATH/message/$SSE_QUEUE_ID" -> "404 Not Found"
            "GET" to "$SESSION_PATH/message" -> nextHistoryStatus.getAndSet(null) ?: "200 OK"
            else -> "200 OK"
        }
        val response = synchronized(monitor) { route(request) }
        if (request.method == "GET") when (request.uri.path) {
            SESSION_PATH -> sessionMetadataHold.get()?.awaitRelease()
            "$SESSION_PATH/message" -> {
                val hold = if (historyCursor(request) == SHELL_HISTORY_CURSOR) olderHistoryHold else nextHistoryHold
                hold.getAndSet(null)?.awaitRelease()
            }
            "/api/session" -> if (isRootCatalog(request)) nextRootCatalogHold.getAndSet(null)?.awaitRelease()
        }
        if (request.method == "GET" && request.uri.path == "/api/session/active" && response == RUNNING_STATUS) {
            // Capture just before interrupt, but release after it without blocking SSE or other HTTP.
            nextRunningStatusHold.getAndSet(null)?.awaitRelease()
        }
        try {
            respond(socket, status, response)
        } catch (error: java.net.SocketException) {
            // Recreating the revert ViewModel or remounting the quote composer cancels reads
            // from the old chat composition. Prompt writes and SSE stay strict.
            if (!backgroundReadCancelled(request, error)) {
                throw IOException("Native fixture response interrupted for ${request.method} ${request.uri.path}", error)
            }
        }
    }

    private fun backgroundReadCancelled(request: Request, error: java.net.SocketException): Boolean {
        val quoting = synchronized(monitor) { quoteSource != null }
        return (revertImages != null || quoting) && request.method == "GET" && (request.uri.path in setOf(
            SESSION_PATH, "/api/agent", "/api/command", "/api/model", "/api/model/default", "/api/config",
            "/api/provider", "/api/permission/request", "/api/form", "/api/session/active",
            "$SESSION_PATH/inbox", "/api/session", "/api/experimental/job",
            "/session/$SESSION_ID", "/session/$SESSION_ID/children",
            "/session/status", "/command", "/provider", "/agent", "/config", "/permission", "/question",
        ) || quoting && request.uri.path == "$SESSION_PATH/message") &&
            error.message in setOf("Broken pipe", "Connection reset by peer")
    }

    private fun respond(socket: Socket, status: String, body: String, contentType: String = "application/json") {
        respond(socket, status, body.toByteArray(Charsets.UTF_8), contentType)
    }

    private fun respond(socket: Socket, status: String, bytes: ByteArray, contentType: String) {
        socket.getOutputStream().apply {
            write(("HTTP/1.1 $status\r\nContent-Type: $contentType\r\n" +
                "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
            write(bytes)
            flush()
        }
    }

    private fun serveRevertScenario(socket: Socket, request: Request, fixture: RevertImages): Boolean {
        val path = request.uri.path
        val legacyPath = "/session/$SESSION_ID"
        val revertPath = if (fixture.legacy) "$legacyPath/revert" else "$SESSION_PATH/revert/stage"
        if (request.method == "POST" && path == revertPath) {
            val body = json.parseToJsonElement(request.body).jsonObject
            check(body["messageID"]?.jsonPrimitive?.content == REVERT_MESSAGE_ID)
            val failed = synchronized(monitor) {
                if (rejectRevert) {
                    rejectRevert = false
                    true
                } else {
                    val session = json.parseToJsonElement(tabSessionJson).jsonObject
                    val revert = buildJsonObject { put("messageID", REVERT_MESSAGE_ID) }
                    tabSessionJson = JsonObject(session + mapOf("revert" to revert, "time" to json.parseToJsonElement(
                        """{"created":1000,"updated":4000}""",
                    ))).toString()
                    if (!fixture.legacy) emit("session.revert.staged", """{"sessionID":"$SESSION_ID","revert":$revert}""", 4000)
                    false
                }
            }
            if (!failed) nextRevertStageHold.getAndSet(null)?.awaitRelease()
            // V1 must enforce HTTP status even when the response happens to decode as a Session.
            respond(socket, if (failed) "409 Conflict" else "200 OK", if (fixture.legacy) legacySession() else "{}")
            return true
        }
        if (!fixture.legacy && request.method == "GET" && path == "/api/experimental/media/${fixture.hash}") {
            respond(socket, "200 OK", fixture.jpeg, "image/jpeg")
            return true
        }
        if (!fixture.legacy && request.method == "GET" && path == "$SESSION_PATH/message") {
            check(request.headers["x-opencode-capabilities"] == "experimental-media-uri")
            val messages = synchronized(monitor) {
                listOfNotNull(fixture.v2Message(), prompt?.let {
                    """{"id":${it["id"]},"type":"user","text":${it["text"]},"time":{"created":5000}}"""
                })
            }
            respond(socket, "200 OK", """{"data":[${messages.joinToString(",")}]}""")
            return true
        }
        if (!fixture.legacy) return false
        if (request.method == "POST" && path == "$legacyPath/prompt_async") {
            synchronized(monitor) {
                check(legacyRevertPrompt == null) { "Unexpected duplicate/resend" }
                legacyRevertPrompt = json.parseToJsonElement(request.body).jsonObject
            }
            respond(socket, "204 No Content", "")
            return true
        }
        if (request.method != "GET") return false
        val response = when (path) {
            "/api/info" -> { respond(socket, "404 Not Found", "{}"); return true }
            "/global/health" -> """{"healthy":true,"version":"1.15.0"}"""
            legacyPath -> legacySession()
            "$legacyPath/message" -> synchronized(monitor) {
                val confirmed = legacyRevertPrompt?.getValue("messageID")?.let { id ->
                    """{"info":{"id":$id,"sessionID":"$SESSION_ID","role":"user","time":{"created":5000}},"parts":[]}"""
                }
                listOfNotNull(fixture.v1Message(), confirmed).joinToString(",", "[", "]")
            }
            "$legacyPath/children", "/command", "/permission", "/question" -> "[]"
            "/agent" -> """[{"name":"build","mode":"primary"}]"""
            "/session/status", "/config", "/global/config" -> "{}"
            "/provider" -> """{"all":[{"id":"fixture","name":"Loopback only","models":{"controlled":{"id":"controlled","name":"Controlled fixture"}}}],"default":{"fixture":"controlled"},"connected":["fixture"]}"""
            "/config/providers" -> """{"providers":[],"default":{}}"""
            else -> return false
        }
        respond(socket, "200 OK", response)
        return true
    }

    private fun legacySession(): String = synchronized(monitor) {
        val session = json.parseToJsonElement(tabSessionJson).jsonObject
        JsonObject(session + ("directory" to JsonPrimitive(DIRECTORY))).toString()
    }

    fun failNextRevert() = synchronized(monitor) { rejectRevert = true }
    fun holdNextRevertStage() = hold(nextRevertStageHold, "Revert stage response")

    class RevertImages(val legacy: Boolean, png: ByteArray, val jpeg: ByteArray) {
        val pngBase64: String = Base64.getEncoder().encodeToString(png)
        val jpegBase64: String = Base64.getEncoder().encodeToString(jpeg)
        val hash: String = java.security.MessageDigest.getInstance("SHA-256").digest(jpeg)
            .joinToString("") { "%02x".format(it) }
        val pngUrl = "data:image/png;base64,$pngBase64"
        val jpegUrl = "data:image/jpeg;base64,$jpegBase64"
        val mediaUrl = "media:$hash"

        fun v2Message() = """
            {"id":"$REVERT_MESSAGE_ID","type":"user","text":"$REVERT_TEXT","time":{"created":2000},
             "files":[{"mime":"image/png","name":"first.png","data":"$pngBase64","source":{"type":"inline"}},
                      {"mime":"image/jpeg","name":"second.jpg","uri":"$mediaUrl","source":{"type":"inline"}}],
             "skills":[{"name":"review","text":"Not original prompt text"}]}
        """.trimIndent()

        fun v1Message(): String {
            val partIdentity = """"sessionID":"$SESSION_ID","messageID":"$REVERT_MESSAGE_ID""""
            return """
                {"info":{"id":"$REVERT_MESSAGE_ID","sessionID":"$SESSION_ID","role":"user","time":{"created":2000}},
                 "parts":[{"type":"text","id":"text",$partIdentity,"text":"$REVERT_TEXT"},
                          {"type":"text","id":"synthetic",$partIdentity,"synthetic":true,"text":"Not original prompt text"},
                          {"type":"file","id":"png",$partIdentity,"mime":"image/png","filename":"first.png","url":"$pngUrl"},
                          {"type":"file","id":"jpeg",$partIdentity,"mime":"image/jpeg","filename":"second.jpg","url":"$jpegUrl"}]}
            """.trimIndent()
        }
    }

    private fun route(request: Request): String = when (request.method to request.uri.path) {
        "GET" to "/api/info" -> """{"version":"2.2.5","capabilities":{"persistentPty":false}}"""
        "GET" to "/api/project" -> {
            check(offlineTabChecks)
            """[{"id":"fixture-project","canonical":"$DIRECTORY"}]"""
        }
        "GET" to SESSION_PATH -> """{"data":$tabSessionJson}"""
        "GET" to "/api/session" -> {
            if (offlineTabChecks && isRootCatalog(request)) """{"data":[$tabSessionJson]}"""
            else {
                check(request.uri.rawQuery.orEmpty().contains("parentID=$SESSION_ID")) { "Expected child-session read" }
                """{"data":[]}"""
            }
        }
        "GET" to "$SESSION_PATH/message" -> history(request).also { historyResponses += it }
        "GET" to "$SESSION_PATH/inbox" -> {
            val item = prompt?.takeUnless { delivered }?.let {
                """{"id":${it["id"]},"sessionID":"$SESSION_ID","type":"user","delivery":"steer","payload":{"text":${it["text"]},"metadata":${it["metadata"]}},"time":{"created":2000}}"""
            }
            val external = externalInbox.values.map {
                """{"id":"${it.id}","sessionID":"$SESSION_ID","type":"user","delivery":"${it.delivery}","payload":${it.payload},"time":{"created":${it.created}}}"""
            }
            """{"data":[${(listOfNotNull(item) + external).joinToString(",")}]}"""
        }
        "PATCH" to "$SESSION_PATH/inbox/$REST_QUEUE_ID" -> {
            val delivery = json.parseToJsonElement(request.body).jsonObject.getValue("delivery").jsonPrimitive.content
            check(delivery == "steer")
            externalInbox[REST_QUEUE_ID] = externalInbox.getValue(REST_QUEUE_ID).copy(delivery = delivery)
            emit("session.inbox.delivery.changed", """{"sessionID":"$SESSION_ID","inboxID":"$REST_QUEUE_ID","delivery":"$delivery"}""")
            "{}"
        }
        "DELETE" to "$SESSION_PATH/inbox/$SSE_QUEUE_ID" -> {
            checkNotNull(externalInbox.remove(SSE_QUEUE_ID))
            "{}"
        }
        "GET" to "$SESSION_PATH/message/$SSE_QUEUE_ID" -> "{}"
        "GET" to "/api/session/active" -> if ((prompt != null && !interrupted) || externalInbox.isNotEmpty())
            RUNNING_STATUS else """{"data":{}}"""
        "GET" to "/api/experimental/job" -> {
            val params = request.uri.rawQuery.orEmpty().split('&').toSet()
            check("sessionID=$SESSION_ID" in params && "descendants=true" in params)
            check(params.none { it.startsWith("kind=") } || "kind=shell" in params)
            """{"data":[]}"""
        }
        "GET" to "/api/provider" -> """{"data":[{"id":"fixture","name":"Loopback only","activation":"enabled"}]}"""
        "GET" to "/api/model" -> if (modelPickerChecks) {
            """{"data":[
                {"id":"controlled","providerID":"fixture","name":"Controlled fixture","enabled":true,"type":"chat","variants":[{"id":"low"}]},
                {"id":"reasoner","providerID":"fixture","name":"Reasoner fixture","enabled":true,"type":"chat","variants":[{"id":"high"},{"id":"medium"}]},
                {"id":"plain","providerID":"fixture","name":"Plain fixture","enabled":true,"type":"chat"}
            ]}"""
        } else {
            """{"data":[{"id":"controlled","providerID":"fixture","name":"Controlled fixture","enabled":true,"type":"chat","limit":{"context":8192,"output":1024}}]}"""
        }
        "GET" to "/api/model/default" -> """{"data":{"providerID":"fixture","id":"controlled"}}"""
        "POST" to "$SESSION_PATH/model" -> {
            check(modelPickerChecks)
            "{}"
        }
        "GET" to "/api/config" -> "[]"
        "GET" to "/api/agent" -> """{"data":[{"id":"build","mode":"primary"}]}"""
        "GET" to "/api/command", "GET" to "/api/permission/request", "GET" to "/api/form" -> """{"data":[]}"""
        "POST" to "$SESSION_PATH/prompt" -> {
            check(prompt == null) { "Unexpected duplicate/resend" }
            prompt = json.parseToJsonElement(request.body).jsonObject.also {
                check(it.getValue("id").jsonPrimitive.content.isNotBlank())
            }
            emit("session.inbox.enqueued", """{"sessionID":"$SESSION_ID","inboxID":${prompt!!["id"]},"item":{"type":"user","delivery":"steer","payload":{"text":${prompt!!["text"]},"metadata":${prompt!!["metadata"]}}}}""")
            "{}"
        }
        "POST" to "$SESSION_PATH/interrupt" -> {
            check(delivered && !interrupted) { "Interrupt must follow the streamed answer" }
            interrupted = true
            emit("session.text.ended", """$TEXT_DATA,"text":"$STREAMED_TEXT"}""")
            emit("session.step.ended", """{"sessionID":"$SESSION_ID","assistantMessageID":"$ANSWER_ID","finish":"stop","cost":0,"tokens":{}}""")
            emit("session.execution.interrupted", """{"sessionID":"$SESSION_ID"}""")
            "{}"
        }
        else -> error("Unexpected native chat request: ${request.method} ${request.uri}")
    }

    private var footerTestText: String? = null
    private var timelineSize = 0
    private var emptyHistory = false
    private var pagedShellHistory = false
    private var quoteSource: String? = null

    fun seedFooterTestInput(text: String) = synchronized(monitor) { footerTestText = text }
    fun seedTimeline(size: Int) = synchronized(monitor) { timelineSize = size }
    fun seedPagedShellHistory() = synchronized(monitor) { pagedShellHistory = true }
    fun serveEmptyHistory() = synchronized(monitor) { emptyHistory = true }
    fun failNextHistory() { check(nextHistoryStatus.compareAndSet(null, "500 Internal Server Error")) }
    fun rejectNextPrompt() { check(nextPromptStatus.compareAndSet(null, "422 Unprocessable Entity")) }
    fun seedQuoteSource(markdown: String) = synchronized(monitor) { quoteSource = markdown }

    /** Until interrupt, no REST response contains the answer: displaying it proves SSE delivery. */
    private fun history(request: Request): String {
        if (pagedShellHistory) return shellHistoryPage(request)
        if (emptyHistory) return """{"data":[]}"""
        val messages = mutableListOf(CACHED_MESSAGE)
        repeat(timelineSize) { index ->
            messages += """{"id":"msg_timeline_$index","type":"user","text":"Timeline checkpoint $index","time":{"created":${1100 + index}}}"""
        }
        footerTestText?.let {
            messages += """{"id":"$FOOTER_TEST_ID","type":"user","text":${JsonPrimitive(it)},"time":{"created":1500}}"""
        }
        quoteSource?.let {
            messages += """{"id":"msg_fixture_quote_source","type":"assistant","time":{"created":1600,"completed":1700},"content":[{"type":"text","text":${JsonPrimitive(it)}}]}"""
        }
        if (delivered) messages += """{"id":${prompt!!["id"]},"type":"user","agent":"build","text":${prompt!!["text"]},"metadata":${prompt!!["metadata"]},"time":{"created":2000}}"""
        if (interrupted) messages += """{"id":"$ANSWER_ID","type":"assistant","agent":"build","model":{"providerID":"fixture","id":"controlled"},"time":{"created":3000,"completed":4000},"finish":"stop","content":[{"type":"text","text":"$STREAMED_TEXT"}]}"""
        if (recovered) messages += """{"id":"msg_recovered","type":"user","text":"$RECOVERED_TEXT","time":{"created":5000}}"""
        return """{"data":[${messages.joinToString(",")}]}"""
    }

    private fun historyCursor(request: Request): String? = request.uri.rawQuery.orEmpty().split('&')
        .singleOrNull { it.startsWith("cursor=") }?.substringAfter('=')

    private fun shellHistoryPage(request: Request): String = when (val cursor = historyCursor(request)) {
        null -> {
            check("order=desc" in request.uri.rawQuery.orEmpty().split('&'))
            val tools = SHELL_CARD_TITLES.mapIndexed { index, title ->
                """{"type":"tool","id":"tool_fixture_shell_$index","name":"bash",
                    "time":{"created":2000,"completed":2001},
                    "state":{"status":"completed","input":{"command":"printf fixture_$index"},
                    "metadata":{"title":${JsonPrimitive(title)}},
                    "content":[{"type":"text","text":"Fixture output $index"}]}}"""
            }
            val assistant = """{"id":"$SHELL_HISTORY_ASSISTANT_ID","type":"assistant","agent":"build",
                "model":{"providerID":"fixture","id":"controlled"},"time":{"created":2000,"completed":2001},
                "finish":"stop","content":[${tools.joinToString(",")}]}"""
            // The cards are the first turn shown before restoration; enough newer turns keep
            // the saved anchor away from the bottom after prepending the older page.
            val newer = (9 downTo 1).map { index ->
                """{"id":"msg_shell_history_$index","type":"user","text":"Newer checkpoint $index",
                    "time":{"created":${2100 + index}}}"""
            }
            """{"data":[${(newer + assistant).joinToString(",")}],"cursor":{"next":"$SHELL_HISTORY_CURSOR"}}"""
        }
        SHELL_HISTORY_CURSOR -> """{"data":[
            {"id":"$SHELL_HISTORY_ANCHOR_ID","type":"user","text":${JsonPrimitive(SHELL_HISTORY_ANCHOR_TEXT)},
             "time":{"created":1100}},
            $CACHED_MESSAGE
        ]}"""
        else -> error("Unexpected shell history cursor: $cursor")
    }

    fun startAnswer() = synchronized(monitor) {
        check(prompt != null && !delivered)
        delivered = true
        emit("session.inbox.delivered", """{"sessionID":"$SESSION_ID","inboxID":${prompt!!["id"]}}""")
        emit("session.execution.started", """{"sessionID":"$SESSION_ID"}""")
        emit("session.step.started", """{"sessionID":"$SESSION_ID","assistantMessageID":"$ANSWER_ID","agent":"build","model":{"providerID":"fixture","id":"controlled"}}""")
        emit("session.text.started", "$TEXT_DATA}")
        emit("session.text.delta", """$TEXT_DATA,"delta":"$STREAMED_TEXT"}""")
    }

    fun seedRestQueue(text: String) = synchronized(monitor) {
        externalInbox[REST_QUEUE_ID] = InboxEntry(
            REST_QUEUE_ID, "queue", buildJsonObject { put("text", text) }, System.currentTimeMillis(),
        )
    }

    fun emitExternalSteer(text: String) = synchronized(monitor) {
        // Skills are intentionally not representable by the local recovery store.
        val payload = buildJsonObject {
            put("text", text)
            put("skills", json.parseToJsonElement("""[{"name":"review"}]"""))
        }
        externalInbox[SSE_QUEUE_ID] = InboxEntry(SSE_QUEUE_ID, "steer", payload, System.currentTimeMillis())
        emit(
            "session.inbox.enqueued",
            """{"sessionID":"$SESSION_ID","inboxID":"$SSE_QUEUE_ID","item":{"type":"user","delivery":"steer","payload":$payload}}""",
            timestamp = externalInbox.getValue(SSE_QUEUE_ID).created,
        )
        emit("session.execution.started", """{"sessionID":"$SESSION_ID"}""")
    }

    fun releaseQueueMutation() = releaseExternalQueueMutation.countDown()

    fun holdNextRunningStatus() = hold(nextRunningStatusHold, "Running status")
    fun holdNextSseOpen() = hold(nextSseOpenHold, "SSE open")
    fun holdNextRootCatalog() = hold(nextRootCatalogHold, "Root session catalog")

    private fun isRootCatalog(request: Request) = "parentID=null" in request.uri.rawQuery.orEmpty().split('&')

    fun renameTabSession(title: String, updatedAt: Long) = synchronized(monitor) {
        check(offlineTabChecks)
        val name = JsonPrimitive(title)
        val session = json.parseToJsonElement(tabSessionJson).jsonObject
        val time = session.getValue("time").jsonObject
        check(updatedAt > time.getValue("updated").jsonPrimitive.content.toLong())
        tabSessionJson = JsonObject(session + mapOf(
            "title" to name,
            "time" to JsonObject(time + ("updated" to JsonPrimitive(updatedAt))),
        )).toString()
        emit("session.renamed", """{"sessionID":"$SESSION_ID","title":$name}""", timestamp = updatedAt)
    }

    // Foreground history and the background inbox poll both read this endpoint.
    // Hold every matching response so the poll cannot consume the route's delay.
    fun holdSessionMetadata(): HeldRequest =
        HeldRequest("Session metadata") { sessionMetadataHold.compareAndSet(it, null) }
            .also { check(sessionMetadataHold.compareAndSet(null, it)) }

    fun holdNextHistory() = hold(nextHistoryHold, "First history page")
    fun holdOlderShellHistory() = hold(olderHistoryHold, "Older shell history cursor")

    private fun hold(slot: AtomicReference<HeldRequest?>, operation: String) =
        HeldRequest(operation).also { check(slot.compareAndSet(null, it)) }

    private fun emit(type: String, data: String, timestamp: Long? = null) {
        val envelope = buildJsonObject {
            put("id", "evt_native_${++sequence}")
            put("type", type)
            put("created", timestamp ?: 3000L + sequence)
            put("location", json.parseToJsonElement("""{"directory":"$DIRECTORY"}"""))
            put("data", json.parseToJsonElement(data))
        }
        checkNotNull(stream).socket.getOutputStream().apply {
            write("data: $envelope\n\n".toByteArray(Charsets.UTF_8))
            flush()
        }
    }

    /** Actual TCP close of the established SSE; REST listener deliberately stays reachable. */
    fun dropSse() = synchronized(monitor) {
        val old = checkNotNull(stream)
        stream = null
        streamDrops.incrementAndGet()
        old.socket.close()
        old.released.countDown()
    }

    fun addHistoryWhileDisconnected() = synchronized(monitor) {
        check(stream == null && interrupted)
        recovered = true
    }

    fun renameOverReconnectedSse() = synchronized(monitor) {
        check(streamOpens.get() == 2 && recovered)
        emit("session.renamed", """{"sessionID":"$SESSION_ID","title":"$RECONNECTED_TITLE"}""")
    }

    fun assertHealthy() {
        failure.get()?.let { throw AssertionError("Native chat loopback failed", it) }
    }

    override fun close() {
        closed = true
        releaseQueueMutation()
        listener.close()
        synchronized(monitor) { stream?.let { it.socket.close(); it.released.countDown() }; stream = null }
        sockets.forEach { it.close() }
        workers.shutdownNow()
        assertTrue("Native chat HTTP workers must terminate", workers.awaitTermination(5, TimeUnit.SECONDS))
        assertHealthy()
    }

    private fun exactly(input: BufferedInputStream, count: Int): ByteArray {
        check(count in 0..MAX_BODY)
        val bytes = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read = input.read(bytes, offset, count - offset)
            if (read < 0) throw EOFException("Incomplete native chat request body")
            offset += read
        }
        return bytes
    }

    private fun line(input: BufferedInputStream): String {
        val bytes = ByteArrayOutputStream()
        while (bytes.size() < 8192) {
            val value = input.read()
            if (value < 0) throw EOFException("Incomplete native chat HTTP line")
            if (value == '\n'.code) {
                val data = bytes.toByteArray()
                check(data.lastOrNull() == '\r'.code.toByte())
                return String(data, 0, data.size - 1, Charsets.US_ASCII)
            }
            bytes.write(value)
        }
        error("Oversized native chat HTTP line")
    }

    companion object {
        const val FOOTER_TEST_ID = "msg_fixture_footer"
        const val REVERT_MESSAGE_ID = "msg_fixture_revert_images"
        const val REVERT_TEXT = "Please review both images"
        const val REST_QUEUE_ID = "msg_fixture_rest_queue"
        const val SSE_QUEUE_ID = "msg_fixture_sse_steer"
        const val SESSION_ID = "ses_native_fixture"
        const val SESSION_PATH = "/api/session/$SESSION_ID"
        const val DIRECTORY = "/native-chat-fixture"
        const val TITLE = "Native cached session"
        const val WEB_BOOTSTRAP_PATH = "/global/health"
        const val WEB_SESSION_TITLE = "Loopback session"
        const val CACHED_TEXT = "Cached native history"
        const val STREAMED_TEXT = "Answer delivered exclusively over SSE"
        const val RECOVERED_TEXT = "History refreshed after reconnect"
        const val RECONNECTED_TITLE = "Native stream reconnected"
        const val ANSWER_ID = "msg_native_answer"
        const val SHELL_HISTORY_CURSOR = "older-shell-history"
        const val SHELL_HISTORY_ANCHOR_ID = "msg_shell_history_anchor"
        const val SHELL_HISTORY_ANCHOR_TEXT = "Saved older checkpoint"
        const val SHELL_HISTORY_ASSISTANT_ID = "msg_shell_history_assistant"
        val SHELL_CARD_TITLES = listOf("Inspect fixture files", "Check fixture state", "Read fixture summary")
        const val SESSION_JSON = """{"id":"$SESSION_ID","title":"$TITLE","location":{"directory":"$DIRECTORY"},"agent":"build","model":{"providerID":"fixture","id":"controlled"},"time":{"created":1000,"updated":1000}}"""
        const val CACHED_MESSAGE = """{"id":"msg_cached","type":"user","text":"$CACHED_TEXT","time":{"created":1000}}"""
        private const val TEXT_DATA = """{"sessionID":"$SESSION_ID","assistantMessageID":"$ANSWER_ID","ordinal":0"""
        private const val RUNNING_STATUS = """{"data":{"$SESSION_ID":{"type":"running"}}}"""
        private const val MAX_BODY = 64 * 1024
    }
}
