package dev.minios.ocremote.data.api

import io.ktor.client.plugins.websocket.ClientWebSocketSession
import io.ktor.websocket.CloseReason
import io.ktor.websocket.DefaultWebSocketSession
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readReason
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.IOException

class PtySocket(
    private val session: ClientWebSocketSession,
    private val json: Json = Json,
) {
    suspend fun send(input: String) {
        try { session.send(input) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { throw IOException("PTY input failed: ${e.javaClass.simpleName}") }
    }

    suspend fun close() {
        try { session.close(CloseReason(CloseReason.Codes.NORMAL, "closed")) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { throw IOException("PTY disconnect failed: ${e.javaClass.simpleName}") }
    }

    suspend fun readLoop(onText: suspend (String) -> Unit) {
        readLoop(onText, onCursor = {})
    }

    /** Delivers output and cursor markers in wire order, then returns the peer's close reason, if any. */
    suspend fun readLoop(
        onText: suspend (String) -> Unit,
        onCursor: suspend (Long) -> Unit,
    ): CloseReason? {
        try {
            for (frame in session.incoming) {
                when (frame) {
                    is Frame.Text -> onText(frame.readText())
                    is Frame.Binary -> {
                        val data = frame.data
                        if (data.firstOrNull() == 0.toByte()) {
                            cursorFromMetadata(data)?.let { onCursor(it) }
                        } else {
                            onText(data.toString(Charsets.UTF_8))
                        }
                    }
                    is Frame.Close -> return frame.readReason()
                    else -> Unit
                }
            }
            // Ktor's default sessions consume close frames internally, including private codes like 4404.
            return (session as? DefaultWebSocketSession)?.closeReason?.await()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw IOException("PTY stream failed: ${e.javaClass.simpleName}")
        }
    }

    private fun cursorFromMetadata(data: ByteArray): Long? {
        // Actual metadata is a small NUL-prefixed JSON object. Never render malformed or unknown control frames.
        if (data.size !in 2..MAX_CURSOR_METADATA_BYTES) return null
        val cursor = try {
            (json.parseToJsonElement(String(data, 1, data.size - 1, Charsets.UTF_8)) as? JsonObject)
                ?.get("cursor") as? JsonPrimitive
        } catch (_: SerializationException) {
            return null
        }
        return cursor?.takeUnless { it.isString }?.longOrNull?.takeIf { it >= 0 }
    }

    private companion object {
        const val MAX_CURSOR_METADATA_BYTES = 1024
    }
}
