package dev.minios.ocremote.data.api

import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.SessionBackgroundResult
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.HttpRedirect
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.prepareDelete
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.encodeURLPathPart
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.put

/** Session lifecycle and execution mutations; message reads and transfers have separate owners. */
internal class SessionActions(
    private val httpClient: HttpClient,
    private val json: Json,
    private val v2: OpenCodeV2Api,
    private val isV2: suspend (ServerConnection) -> Boolean,
) {
    suspend fun createSession(
        conn: ServerConnection,
        title: String?,
        parentId: String?,
        directory: String?,
        workspaceId: String?,
    ): Session {
        if (isV2(conn)) {
            require(workspaceId == null) { "Legacy workspace IDs are not V2 locations" }
            return v2.createSession(conn, title, parentId, directory)
        }
        val body = buildMap<String, String> {
            title?.let { put("title", it) }
            parentId?.let { put("parentID", it) }
        }
        return httpClient.post("${conn.baseUrl}/session") {
            conn.authHeader?.let { header("Authorization", it) }
            directoryHeader(directory)
            directory?.let { parameter("directory", it) }
            workspaceId?.let { parameter("workspace", it) }
            contentType(ContentType.Application.Json)
            setBody(body)
        }.body()
    }

    suspend fun updateSession(conn: ServerConnection, sessionId: String, title: String): Session {
        if (isV2(conn)) return v2.updateSession(conn, sessionId, title)
        return httpClient.patch("${conn.baseUrl}/session/$sessionId") {
            conn.authHeader?.let { header("Authorization", it) }
            contentType(ContentType.Application.Json)
            setBody(mapOf("title" to title))
        }.body()
    }

    suspend fun setSessionArchived(conn: ServerConnection, session: Session, archived: Boolean): Session {
        if (isV2(conn)) return v2.setSessionArchived(conn, session.id, archived)
        check(archived) { "Restoring archived sessions is not supported by the V1 HTTP API" }
        return archiveV1Session(httpClient, json, conn, session.id, session.directory, System.currentTimeMillis())
    }

    suspend fun deleteSession(
        conn: ServerConnection,
        sessionId: String,
        directory: String?,
        workspaceId: String?,
        current: () -> Boolean,
    ): Boolean {
        require(sessionId.isNotBlank() && sessionId !in setOf(".", "..") && sessionId.none(Char::isISOControl))
        val modern = isV2(conn)
        if (!current()) return false
        val id = sessionId.encodeURLPathPart()
        val path = if (modern) "/api/session/$id" else "/session/$id"
        // The app's normal client follows redirects for prompts, but must not send
        // a destructive request to a different resource than the confirmed one.
        return httpClient.config { install(HttpRedirect) { checkHttpMethod = true } }.use { deleteClient ->
            deleteClient.prepareDelete("${conn.baseUrl}$path") {
                conn.authHeader?.let { header("Authorization", it) }
                if (!modern) {
                    directoryHeader(directory)
                    directory?.let { parameter("directory", it) }
                    workspaceId?.let { parameter("workspace", it) }
                }
            }.execute { response ->
                if (modern) {
                    requireOpenCodeResponse(response, json)
                    // An SPA/login page can also answer 200; V2 acknowledges this mutation with 204.
                    response.status == HttpStatusCode.NoContent
                } else {
                    response.status == HttpStatusCode.NoContent || (response.status.isSuccess() && response.body<Boolean>())
                }
            }
        }
    }

    suspend fun moveSession(conn: ServerConnection, sessionId: String, directory: String, moveChanges: Boolean) {
        if (isV2(conn)) {
            require(!moveChanges) { "Moving local changes is not exposed by the V2 session move API" }
            v2.moveSession(conn, sessionId, directory)
        } else moveV1Session(httpClient, conn, sessionId, directory, moveChanges)
    }

    suspend fun forkSession(
        conn: ServerConnection,
        sessionId: String,
        messageId: String?,
        directory: String?,
        workspaceId: String?,
        current: () -> Boolean,
    ): Session {
        val modern = isV2(conn)
        if (!current()) throw CancellationException("Fork context changed during protocol resolution")
        if (modern) return v2.fork(conn, sessionId, messageId, current)
        return forkSessionRequest(httpClient, json, conn, sessionId, messageId, false, directory, workspaceId, current)
    }

    suspend fun importSession(conn: ServerConnection, transfer: JsonObject, directory: String): Session {
        if (!isV2(conn)) throw UnsupportedOperationException("Session import requires V2")
        return v2.importSession(conn, transfer, directory)
    }

    suspend fun promptAsync(
        conn: ServerConnection,
        sessionId: String,
        messageId: String,
        parts: List<PromptPart>,
        model: ModelSelection?,
        agent: String?,
        variant: String?,
        directory: String?,
        metadata: JsonObject? = null,
        workspaceId: String? = null,
    ) {
        if (isV2(conn)) {
            v2.prompt(conn, sessionId, messageId, parts, model, agent, variant, metadata)
            return
        }
        val response = httpClient.post("${conn.baseUrl}/session/$sessionId/prompt_async") {
            conn.authHeader?.let { header("Authorization", it) }
            directoryHeader(directory)
            workspaceId?.let { parameter("workspace", it) }
            contentType(ContentType.Application.Json)
            setBody(PromptRequest(
                messageId = messageId,
                parts = v1QuotedPromptParts(parts, metadata),
                model = model,
                agent = agent,
                variant = variant,
            ))
        }
        if (!response.status.isSuccess()) {
            if (metadata != null) throw OpenCodeHttpException(response.status.value)
            throw RuntimeException("prompt_async failed: ${response.status}")
        }
    }

    // Explicit V2 entry point; unlike the fallback-capable actions, this never probes for V1.
    suspend fun switchSessionModelV2(conn: ServerConnection, sessionId: String, model: ModelSelection, variant: String?) {
        v2.switchModel(conn, sessionId, model, variant)
    }

    suspend fun abortSession(conn: ServerConnection, sessionId: String, directory: String?): Boolean {
        if (isV2(conn)) return v2.action(conn, sessionId, "interrupt")
        val response = httpClient.post("${conn.baseUrl}/session/$sessionId/abort") {
            conn.authHeader?.let { header("Authorization", it) }
            directoryHeader(directory)
        }
        return response.status.isSuccess()
    }

    suspend fun backgroundSession(conn: ServerConnection, sessionId: String, directory: String?): SessionBackgroundResult {
        if (!isV2(conn)) return backgroundV1Session(httpClient, json, conn, sessionId, directory)
        v2.request(conn, "/api/session/${sessionId.encodeURLPathPart()}/background", HttpMethod.Post)
        return SessionBackgroundResult.REQUESTED
    }

    suspend fun summarizeSession(conn: ServerConnection, sessionId: String, providerId: String, modelId: String): Boolean {
        if (isV2(conn)) return v2.action(conn, sessionId, "compact")
        val response = httpClient.post("${conn.baseUrl}/session/$sessionId/summarize") {
            conn.authHeader?.let { header("Authorization", it) }
            contentType(ContentType.Application.Json)
            setBody(mapOf("providerID" to providerId, "modelID" to modelId))
        }
        return response.status.isSuccess()
    }

    suspend fun revertSession(conn: ServerConnection, sessionId: String, messageId: String): Session {
        if (isV2(conn)) return v2.revert(conn, sessionId, messageId)
        val response = httpClient.post("${conn.baseUrl}/session/$sessionId/revert") {
            conn.authHeader?.let { header("Authorization", it) }
            contentType(ContentType.Application.Json)
            setBody(mapOf("messageID" to messageId))
        }
        if (!response.status.isSuccess()) throw OpenCodeHttpException(response.status.value)
        return response.body()
    }

    suspend fun unrevertSession(conn: ServerConnection, sessionId: String): Session {
        if (isV2(conn)) return v2.unrevert(conn, sessionId)
        return httpClient.post("${conn.baseUrl}/session/$sessionId/unrevert") {
            conn.authHeader?.let { header("Authorization", it) }
        }.body()
    }

    suspend fun listSessionInbox(conn: ServerConnection, sessionId: String): List<V2InboxItem> {
        if (!isV2(conn)) return emptyList()
        return json.decodeFromJsonElement(v2.inbox(conn, sessionId))
    }

    suspend fun cancelSessionInbox(conn: ServerConnection, sessionId: String, inboxId: String) {
        check(isV2(conn)) { "Inbox controls require OpenCode V2" }
        v2.cancelInbox(conn, sessionId, inboxId)
    }

    suspend fun changeSessionInboxDelivery(conn: ServerConnection, sessionId: String, inboxId: String, delivery: String) {
        check(isV2(conn)) { "Inbox controls require OpenCode V2" }
        v2.changeInboxDelivery(conn, sessionId, inboxId, delivery)
    }

    suspend fun executeCommand(
        conn: ServerConnection,
        sessionId: String,
        command: String,
        arguments: String,
        directory: String?,
    ): Boolean {
        if (isObsoleteSessionSharingCommand(command)) return false
        if (isV2(conn)) return v2.action(conn, sessionId, "command", buildJsonObject {
            put("name", command)
            put("text", arguments)
        })
        val response = httpClient.post("${conn.baseUrl}/session/$sessionId/command") {
            conn.authHeader?.let { header("Authorization", it) }
            directoryHeader(directory)
            contentType(ContentType.Application.Json)
            setBody(mapOf("command" to command, "arguments" to arguments))
        }
        return response.status.isSuccess()
    }

    suspend fun runShellCommand(
        conn: ServerConnection,
        sessionId: String,
        command: String,
        agent: String,
        model: ModelSelection?,
        directory: String?,
    ): Boolean {
        if (isV2(conn)) return v2.action(conn, sessionId, "shell", buildJsonObject { put("command", command) })
        val response = httpClient.post("${conn.baseUrl}/session/$sessionId/shell") {
            conn.authHeader?.let { header("Authorization", it) }
            directoryHeader(directory)
            contentType(ContentType.Application.Json)
            setBody(ShellRequest(agent = agent, model = model, command = command))
        }
        return response.status.isSuccess()
    }

    suspend fun activateSkill(conn: ServerConnection, sessionId: String, skillId: String) {
        if (!isV2(conn)) throw UnsupportedOperationException("Native skill activation requires V2")
        v2.activateSkill(conn, sessionId, skillId)
    }
}

@Serializable
data class PromptRequest(
    @SerialName("messageID") val messageId: String,
    val parts: List<PromptPart>,
    val model: ModelSelection? = null,
    val agent: String? = null,
    val variant: String? = null,
    val format: OutputFormat? = null,
    val system: String? = null,
    val noReply: Boolean? = null,
)

@Serializable
data class ShellRequest(
    val agent: String,
    val model: ModelSelection? = null,
    val command: String,
)
