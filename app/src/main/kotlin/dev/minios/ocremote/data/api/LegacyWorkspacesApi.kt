package dev.minios.ocremote.data.api

import dev.minios.ocremote.domain.model.LegacyWorkspace
import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.*
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

internal class LegacyWorkspacesApi(private val client: HttpClient, private val json: Json) {
    private suspend fun call(conn: ServerConnection, directory: String, sourceWorkspace: String?, suffix: String,
        method: HttpMethod = HttpMethod.Get, body: JsonObject? = null, readBody: Boolean = true,
    ): JsonElement {
        require(directory.isNotBlank())
        return client.prepareRequest("${conn.baseUrl}/experimental/workspace$suffix") {
            this.method = method
            conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
            directoryHeader(directory); parameter("directory", directory)
            sourceWorkspace?.takeIf { it.isNotBlank() }?.let { parameter("workspace", it) }
            body?.let { contentType(ContentType.Application.Json); setBody(it) }
        }.execute { response ->
            if (response.status.value == 401) throw ServerAuthenticationException(401)
            if (response.status.value in setOf(404, 405)) throw UnsupportedOperationException("Workspace API unavailable")
            if (!response.status.isSuccess()) throw OpenCodeHttpException(response.status.value)
            withContext(Dispatchers.IO) {
                V2LimitedInputStream(response.bodyAsChannel().toInputStream(), 2L * 1024 * 1024).use { input ->
                    if (readBody) input.reader(Charsets.UTF_8).use { readV2Response(json, it, "/legacy-workspaces") }
                    else {
                        val buffer = ByteArray(8192)
                        while (input.read(buffer) >= 0) Unit
                        JsonNull
                    }
                }
            }
        }
    }
    suspend fun adapters(conn: ServerConnection, directory: String, sourceWorkspace: String?): List<LegacyWorkspace.Adapter> =
        json.decodeFromJsonElement(call(conn, directory, sourceWorkspace, "/adapter"))
    suspend fun list(conn: ServerConnection, directory: String, sourceWorkspace: String?): List<WorkspaceInfo> =
        json.decodeFromJsonElement(call(conn, directory, sourceWorkspace, ""))
    suspend fun statuses(conn: ServerConnection, directory: String, sourceWorkspace: String?): List<LegacyWorkspace.Status> =
        json.decodeFromJsonElement(call(conn, directory, sourceWorkspace, "/status"))
    suspend fun sync(conn: ServerConnection, directory: String, sourceWorkspace: String?) {
        call(conn, directory, sourceWorkspace, "/sync-list", HttpMethod.Post, readBody = false)
    }
    suspend fun create(conn: ServerConnection, directory: String, sourceWorkspace: String?, id: String, type: String,
        branch: String?, extra: JsonElement?,
    ): WorkspaceInfo {
        require(id.startsWith("wrk") && type.isNotBlank())
        require((extra?.toString()?.length ?: 0) <= 65_536)
        return json.decodeFromJsonElement(call(conn, directory, sourceWorkspace, "", HttpMethod.Post, buildJsonObject {
            put("id", id); put("type", type); put("branch", branch?.let(::JsonPrimitive) ?: JsonNull)
            extra?.let { put("extra", it) }
        }))
    }
    suspend fun remove(conn: ServerConnection, directory: String, sourceWorkspace: String?, workspaceId: String) {
        call(conn, directory, sourceWorkspace, "/${workspaceId.encodeURLPathPart()}", HttpMethod.Delete, readBody = false)
    }
    suspend fun warp(conn: ServerConnection, directory: String, sourceWorkspace: String?, sessionId: String, destination: String?, copyChanges: Boolean) {
        call(conn, directory, sourceWorkspace, "/warp", HttpMethod.Post, buildJsonObject {
            put("id", destination?.let(::JsonPrimitive) ?: JsonNull)
            put("sessionID", sessionId); put("copyChanges", copyChanges)
        }, readBody = false)
    }
}
