package dev.minios.ocremote.service

import dev.minios.ocremote.data.api.OpenCodeV2Api
import dev.minios.ocremote.data.api.PermissionRequest
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocol
import dev.minios.ocremote.data.api.directoryHeader
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.prepareGet
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.encodeURLPathPart
import io.ktor.http.isSuccess
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import javax.inject.Inject

/** Session ownership is pinned by the notification's preflight, never re-selected by request ID. */
internal class PermissionNotificationApi @Inject constructor(
    private val client: HttpClient,
    private val json: Json,
) {
    suspend fun pending(conn: ServerConnection, record: PermissionNotificationRecord): List<PermissionRequest> {
        if (record.protocol == ServerProtocol.V2.name) return OpenCodeV2Api(client, json).permissions(conn, record.directory)
        require(record.protocol == ServerProtocol.V1.name)
        return client.prepareGet("${conn.baseUrl}/permission") {
            conn.authHeader?.let { header("Authorization", it) }
            directoryHeader(record.directory)
            record.directory?.let { parameter("directory", it) }
            record.workspaceId?.let { parameter("workspace", it) }
        }.execute { response ->
            // A 503 containing [] is an outage, not authoritative proof that the request resolved.
            check(response.status.isSuccess()) { "Permission lookup failed" }
            response.body<List<PermissionRequest>>()
        }
    }

    suspend fun reply(
        conn: ServerConnection,
        record: PermissionNotificationRecord,
        decision: PermissionNotificationDecision,
    ): Boolean {
        val requestId = record.requestId.encodeURLPathPart()
        if (record.protocol == ServerProtocol.V2.name) {
            return OpenCodeV2Api(client, json).action(conn, record.sessionId, "permission/$requestId/reply",
                buildJsonObject { put("decision", decision.wireValue) })
        }
        require(record.protocol == ServerProtocol.V1.name)
        return client.post("${conn.baseUrl}/permission/$requestId/reply") {
            conn.authHeader?.let { header("Authorization", it) }
            directoryHeader(record.directory)
            record.directory?.let { parameter("directory", it) }
            record.workspaceId?.let { parameter("workspace", it) }
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject { put("reply", decision.wireValue) })
        }.status.isSuccess()
    }
}
