package dev.minios.ocremote.terminal

import android.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** An actual HTTP/WebSocket peer with in-memory PTYs. Never launches a process or model. */
internal class UnifiedTerminalPeer(val v1: Boolean = false, @Volatile var capability: Boolean? = true) : Closeable {
    data class Request(val method: String, val uri: URI, val body: String, val headers: Map<String, String>)
    data class Input(val id: String, val persistent: Boolean, val bytes: ByteArray)
    val requests = CopyOnWriteArrayList<Request>()
    val inputs = CopyOnWriteArrayList<Input>()
    val attachments = CopyOnWriteArrayList<Map<String, String>>()
    val detached = AtomicInteger()
    val failures = CopyOnWriteArrayList<Throwable>()
    private val listener = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    val url = "http://127.0.0.1:${listener.localPort}"
    val port get() = listener.localPort
    private val workers = Executors.newCachedThreadPool()
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val persistent = linkedMapOf<String, String>()
    private val titles = ConcurrentHashMap<String, String>()
    private val sequence = AtomicInteger()
    private val ticketSequence = AtomicInteger()
    @Volatile private var closed = false
    @Volatile var listStatus = 200
    @Volatile var occupiedTerminalId: String? = null
    @Volatile var truncatedReplay = false
    @Volatile var snapshotTail = 0L
    @Volatile var replayOutput = ""
    @Volatile var liveOutput = emptyList<String>()
    @Volatile var omitReplayComplete = false
    @Volatile var omitAttachedIds = false
    @Volatile var replayOffsetsOverride: JsonObject? = null
    @Volatile var listGate: CountDownLatch? = null
    @Volatile var childrenGate: CountDownLatch? = null
    @Volatile var createGate: CountDownLatch? = null
    @Volatile var ticketGate: CountDownLatch? = null
    @Volatile var snapshotGate: CountDownLatch? = null
    @Volatile var handshakeGate: CountDownLatch? = null
    @Volatile var attachedGate: CountDownLatch? = null
    @Volatile var replayGate: CountDownLatch? = null
    @Volatile var rejectPersistentHandshake = false
    @Volatile var missingOrdinary = false
    private val persistentSockets = ConcurrentHashMap.newKeySet<Socket>()
    private val ordinarySockets = ConcurrentHashMap.newKeySet<Socket>()
    private fun hold(gate: CountDownLatch?) { check(gate?.await(30, TimeUnit.SECONDS) != false) { "Fixture gate timed out" } }
    fun disconnectPersistent() { persistentSockets.toList().forEach { it.close() } }
    fun disconnectOrdinary() { ordinarySockets.toList().forEach { it.close() } }
    fun seed(id: String, session: String = "ses_a") = synchronized(persistent) { persistent.put(id, session) }
    fun info(id: String, session: String, tail: Long = snapshotTail) = """{"id":"$id","sessionID":"$session","title":"${titles[id] ?: id}","cwd":"/fixture/$session","status":"running","pid":12,"size":{"cols":80,"rows":24},"output":{"head":0,"tail":$tail}}"""
    private fun envelope(value: String) = """{"data":$value}"""
    init { workers.execute {
        while (!closed) try {
            val socket = listener.accept(); sockets += socket
            workers.execute {
                try { socket.use(::serve) }
                catch (e: Exception) { if (!closed && e !is java.net.SocketException && e !is EOFException) failures += e }
                finally { sockets -= socket }
            }
        } catch (e: Exception) { if (!closed) failures += e }
    } }

