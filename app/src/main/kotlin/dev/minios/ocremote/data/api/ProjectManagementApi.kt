package dev.minios.ocremote.data.api

import dev.minios.ocremote.domain.model.Project
import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.ktor.http.*
import kotlinx.serialization.json.*

internal class ProjectManagementApi(private val client: HttpClient, private val json: Json) {
    suspend fun update(conn: ServerConnection, project: Project, patch: JsonObject, v2: Boolean): Project {
        require(patch.keys.all { it in setOf("name", "icon", "commands") || v2 && it == "canonical" })
        // Upstream AbsolutePath is a branded String, not a path validator. In particular,
        // Android's File/Path rules cannot validate paths on a Windows or POSIX server.
        patch["canonical"]?.let { require(it is JsonPrimitive && it.isString) }
        return client.preparePatch("${conn.baseUrl}${if (v2) "/api" else ""}/project/${project.id.encodeURLPathPart()}") {
            conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
            if (!v2) { directoryHeader(project.worktree); parameter("directory", project.worktree) }
            contentType(ContentType.Application.Json)
            setBody(patch)
        }.execute { response ->
            requireOpenCodeResponse(response, json)
            withContext(Dispatchers.IO) {
                V2LimitedInputStream(response.bodyAsChannel().toInputStream(), 8L * 1024 * 1024)
                    .reader(Charsets.UTF_8).use { reader ->
                        val value = readV2Response(json, reader, "/project/update").jsonObject
                        if (v2) V2Protocol.project(json, value) else json.decodeFromJsonElement<Project>(value)
                    }
            }
        }
    }

    suspend fun initializeGit(conn: ServerConnection, directory: String, v2: Boolean, provider: String = "git") {
        require(directory.isNotBlank())
        require(provider in setOf("git", "hg") && (v2 || provider == "git"))
        client.preparePost("${conn.baseUrl}${if (v2) "/api/vcs/init" else "/project/git/init"}") {
            conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
            directoryHeader(directory)
            if (v2) parameter("provider", provider) else parameter("directory", directory)
        }.execute { response -> requireOpenCodeResponse(response, json) }
    }
}

/** Only changed fields are sent; nested server-owned/unknown fields survive editing. */
internal fun projectMetadataPatch(
    project: Project, name: String, icon: String, color: String, start: String,
    canonical: String = project.worktree,
): JsonObject = buildJsonObject {
    if (canonical != project.worktree) put("canonical", canonical)
    if (name != project.name.orEmpty()) put("name", name)
    val previousIcon = project.icon.orEmpty()
    if (icon != previousIcon["override"]?.jsonPrimitive?.contentOrNull.orEmpty() ||
        color != previousIcon["color"]?.jsonPrimitive?.contentOrNull.orEmpty()) {
        put("icon", JsonObject(previousIcon + mapOf("override" to JsonPrimitive(icon), "color" to JsonPrimitive(color))))
    }
    if (start != project.commands?.get("start")?.jsonPrimitive?.contentOrNull.orEmpty()) {
        put("commands", JsonObject(project.commands.orEmpty() + ("start" to JsonPrimitive(start))))
    }
}
