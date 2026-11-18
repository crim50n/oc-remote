package dev.minios.ocremote.data.api

import dev.minios.ocremote.domain.model.Session
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.*
import io.ktor.http.encodeURLPathPart

/** The location belongs to this session, not its parent, even for a legacy workspace child. */
internal suspend fun getScopedV1Session(client: HttpClient, conn: ServerConnection, sessionId: String,
    directory: String?, workspaceId: String?): Session =
    client.get("${conn.baseUrl}/session/${sessionId.encodeURLPathPart()}") {
        conn.authHeader?.let { header("Authorization", it) }
        directoryHeader(directory)
        directory?.let { parameter("directory", it) }
        workspaceId?.let { parameter("workspace", it) }
    }.body()
