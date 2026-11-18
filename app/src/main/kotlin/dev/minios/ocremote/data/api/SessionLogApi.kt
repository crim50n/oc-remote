package dev.minios.ocremote.data.api

import dev.minios.ocremote.domain.model.SessionLogPage
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.*
import io.ktor.utils.io.readUTF8Line
import kotlinx.serialization.json.*
import java.io.StringReader

internal class SessionLogCursor(private val sessionId: String, after: Long?) {
    var cursor = after
        private set
    init { require(after == null || after >= 0) }

    fun accept(json: Json, frame: String): SessionLogPage.Update {
        val event = readV2Response(json, StringReader(frame), "/session-log").jsonObject
        val type = event["type"]!!.jsonPrimitive.content
        check(type.length <= 256) { "Invalid session log type" }
        if (type == "log.synced") {
            check(event["aggregateID"]?.jsonPrimitive?.content == sessionId) { "Session log scope mismatch" }
            val watermark = event["seq"]?.jsonPrimitive?.longOrNull
            check(watermark == null || cursor == null || watermark >= cursor!!) { "Invalid session log watermark" }
            cursor = watermark ?: cursor
            return SessionLogPage.Update(null, cursor, true)
        }
        val durable = event["durable"]!!.jsonObject
        check(durable["aggregateID"]?.jsonPrimitive?.content == sessionId) { "Session log scope mismatch" }
        val sequence = durable["seq"]!!.jsonPrimitive.long
        check(sequence >= 0 && (cursor == null || sequence > cursor!!)) { "Invalid session log cursor" }
        val id = event["id"]!!.jsonPrimitive.content
        check(id.length <= 256) { "Invalid session log identifier" }
        cursor = sequence
        return SessionLogPage.Update(SessionLogPage.Entry(id, type, sequence,
            event["created"]?.jsonPrimitive?.longOrNull ?: 0, frame.take(16_384), frame.length > 16_384), cursor, false)
    }
}

internal suspend fun readV2SessionLog(client: HttpClient, json: Json, conn: ServerConnection,
    sessionId: String, after: Long?, maxEvents: Int = 100,
): SessionLogPage {
    require(after == null || after >= 0)
    require(maxEvents in 1..100)
    return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
    client.prepareGet("${conn.baseUrl}/api/experimental/session/${sessionId.encodeURLPathPart()}/log") {
        conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
        header(HttpHeaders.Accept, "text/event-stream")
        parameter("follow", "false")
        after?.let { parameter("after", it) }
    }.execute { response ->
        if (response.status.value in listOf(404, 405)) throw UnsupportedOperationException("Session log unavailable")
        if (response.status.value == 401) throw ServerAuthenticationException(401)
        if (!response.status.isSuccess()) throw OpenCodeHttpException(response.status.value)
        if (response.headers[HttpHeaders.ContentType]?.startsWith("text/event-stream", ignoreCase = true) != true)
            throw UnsupportedOperationException("Session log response is not supported")
        val entries = mutableListOf<SessionLogPage.Entry>()
        val cursor = SessionLogCursor(sessionId, after)
        var consumed = 0L
        val decoder = SseFrameDecoder()
        val channel = response.bodyAsChannel()
        while (true) {
            val line = channel.readUTF8Line(limit = DEFAULT_MAX_SSE_FRAME_SIZE + 1024)
            consumed += line?.length ?: 0
            val frame = if (line == null) decoder.finish() else decoder.accept(line)
            if (frame == null) {
                if (line == null) break
                if (consumed >= 8 * 1024 * 1024) throw V2ResponseLimitException()
                continue
            }
            val update = cursor.accept(json, frame)
            if (update.synced) return@execute SessionLogPage(entries, cursor.cursor, false)
            update.entry?.let(entries::add)
            if (entries.size == maxEvents || consumed >= 8 * 1024 * 1024) return@execute SessionLogPage(entries, cursor.cursor, true)
        }
        check(entries.isNotEmpty()) { "Session log ended before synchronization" }
        SessionLogPage(entries, cursor.cursor, true)
    }
    }
}

internal suspend fun followV2SessionLog(client: HttpClient, json: Json, conn: ServerConnection,
    sessionId: String, after: Long?, onUpdate: suspend (SessionLogPage.Update) -> Unit,
): Unit = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
    val cursor = SessionLogCursor(sessionId, after)
    client.prepareGet("${conn.baseUrl}/api/experimental/session/${sessionId.encodeURLPathPart()}/log") {
        conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
        header(HttpHeaders.Accept, "text/event-stream")
        parameter("follow", "true"); after?.let { parameter("after", it) }
        timeout {
            requestTimeoutMillis = HttpTimeout.INFINITE_TIMEOUT_MS
            socketTimeoutMillis = HttpTimeout.INFINITE_TIMEOUT_MS
            connectTimeoutMillis = 10_000
        }
    }.execute { response ->
        if (response.status.value == 401) throw ServerAuthenticationException(401)
        if (response.status.value in setOf(404, 405)) throw UnsupportedOperationException("Session log unavailable")
        if (!response.status.isSuccess()) throw OpenCodeHttpException(response.status.value)
        check(response.headers[HttpHeaders.ContentType]?.startsWith("text/event-stream", ignoreCase = true) == true) { "Invalid session log content type" }
        val decoder = SseFrameDecoder()
        val channel = response.bodyAsChannel()
        while (true) {
            val line = channel.readUTF8Line(limit = DEFAULT_MAX_SSE_FRAME_SIZE + 1024)
            val frame = if (line == null) decoder.finish() else decoder.accept(line)
            frame?.let { onUpdate(cursor.accept(json, it)) }
            if (line == null) break
        }
        throw java.io.IOException("Session log connection ended")
    }
}
