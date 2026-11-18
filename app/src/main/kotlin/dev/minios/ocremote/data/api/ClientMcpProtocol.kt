package dev.minios.ocremote.data.api

import kotlinx.serialization.json.*

/** Deliberately small, read-only MCP server. No filesystem, clipboard, shell or credential access. */
internal fun clientMcpReply(request: JsonObject, status: JsonObject, initialized: Boolean): JsonObject? {
    val id = request["id"] ?: return null
    val validId = id is JsonPrimitive && (id == JsonNull || (id.isString && id.content.length <= 256) ||
        (!id.isString && id.booleanOrNull == null && id.doubleOrNull?.isFinite() == true))
    fun error(code: Int, message: String) = buildJsonObject {
        put("jsonrpc", "2.0"); put("id", if (validId) id else JsonNull)
        putJsonObject("error") { put("code", code); put("message", message) }
    }
    if ((request["jsonrpc"] as? JsonPrimitive)?.contentOrNull != "2.0" || !validId) return error(-32600, "Invalid request")
    val method = (request["method"] as? JsonPrimitive)?.contentOrNull ?: return error(-32600, "Invalid request")
    val params = request["params"] as? JsonObject ?: JsonObject(emptyMap())
    if (request["params"] != null && request["params"] != JsonNull && request["params"] !is JsonObject) return error(-32602, "Invalid parameters")
    if (!initialized && method !in setOf("initialize", "ping")) return error(-32002, "Not initialized")
    val result: JsonElement = when (method) {
        "initialize" -> buildJsonObject {
            val requested = (params["protocolVersion"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            if (requested.isNullOrBlank()) return error(-32602, "Protocol version required")
            put("protocolVersion", requested?.takeIf { it in setOf("2024-11-05", "2025-03-26", "2025-06-18", "2025-11-25") } ?: "2025-11-25")
            putJsonObject("capabilities") { put("tools", JsonObject(emptyMap())); put("resources", JsonObject(emptyMap())) }
            putJsonObject("serverInfo") { put("name", "oc-remote-android"); put("title", "OC Remote Android"); put("version", status["version"] ?: JsonPrimitive("unknown")) }
        }
        "ping" -> JsonObject(emptyMap())
        "tools/list" -> buildJsonObject {
            putJsonArray("tools") { add(buildJsonObject {
                put("name", "oc_remote_status"); put("description", "Read the connected OC Remote application's version and foreground state")
                putJsonObject("inputSchema") { put("type", "object"); put("properties", JsonObject(emptyMap())); put("additionalProperties", false) }
                putJsonObject("annotations") { put("readOnlyHint", true); put("destructiveHint", false); put("idempotentHint", true); put("openWorldHint", false) }
            }) }
        }
        "tools/call" -> {
            if ((params["name"] as? JsonPrimitive)?.contentOrNull != "oc_remote_status") return error(-32602, "Unknown tool")
            val arguments = params["arguments"]
            if (arguments != null && (arguments !is JsonObject || arguments.isNotEmpty())) return error(-32602, "No arguments accepted")
            buildJsonObject { putJsonArray("content") { add(buildJsonObject { put("type", "text"); put("text", status.toString()) }) }; put("isError", false) }
        }
        "resources/list" -> buildJsonObject { putJsonArray("resources") { add(buildJsonObject {
            put("uri", "ocremote://status"); put("name", "OC Remote status"); put("mimeType", "application/json")
        }) } }
        "resources/templates/list" -> buildJsonObject { put("resourceTemplates", JsonArray(emptyList())) }
        "resources/read" -> {
            if ((params["uri"] as? JsonPrimitive)?.contentOrNull != "ocremote://status") return error(-32602, "Unknown resource")
            buildJsonObject { putJsonArray("contents") { add(buildJsonObject {
                put("uri", "ocremote://status"); put("mimeType", "application/json"); put("text", status.toString())
            }) } }
        }
        else -> return error(-32601, "Method not found")
    }
    return buildJsonObject { put("jsonrpc", "2.0"); put("id", id); put("result", result) }
}
