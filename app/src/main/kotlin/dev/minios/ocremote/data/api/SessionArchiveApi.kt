package dev.minios.ocremote.data.api

import dev.minios.ocremote.domain.model.Session
import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

internal suspend fun archiveV1Session(
    client: HttpClient, json: Json, conn: ServerConnection, id: String, directory: String, timestamp: Long,
): Session {
    val response = client.patch("${conn.baseUrl}/session/${id.encodeURLPathPart()}") {
        conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
        directoryHeader(directory)
        contentType(ContentType.Application.Json)
        setBody(buildJsonObject { putJsonObject("time") { put("archived", timestamp) } })
    }
    check(response.status.isSuccess()) { "Session archive failed: HTTP ${response.status.value}" }
    return json.decodeFromString<Session>(response.bodyAsText()).also {
        check(it.isArchived) { "Server did not archive the session" }
    }
}

internal suspend fun listV1ArchivedSessions(client: HttpClient, json: Json, conn: ServerConnection): List<Session> {
    val sessions = mutableListOf<Session>()
    val cursors = mutableSetOf<String>()
    var cursor: String? = null
    do {
        val response = client.get("${conn.baseUrl}/experimental/session") {
            conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
            parameter("archived", "true") // V1 includes BOTH active and archived; filter the result below.
            parameter("roots", "true")
            parameter("limit", 100)
            cursor?.let { parameter("cursor", it) }
        }
        check(response.status.isSuccess()) { "Session archive listing unavailable: HTTP ${response.status.value}" }
        sessions += json.decodeFromString<List<Session>>(response.bodyAsText()).filter { it.isArchived && it.parentId == null }
        cursor = response.headers["x-next-cursor"]
        check(cursor == null || cursors.add(cursor)) { "Repeated session archive cursor" }
    } while (cursor != null)
    return sessions.distinctBy { it.id }
}