    private fun serve(socket: Socket) {
        val input = BufferedInputStream(socket.getInputStream())
        val start = line(input).split(' ')
        val headers = buildMap {
            while (true) {
                val next = line(input); if (next.isEmpty()) break
                put(next.substringBefore(':').lowercase(), next.substringAfter(':').trim())
            }
        }
        val body = if (headers["transfer-encoding"] == "chunked") {
            val out = ByteArrayOutputStream()
            while (true) {
                val n = line(input).substringBefore(';').toInt(16)
                if (n == 0) { line(input); break }
                out.write(exact(input, n)); check(line(input).isEmpty())
            }
            out.toString("UTF-8")
        } else exact(input, headers["content-length"]?.toInt() ?: 0).toString(Charsets.UTF_8)
        val request = Request(start[0], URI(start[1]), body, headers)
        requests += request
        if (headers["upgrade"].equals("websocket", true)) { websocket(socket, input, request); return }
        val (status, response) = route(request)
        val bytes = response.toByteArray()
        socket.getOutputStream().apply {
            write("HTTP/1.1 $status Fixture\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
            write(bytes); flush()
        }
    }

    private fun route(r: Request): Pair<Int, String> {
        val path = r.uri.path
        if (path == "/api/info") return if (v1) 404 to "{}" else 200 to """{"version":"2.2.5","capabilities":{"persistentPty":$capability}}"""
        if (path == "/global/health") return 200 to """{"healthy":true,"version":"1.19.5"}"""
        val ordinary = if (v1) "/pty" else "/api/pty"
        val terminalList = Regex("/api/experimental/session/([^/]+)/terminal").matchEntire(path)
        if (terminalList != null) {
            val session = terminalList.groupValues[1]
            if (r.method == "GET") { hold(listGate); return synchronized(persistent) {
                listStatus to envelope(persistent.filterValues { it == session }.keys.joinToString(",", "[", "]") { info(it, session) })
            } }
            check(r.method == "POST")
            hold(createGate)
            val id = "session-${sequence.incrementAndGet()}"
            seed(id, session)
            return 200 to envelope(info(id, session))
        }
        if (path.endsWith("/connect-token")) {
            check(r.method == "POST")
            hold(ticketGate)
            val token = """{"ticket":"fixture-ticket-${ticketSequence.incrementAndGet()}"}"""
            return 200 to if (v1) token else envelope(token)
        }
        if (path == ordinary && r.method == "POST") {
            hold(createGate)
            val id = "ordinary-${sequence.incrementAndGet()}"
            val value = """{"id":"$id","title":"[1]","cwd":"/fixture/ses_a","command":"fixture","args":[],"pid":1,"status":"running"}"""
            return 200 to if (v1) value else envelope(value)
        }
        if (r.method == "GET" && path.startsWith("$ordinary/") && path.count { it == '/' } == ordinary.count { it == '/' } + 1) {
            return if (missingOrdinary) 404 to "{}" else 200 to "{}"
        }
        if (r.method == "DELETE") {
            check(path.startsWith("$ordinary/") || path.startsWith("/api/experimental/persistent-pty/"))
            synchronized(persistent) { persistent.remove(path.substringAfterLast('/')) }
            return 204 to ""
        }
        if (r.method == "PUT") {
            check(path.startsWith("$ordinary/") || path.startsWith("/api/experimental/persistent-pty/"))
            if ("title" in Json.parseToJsonElement(r.body).jsonObject) {
                val id = path.substringAfterLast('/')
                val title = Json.parseToJsonElement(r.body).jsonObject["title"]!!.jsonPrimitive.contentOrNull
                if (title == null) titles.remove(id) else titles[id] = title
                return 200 to envelope(info(id, synchronized(persistent) { persistent.getValue(id) }))
            }
            return 204 to ""
        }
        if (path.endsWith("/snapshot")) {
            hold(snapshotGate)
            val id = path.substringBeforeLast('/').substringAfterLast('/')
            val session = synchronized(persistent) { persistent.getValue(id) }
            val checkpoint = Base64.encodeToString("\u001b[?2004h\u001b[?1000h\u001b[?1006hPERSISTENT $id\r\n".toByteArray(), Base64.NO_WRAP)
            return 200 to envelope("""{"info":${info(id, session)},"text":"PERSISTENT $id","cursor":{"x":0,"y":1},"checkpoint":"$checkpoint"}""")
        }
        check(r.method == "GET") { "Prohibited non-terminal mutation: ${r.method} $path" }
        if (path.endsWith("/terminal/read")) return 200 to envelope("null")
        if (path == "/api/location") return 200 to envelope("""{"directory":"/fixture/ses_a"}""")
        if (path == "/path") return 200 to """{"directory":"/fixture/ses_a","worktree":"/fixture/ses_a","home":"/fixture","state":"/fixture","config":"/fixture"}"""
        val chat = Regex("/(api/)?session/(ses_[ab])").matchEntire(path)
        if (chat != null) {
            val id = chat.groupValues[2]
            val value = if (v1) """{"id":"$id","directory":"/fixture/$id","workspaceID":"workspace-a","title":"Fixture $id","time":{"created":1,"updated":1}}"""
                else """{"id":"$id","location":{"directory":"/fixture/$id"},"title":"Fixture $id","time":{"created":1,"updated":1}}"""
            return 200 to if (v1) value else envelope(value)
        }
        if (path.endsWith("/children")) hold(childrenGate)
        val objectPaths = listOf("/session/status", "/config", "/api/session/active")
        if (path == "/config/providers") return 200 to """{"providers":[],"default":{}}"""
        if (path == "/provider") return 200 to """{"all":[],"connected":[],"default":{}}"""
        return 200 to if (v1) (if (path in objectPaths) "{}" else "[]")
            else if (path == "/api/config") "[]" else envelope(if (path in objectPaths || path == "/api/model/default") "{}" else "[]")
    }

    private fun websocket(socket: Socket, input: BufferedInputStream, request: Request) {
        val out = socket.getOutputStream()
        val isPersistent = request.uri.path.contains("persistent-pty")
        if (isPersistent) {
            hold(handshakeGate)
            if (rejectPersistentHandshake) {
                out.write("HTTP/1.1 503 Fixture\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()); out.flush()
                return
            }
            persistentSockets += socket
        } else {
            if (missingOrdinary) {
                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()); out.flush()
                return
            }
            ordinarySockets += socket
        }
        val key = request.headers.getValue("sec-websocket-key")
        val accept = Base64.encodeToString(MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()), Base64.NO_WRAP)
        out.write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n".toByteArray()); out.flush()
        val id = request.uri.path.substringBeforeLast('/').substringAfterLast('/')
        val params = request.uri.rawQuery.orEmpty().split('&').filter { '=' in it }.associate {
            it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8")
        }
        attachments += params + ("id" to id)
        fun frame(opcode: Int, bytes: ByteArray) {
            synchronized(out) {
                out.write(0x80 or opcode)
                if (bytes.size < 126) out.write(bytes.size) else { out.write(126); out.write(bytes.size ushr 8); out.write(bytes.size and 255) }
                out.write(bytes); out.flush()
            }
        }
        val rejectController = isPersistent && id == occupiedTerminalId &&
            params["role"] == "controller" && params["takeover"] != "true"
        if (rejectController) {
            hold(attachedGate)
            // The daemon rejects a competing controller before "attached"; it never silently downgrades it.
            frame(8, byteArrayOf((4404 ushr 8).toByte(), 4404.toByte()) + "fixture peer close text".toByteArray())
        } else if (isPersistent) {
            val session = synchronized(persistent) { persistent.getValue(id) }
            val grantedRole = params["role"]
            val requested = params.getValue("cursor").toLong()
            check(requested == snapshotTail) { "Replay must start at the checkpoint's output tail" }
            val replay = replayOutput.toByteArray()
            val available = if (truncatedReplay) requested + 1 else requested
            val end = available + replay.size
            hold(attachedGate)
            val attachedInfo = Json.parseToJsonElement(info(id, session, end)).jsonObject
            val attached = buildJsonObject {
                put("type", "attached")
                if (!omitAttachedIds) put("attachmentID", params.getValue("attachment_id"))
                put("role", requireNotNull(grantedRole))
                put("inputProtocol", 1)
                put("info", if (omitAttachedIds) JsonObject(attachedInfo - "id") else attachedInfo)
                put("replay", replayOffsetsOverride ?: buildJsonObject {
                    put("requestedOffset", requested)
                    put("availableOffset", available)
                    put("endOffset", end)
                    put("truncated", truncatedReplay)
                })
            }
            frame(1, attached.toString().toByteArray())
            if (replay.isNotEmpty()) frame(2, replay)
            hold(replayGate)
            if (!omitReplayComplete) frame(1, """{"type":"replay_complete","endOffset":$end}""".toByteArray())
            liveOutput.forEach { frame(2, it.toByteArray()) }
        } else {
            val output = "ORDINARY FIXTURE READY\r\n"
            val requested = params["cursor"]?.toLongOrNull() ?: 0L
            val offset = if (requested < 0) output.length else requested.coerceAtMost(output.length.toLong()).toInt()
            if (offset < output.length) frame(1, output.substring(offset).toByteArray())
            if (!v1) frame(2, byteArrayOf(0) + """{"cursor":${output.length}}""".toByteArray())
        }
        try {
            while (!closed) {
                val first = input.read(); if (first < 0) break
                val second = input.read(); if (second < 0) break
                var n = second and 127
                if (n == 126) { val size = exact(input, 2); n = ((size[0].toInt() and 255) shl 8) or (size[1].toInt() and 255) }
                check(n <= 65535)
                val mask = if (second and 128 != 0) exact(input, 4) else null
                val bytes = exact(input, n)
                if (mask != null) bytes.indices.forEach { bytes[it] = (bytes[it].toInt() xor mask[it % 4].toInt()).toByte() }
                when (first and 15) {
                    8 -> { if (!rejectController) frame(8, bytes); break }
                    9 -> frame(10, bytes)
                    1, 2 -> inputs += Input(id, isPersistent, bytes)
                }
            }
        } finally { persistentSockets -= socket; ordinarySockets -= socket; detached.incrementAndGet() }
    }

    private fun line(input: BufferedInputStream): String {
        val out = ByteArrayOutputStream()
        while (out.size() < 16384) {
            val b = input.read(); if (b < 0) throw EOFException("Client cancelled the fixture request")
            if (b == 10) return out.toString("UTF-8").removeSuffix("\r")
            out.write(b)
        }
        error("Fixture HTTP line too long")
    }
    private fun exact(input: BufferedInputStream, n: Int): ByteArray {
        check(n in 0..65536)
        val bytes = ByteArray(n); var offset = 0
        while (offset < n) { val read = input.read(bytes, offset, n - offset); if (read < 0) throw EOFException("Client cancelled the fixture body"); offset += read }
        return bytes
    }
    override fun close() {
        listOf(listGate, childrenGate, createGate, ticketGate, snapshotGate, handshakeGate, attachedGate, replayGate)
            .forEach { it?.countDown() }
        closed = true; listener.close(); sockets.forEach { it.close() }; workers.shutdownNow()
    }
}
