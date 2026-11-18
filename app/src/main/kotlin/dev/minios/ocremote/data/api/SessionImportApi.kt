package dev.minios.ocremote.data.api

import kotlinx.serialization.json.*
import java.io.InputStream

internal const val MAX_SESSION_IMPORT_BYTES = 32L * 1024 * 1024

/** Preserve native/legacy message fields; the server owns transcript normalization. */
internal fun readSessionImport(json: Json, input: InputStream): JsonObject {
    val root = V2LimitedInputStream(input, MAX_SESSION_IMPORT_BYTES).reader(Charsets.UTF_8).use { reader ->
        readV2Response(json, reader, "/session-import", V2ResponseLimits(maxNodes = 1_000_000,
            maxRetainedChars = MAX_SESSION_IMPORT_BYTES.toInt(), maxLiteralChars = MAX_SESSION_IMPORT_BYTES.toInt())).jsonObject
    }
    val transfer = (root["data"] as? JsonObject)?.takeIf { it["info"] is JsonObject && it["messages"] is JsonArray } ?: root
    require(transfer["info"] is JsonObject && transfer["messages"] is JsonArray) { "Not an OpenCode V2 session export" }
    return buildJsonObject { put("info", transfer.getValue("info")); put("messages", transfer.getValue("messages")) }
}
