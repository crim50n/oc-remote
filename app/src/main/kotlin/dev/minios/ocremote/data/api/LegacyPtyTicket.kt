package dev.minios.ocremote.data.api

import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.*
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

internal suspend fun legacyPtyTicket(client: HttpClient, json: Json, conn: ServerConnection, ptyId: String,
    directory: String?, workspaceId: String?,
): String? = client.preparePost("${conn.baseUrl}/pty/${ptyId.encodeURLPathPart()}/connect-token") {
    conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
    header("x-opencode-ticket", "1")
    directoryHeader(directory)
    directory?.let { parameter("directory", it) }
    workspaceId?.let { parameter("workspace", it) }
}.execute { response ->
    if (response.status.value in setOf(404, 405)) return@execute null
    if (response.status.value == 401) throw ServerAuthenticationException(401)
    if (!response.status.isSuccess()) throw OpenCodeHttpException(response.status.value)
    withContext(Dispatchers.IO) {
        V2LimitedInputStream(response.bodyAsChannel().toInputStream(), 65_536).reader(Charsets.UTF_8).use { input ->
            val value = readV2Response(json, input, "/pty-ticket").jsonObject
            (value["ticket"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.also {
                require(it.isNotBlank() && it.length <= 4096) { "Invalid PTY ticket" }
            } ?: error("Missing PTY ticket")
        }
    }
}

internal suspend fun verifyLegacyPtyExists(client: HttpClient, conn: ServerConnection, ptyId: String,
    directory: String?, workspaceId: String?,
) {
    client.prepareGet("${conn.baseUrl}/pty/${ptyId.encodeURLPathPart()}") {
        conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
        directoryHeader(directory)
        directory?.let { parameter("directory", it) }
        workspaceId?.let { parameter("workspace", it) }
    }.execute { response ->
        if (response.status.value == 401) throw ServerAuthenticationException(401)
        if (!response.status.isSuccess()) throw OpenCodeHttpException(response.status.value)
    }
}
