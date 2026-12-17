package dev.minios.ocremote.data.api

import dev.minios.ocremote.domain.model.McpOAuthMethod
import dev.minios.ocremote.domain.model.McpOAuthMethods
import dev.minios.ocremote.domain.model.ServerIntegration
import dev.minios.ocremote.domain.model.IntegrationConnection
import dev.minios.ocremote.domain.model.IntegrationConnectionStatus
import io.ktor.http.HttpMethod
import io.ktor.http.encodeURLPathPart
import kotlinx.serialization.json.*
import java.net.URI

/** V2 2.2.5 integration discovery. The server owns manifest fetching and persistent source storage. */
internal class IntegrationSourcesApi(private val v2: OpenCodeV2Api) {
    suspend fun add(conn: ServerConnection, url: String, directory: String?) {
        require(isIntegrationSourceUrl(url))
        v2.request(conn, "/api/experimental/integration/wellknown", HttpMethod.Post,
            buildJsonObject { put("url", url.trim()) }, directory)
    }

    suspend fun list(conn: ServerConnection, directory: String?): List<ServerIntegration> =
        v2.payload(conn, "/api/integration", directory = directory).jsonObject.getValue("data").jsonArray.map {
            decodeIntegration(it.jsonObject)
        }

    suspend fun methods(conn: ServerConnection, integrationId: String, directory: String?): McpOAuthMethods {
        val info = decodeIntegration(v2.payload(conn, "/api/integration/${integrationId.encodeURLPathPart()}",
            directory = directory).jsonObject.getValue("data").jsonObject)
        check(info.id == integrationId)
        return McpOAuthMethods(info.id, info.methods)
    }
}

internal fun isIntegrationSourceUrl(value: String): Boolean = runCatching {
    val url = value.trim()
    val uri = URI(url)
    url.length in 1..4096 && uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank() &&
        uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null
}.getOrDefault(false)

private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()

internal fun decodeIntegration(info: JsonObject): ServerIntegration {
    val id = info.text("id").also { require(it.isNotBlank()) }
    val connections = (info["connections"] as? JsonArray).orEmpty().map { entry ->
        val connection = entry.jsonObject
        IntegrationConnection(
            type = connection.text("type"),
            id = connection.text("id").ifBlank { null },
            label = connection.text("label").ifBlank { null },
            method = connection.text("method").ifBlank { null },
            name = connection.text("name").ifBlank { null },
            status = (connection["status"] as? JsonObject)?.let {
                IntegrationConnectionStatus(it.text("status"), it.text("message"), it.text("url").ifBlank { null })
            },
        )
    }
    return ServerIntegration(id, info.text("name").ifBlank { id }, info.getValue("methods").jsonArray.map { entry ->
        decodeIntegrationMethod(entry.jsonObject)
    }, source = (info["metadata"] as? JsonObject)?.text("source")?.ifBlank { null },
        connectionTypes = connections.map { it.type }.toSet(), connections = connections)
}

internal fun decodeIntegrationMethod(method: JsonObject): McpOAuthMethod {
    val type = method.text("type")
    return McpOAuthMethod(
        method.text("id"), method.text("label").ifBlank { type }, method["form"] as? JsonArray, type,
        command = (method["command"] as? JsonArray).orEmpty().map { it.jsonPrimitive.content },
    )
}
