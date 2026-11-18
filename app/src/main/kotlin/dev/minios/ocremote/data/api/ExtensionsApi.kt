package dev.minios.ocremote.data.api

import dev.minios.ocremote.domain.model.ServerSkill
import dev.minios.ocremote.domain.model.McpResourceCatalog
import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.*
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

internal suspend fun readV1Skills(client: HttpClient, json: Json, conn: ServerConnection, directory: String?, workspaceId: String? = null): List<ServerSkill> =
    client.prepareGet("${conn.baseUrl}/skill") {
        conn.authHeader?.let { header(HttpHeaders.Authorization, it) }; directoryHeader(directory)
        directory?.let { parameter("directory", it) }
        workspaceId?.let { parameter("workspace", it) }
    }.execute { response ->
        if (response.status.value in listOf(404, 405)) throw UnsupportedOperationException("Skill catalog unavailable")
        requireOpenCodeResponse(response, json)
        withContext(Dispatchers.IO) {
            V2LimitedInputStream(response.bodyAsChannel().toInputStream(), 8L * 1024 * 1024).reader(Charsets.UTF_8).use {
                json.decodeFromJsonElement(readV2Response(json, it, "/skill"))
            }
        }
    }

internal suspend fun readV1McpResources(client: HttpClient, json: Json, conn: ServerConnection, directory: String?): McpResourceCatalog =
    client.prepareGet("${conn.baseUrl}/experimental/resource") {
        conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
        directoryHeader(directory)
    }.execute { response ->
        if (response.status.value == 401) throw ServerAuthenticationException(401)
        if (!response.status.isSuccess()) throw OpenCodeHttpException(response.status.value)
        withContext(Dispatchers.IO) {
            V2LimitedInputStream(response.bodyAsChannel().toInputStream(), 8L * 1024 * 1024).reader(Charsets.UTF_8).use { input ->
                val resources = readV2Response(json, input, "/experimental/resource").jsonObject.values.map { entry ->
                    val value = entry.jsonObject
                    McpResourceCatalog.Resource(
                        server = value.getValue("client").jsonPrimitive.content,
                        name = value.getValue("name").jsonPrimitive.content,
                        uri = value.getValue("uri").jsonPrimitive.content,
                        description = value["description"]?.jsonPrimitive?.contentOrNull,
                        mimeType = value["mimeType"]?.jsonPrimitive?.contentOrNull,
                    )
                }
                McpResourceCatalog(resources, emptyList())
            }
        }
    }

internal fun runtimeMcpConfig(json: Json, remote: Boolean, target: String, extras: String): JsonObject {
    require(target.length <= 65_536 && extras.length <= 65_536)
    val values = json.parseToJsonElement(extras.ifBlank { "{}" }).jsonObject
    require(values.values.all { it is JsonPrimitive && it.isString })
    return buildJsonObject {
        if (remote) {
            val url = runCatching { java.net.URI(target.trim()) }.getOrNull()
            require(url != null && url.scheme?.lowercase() in setOf("http", "https") && !url.host.isNullOrBlank())
            put("type", "remote"); put("url", target.trim())
            if (values.isNotEmpty()) put("headers", values)
        } else {
            val command = json.parseToJsonElement(target).jsonArray
            require(command.isNotEmpty() && command.all { it is JsonPrimitive && it.isString })
            require(command.first().jsonPrimitive.content.isNotBlank())
            put("type", "local"); put("command", command)
            if (values.isNotEmpty()) put("environment", values)
        }
    }
}

internal suspend fun addV1Mcp(client: HttpClient, conn: ServerConnection, name: String, config: JsonObject, directory: String?) {
    client.preparePost("${conn.baseUrl}/mcp") {
        conn.authHeader?.let { header(HttpHeaders.Authorization, it) }; directoryHeader(directory)
        contentType(ContentType.Application.Json)
        setBody(buildJsonObject { put("name", name); put("config", config) })
    }.execute { response -> check(response.status.isSuccess()) { "MCP runtime configuration failed: HTTP ${response.status.value}" } }
}
