package dev.minios.ocremote.data.api

import dev.minios.ocremote.domain.model.Project
import dev.minios.ocremote.domain.model.WorkspaceWorktree
import dev.minios.ocremote.domain.model.sameWorktreeDirectory
import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.*
import io.ktor.utils.io.readAvailable
import kotlinx.serialization.json.*
import java.io.ByteArrayOutputStream

internal fun sessionCheckoutScopes(v2: Boolean, projects: List<Project>): List<String?> =
    if (v2) listOf(null) else projects.flatMap { listOf(it.worktree.ifBlank { it.path }) + it.sandboxes }
        .filter { it.isNotBlank() }.distinct().ifEmpty { listOf(null) }

internal fun supportsV1SessionMove(version: String): Boolean {
    val components = version.removePrefix("v").split('.').map { it.toIntOrNull() }
    if (components.size != 3 || components.any { it == null }) return false
    val (major, minor, patch) = components.map { it!! }
    return major == 1 && (minor > 19 || minor == 19 && patch >= 4)
}

internal suspend fun moveV1Session(client: HttpClient, conn: ServerConnection, sessionId: String,
    directory: String, moveChanges: Boolean = false,
) {
    client.preparePost("${conn.baseUrl}/experimental/control-plane/move-session") {
        conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
        contentType(ContentType.Application.Json)
        setBody(buildJsonObject {
            put("sessionID", sessionId)
            putJsonObject("destination") { put("directory", directory) }
            put("moveChanges", moveChanges)
        })
    }.execute { response ->
        if (response.status.value == 401) throw ServerAuthenticationException(401)
        if (response.status.value in listOf(404, 405)) throw UnsupportedOperationException("Session move is unavailable")
        if (!response.status.isSuccess()) throw OpenCodeHttpException(response.status.value)
    }
}

internal class WorktreeApi(private val client: HttpClient, private val json: Json) {
    private suspend fun call(conn: ServerConnection, project: Project, v2: Boolean, method: HttpMethod,
        body: JsonObject? = null, refresh: Boolean = false, reset: Boolean = false,
    ): JsonElement {
        val path = (if (v2) "/api/worktree" else "/experimental/worktree") + when { refresh -> "/refresh"; reset -> "/reset"; else -> "" }
        return client.prepareRequest("${conn.baseUrl}$path") {
            this.method = method
            conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
            if (v2 && method == HttpMethod.Get) parameter("projectID", project.id)
            if (!v2) directoryHeader(project.worktree.ifBlank { project.path })
            body?.let { contentType(ContentType.Application.Json); setBody(it) }
        }.execute { response ->
            if (response.status.value in listOf(401, 403)) throw ServerAuthenticationException(response.status.value)
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            val channel = response.bodyAsChannel()
            while (true) {
                val count = channel.readAvailable(buffer)
                if (count < 0) break
                check(out.size() + count <= 2 * 1024 * 1024) { "Worktree response is too large" }
                out.write(buffer, 0, count)
            }
            val text = out.toString(Charsets.UTF_8.name())
            val value = if (text.isBlank()) JsonNull else runCatching { json.parseToJsonElement(text) }.getOrNull()
            check(response.status.isSuccess()) {
                val error = value as? JsonObject
                ((error?.get("data") as? JsonObject)?.get("message") as? JsonPrimitive)?.contentOrNull
                    ?: (error?.get("message") as? JsonPrimitive)?.contentOrNull
                    ?: "Worktree request failed: HTTP ${response.status.value}"
            }
            requireNotNull(value) { "Invalid worktree response" }
        }
    }

    suspend fun list(conn: ServerConnection, project: Project, v2: Boolean): List<WorkspaceWorktree> {
        val result = call(conn, project, v2, HttpMethod.Get).jsonArray
        return result.map {
            if (v2) json.decodeFromJsonElement<WorkspaceWorktree>(it) else WorkspaceWorktree(it.jsonPrimitive.content)
        }.distinctBy { it.directory }
    }

    suspend fun create(conn: ServerConnection, project: Project, v2: Boolean, name: String,
        branch: String? = null, from: String? = null, parent: String? = null): WorkspaceWorktree {
        require(v2 || listOf(branch, from, parent).all { it.isNullOrBlank() }) { "Extended worktree options require V2" }
        val body = buildJsonObject {
            if (v2) put("projectID", project.id)
            name.trim().takeIf { it.isNotEmpty() }?.let { put("name", it) }
            branch?.trim()?.takeIf(String::isNotEmpty)?.let { put("branch", it) }
            from?.trim()?.takeIf(String::isNotEmpty)?.let { put("from", it) }
            parent?.trim()?.takeIf(String::isNotEmpty)?.let { put("directory", it) }
        }
        return json.decodeFromJsonElement(call(conn, project, v2, HttpMethod.Post, body))
    }

    suspend fun remove(conn: ServerConnection, project: Project, v2: Boolean, directory: String) {
        val root = project.worktree.ifBlank { project.path }
        require(root.isNotBlank() && directory.isNotBlank()) { "Worktree and project directory are required" }
        require(!sameWorktreeDirectory(directory, root)) { "Cannot remove the project root" }
        val result = call(conn, project, v2, HttpMethod.Delete, buildJsonObject {
            put("directory", directory)
            if (v2) { put("projectID", project.id); put("force", false) }
        })
        check(v2 || result == JsonPrimitive(true)) { "Server did not remove the worktree" }
    }

    suspend fun refresh(conn: ServerConnection, project: Project) {
        call(conn, project, true, HttpMethod.Post, buildJsonObject { put("projectID", project.id) }, refresh = true)
    }
    suspend fun reset(conn: ServerConnection, project: Project, directory: String) {
        val root = project.worktree.ifBlank { project.path }
        require(root.isNotBlank() && directory.isNotBlank() && !sameWorktreeDirectory(root, directory)) { "Cannot reset project root" }
        val result = call(conn, project, false, HttpMethod.Post,
            buildJsonObject { put("directory", directory) }, reset = true)
        check(result == JsonPrimitive(true)) { "Server did not reset worktree" }
    }
}
