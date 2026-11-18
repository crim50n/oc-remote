package dev.minios.ocremote.data.api

import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.websocket.*
import kotlinx.serialization.json.*
import java.nio.ByteBuffer

internal fun persistentInputFrame(cols: Int, rows: Int, text: String): ByteArray {
    require(cols in 1..65535 && rows in 1..65535)
    val bytes = text.toByteArray(Charsets.UTF_8)
    require(bytes.size <= 64 * 1024) { "Terminal input is too large" }
    return ByteBuffer.allocate(5 + bytes.size).put(1).putShort(cols.toShort()).putShort(rows.toShort()).put(bytes).array()
}

internal fun persistentControlGranted(event: JsonObject, attachmentId: String, previous: Boolean): Boolean = when (
    event["type"]?.jsonPrimitive?.contentOrNull
) {
    "attached" -> event["attachmentID"]?.jsonPrimitive?.contentOrNull == attachmentId && event["role"]?.jsonPrimitive?.contentOrNull == "controller"
    "controller_changed" -> event["attachmentID"]?.jsonPrimitive?.contentOrNull == attachmentId
    "exited" -> false
    else -> previous
}

class PersistentTerminalSocket internal constructor(
    private val socket: DefaultClientWebSocketSession, private val json: Json,
    val attachmentId: String,
) {
    sealed interface Event {
        data class Output(val bytes: ByteArray) : Event
        data class Control(val value: JsonObject) : Event
    }
    suspend fun readEvent(): Event? {
        for (frame in socket.incoming) {
            if (frame is Frame.Close) return null
            require(frame.data.size <= 8 * 1024 * 1024) { "Terminal frame is too large" }
            if (frame is Frame.Text) {
                val text = frame.readText()
                require(text.length <= 8 * 1024 * 1024) { "Terminal control frame is too large" }
                return Event.Control(json.parseToJsonElement(text).jsonObject)
            }
            if (frame is Frame.Binary) return Event.Output(frame.data)
        }
        return null
    }
    suspend fun send(cols: Int, rows: Int, text: String) { socket.send(Frame.Binary(true, persistentInputFrame(cols, rows, text))) }
    suspend fun close() { socket.close() }
}
