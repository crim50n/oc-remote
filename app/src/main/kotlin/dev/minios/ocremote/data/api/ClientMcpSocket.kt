package dev.minios.ocremote.data.api

import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.websocket.*
import kotlinx.serialization.json.*
import java.io.StringReader

class ClientMcpSocket internal constructor(private val socket: DefaultClientWebSocketSession, private val json: Json) {
    suspend fun serve(status: () -> JsonObject, onReady: () -> Unit) {
        var initialized = false
        var initializationRequested = false
        for (frame in socket.incoming) {
            if (frame is Frame.Close) break
            require(frame.data.size <= 1024 * 1024) { "MCP frame is too large" }
            if (frame !is Frame.Text) continue
            val text = frame.readText()
            require(text.length <= 1024 * 1024)
            val request = readV2Response(json, StringReader(text), "/client-mcp").jsonObject
            val method = (request["method"] as? JsonPrimitive)?.contentOrNull
            if (method == "notifications/initialized" && initializationRequested) { initialized = true; onReady() }
            clientMcpReply(request, status(), initialized)?.let {
                socket.send(it.toString())
                if (method == "initialize" && it["result"] != null) initializationRequested = true
            }
        }
    }
    suspend fun close() { socket.close() }
}
