package dev.minios.ocremote.data.api

import io.ktor.websocket.*
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import java.nio.ByteBuffer

private const val CLOSE_REASON_TIMEOUT_MS = 250L

internal fun persistentInputFrame(cols: Int, rows: Int, text: String): ByteArray {
    require(cols in 1..65535 && rows in 1..65535)
    val bytes = text.toByteArray(Charsets.UTF_8)
    require(bytes.size <= 64 * 1024) { "Terminal input is too large" }
    return ByteBuffer.allocate(5 + bytes.size).put(1).putShort(cols.toShort()).putShort(rows.toShort()).put(bytes).array()
}

private fun JsonElement?.matchesOptionalId(expected: String): Boolean = this == null || this == JsonPrimitive(expected)

internal fun persistentAttachmentMatches(event: JsonObject, terminalId: String, attachmentId: String): Boolean {
    val info = event["info"] as? JsonObject ?: return false
    return info["id"].matchesOptionalId(terminalId) && event["attachmentID"].matchesOptionalId(attachmentId)
}

internal fun persistentControlGranted(event: JsonObject, attachmentId: String, previous: Boolean): Boolean = when (
    (event["type"] as? JsonPrimitive)?.contentOrNull
) {
    "attached" -> event["attachmentID"].matchesOptionalId(attachmentId) && event["role"] == JsonPrimitive("controller")
    "controller_changed" -> event["attachmentID"] == JsonPrimitive(attachmentId)
    "exited" -> false
    else -> previous
}

internal class PersistentReplay private constructor(private var remaining: Long?) {
    /** A distinct output frame after the advertised replay range must be live, not the replay itself. */
    fun acceptOutput(size: Int): Boolean {
        val bytes = remaining ?: return false
        if (bytes == 0L) return size > 0
        // Unexpected framing invalidates this optional inference, not the explicit marker.
        remaining = if (size <= bytes) bytes - size else null
        return false
    }

    companion object {
        fun from(replay: JsonObject?, checkpointTail: Long): PersistentReplay? {
            fun offset(key: String) = (replay?.get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
            val requested = offset("requestedOffset") ?: return null
            val available = offset("availableOffset") ?: return null
            val end = offset("endOffset") ?: return null
            if (requested < 0 || requested != checkpointTail || available < requested || end < available) return null
            val truncated = replay?.get("truncated")
            if (truncated != null && truncated != JsonPrimitive(available > requested)) return null
            return PersistentReplay(end - available)
        }
    }
}

class PersistentTerminalSocket internal constructor(
    private val socket: DefaultWebSocketSession, private val json: Json,
    val attachmentId: String,
) {
    sealed interface Event {
        data class Output(val bytes: ByteArray) : Event
        data class Control(val value: JsonObject) : Event
        data class Closed(val code: Int?) : Event
    }
    suspend fun readEvent(): Event {
        for (frame in socket.incoming) {
            if (frame is Frame.Close) return Event.Closed(frame.readReason()?.code?.toInt())
            require(frame.data.size <= 8 * 1024 * 1024) { "Terminal frame is too large" }
            if (frame is Frame.Text) {
                val text = frame.readText()
                require(text.length <= 8 * 1024 * 1024) { "Terminal control frame is too large" }
                return Event.Control(json.parseToJsonElement(text).jsonObject)
            }
            if (frame is Frame.Binary) return Event.Output(frame.data)
        }
        // Default sessions consume Close frames and may complete closeReason just after incoming ends.
        // Keep only the numeric code and do not delay a disconnected viewer indefinitely.
        return Event.Closed(withTimeoutOrNull(CLOSE_REASON_TIMEOUT_MS) { socket.closeReason.await()?.code?.toInt() })
    }
    suspend fun send(cols: Int, rows: Int, text: String) { socket.send(Frame.Binary(true, persistentInputFrame(cols, rows, text))) }
    suspend fun close() { socket.close() }
}
