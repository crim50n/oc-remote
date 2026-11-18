package dev.minios.ocremote.data.api

import dev.minios.ocremote.domain.model.BackgroundCommand
import dev.minios.ocremote.domain.model.ServerShellJob
import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.*
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/** Read-only V2 background jobs and their exact location-scoped shell output. */
@Singleton
class BackgroundCommandsApi @Inject constructor(private val client: HttpClient, private val json: Json) {
    private suspend fun read(conn: ServerConnection, path: String, query: Map<String, String> = emptyMap(),
        directory: String? = null, optional: Boolean = false): JsonObject? =
        client.prepareGet("${conn.baseUrl}$path") {
            conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
            directoryHeader(directory)
            query.forEach { (key, value) -> parameter(key, value) }
        }.execute { response ->
            if (optional && response.status.value in setOf(405, 501)) return@execute null
            val value = withContext(Dispatchers.IO) {
                V2LimitedInputStream(response.bodyAsChannel().toInputStream(), 524_288)
                    .reader(Charsets.UTF_8).use { reader ->
                        // A plain, recognizable route-absence response is optional; resource
                        // errors and malformed proxy replies must not turn into an empty list.
                        if (optional && response.status.value == 404) {
                            val text = reader.readText().trim()
                            if (text in setOf("", "Not Found", "404 Not Found", "404 page not found")) null
                            else readV2Response(json, text.reader(), path, limits) as? JsonObject
                                ?: throw IOException("Invalid background commands response")
                        } else {
                            requireOpenCodeResponse(response, json)
                            readV2Response(json, reader, path, limits) as? JsonObject
                                ?: throw IOException("Invalid background commands response")
                        }
                    }
            }
            if (optional && response.status.value == 404) {
                if (value == null) return@execute null
                val error = value["error"] as? JsonObject ?: value
                val kind = error.text("kind") ?: error.text("type") ?: error.text("_tag")
                if (kind == "RouteNotFoundError" ||
                    kind == null && error.size == 1 && error.text("message") == "Not Found") return@execute null
                throw OpenCodeHttpException(404, kind)
            }
            if (directory != null && (value?.get("location") as? JsonObject)?.text("directory") != directory)
                throw IOException("Background command location mismatch")
            value
        }

    /** Null is unsupported, empty is an authoritative empty snapshot. All statuses are requested. */
    suspend fun list(conn: ServerConnection, parentSessionId: String): List<BackgroundCommand>? {
        require(parentSessionId.isNotBlank())
        val response = read(conn, "/api/experimental/job", mapOf(
            "sessionID" to parentSessionId, "kind" to "shell", "descendants" to "true",
        ), optional = true) ?: return null
        val data = response["data"] as? JsonArray ?: throw IOException("Missing background commands")
        if (data.size > 512) throw IOException("Too many background commands")
        return data.mapNotNull { item ->
            val job = item as? JsonObject ?: throw IOException("Invalid background command")
            if (job.text("kind") != "shell") return@mapNotNull null
            val time = job["time"] as? JsonObject ?: throw IOException("Missing background command time")
            BackgroundCommand(
                id = job.required("id"), sessionId = job.required("sessionID"), shellId = job.required("shellID"),
                command = job.required("command"), title = job.text("title"), status = job.required("status"),
                started = (time["started"] as? JsonPrimitive)?.longOrNull
                    ?: throw IOException("Missing background command start"),
                completed = (time["completed"] as? JsonPrimitive)?.longOrNull,
            )
        }
    }

    data class Target internal constructor(
        val parentSessionId: String,
        val job: BackgroundCommand,
        val directory: String,
        val shell: ServerShellJob,
    )

    /** Validate the current owner family and shell identity before reading any captured output. */
    suspend fun resolve(conn: ServerConnection, parentSessionId: String, job: BackgroundCommand): Target {
        var id: String? = job.sessionId
        var directory: String? = null
        val seen = mutableSetOf<String>()
        while (id != null && seen.size < 32 && seen.add(id)) {
            val session = read(conn, "/api/session/${id.encodeURLPathPart()}")?.get("data") as? JsonObject
                ?: throw IOException("Missing background command owner")
            if (session.required("id") != id) throw IOException("Background command owner mismatch")
            if (id == job.sessionId)
                directory = (session["location"] as? JsonObject)?.required("directory")
                    ?: throw IOException("Missing background command location")
            if (id == parentSessionId) {
                val location = directory ?: throw IOException("Missing background command location")
                val shell = shell(conn, job, location)
                return Target(parentSessionId, job, location, shell)
            }
            id = session.text("parentID")
        }
        throw IOException("Background command is outside the session family")
    }

    private suspend fun shell(conn: ServerConnection, job: BackgroundCommand, directory: String): ServerShellJob {
        val data = read(conn, "/api/shell/${job.shellId.encodeURLPathPart()}", directory = directory)?.get("data")
            ?: throw IOException("Missing background shell")
        val shell = json.decodeFromJsonElement<ServerShellJob>(data)
        if (shell.id != job.shellId || shell.metadata.text("sessionID") != job.sessionId || shell.command != job.command)
            throw IOException("Background shell identity mismatch")
        return shell
    }

    suspend fun output(conn: ServerConnection, target: Target, cursor: Long): ServerShellJob.Output {
        require(cursor >= 0)
        // A shell may have been removed/replaced since the detail was opened.
        shell(conn, target.job, target.directory)
        val response = read(conn, "/api/shell/${target.job.shellId.encodeURLPathPart()}/output",
            mapOf("cursor" to cursor.toString(), "limit" to "65536"), directory = target.directory)
        val data = response?.get("data") ?: throw IOException("Missing background shell output")
        return json.decodeFromJsonElement<ServerShellJob.Output>(data).also {
            if (it.cursor < cursor || it.cursor > it.size || it.output.toByteArray(Charsets.UTF_8).size > 262_144)
                throw IOException("Invalid background shell output")
        }
    }

    private companion object {
        val limits = V2ResponseLimits(maxNodes = 16_384, maxRetainedChars = 524_288,
            maxLiteralChars = 262_144, maxDepth = 16)
        fun JsonObject.text(name: String) = (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        fun JsonObject.required(name: String) = text(name)?.takeIf(String::isNotBlank)
            ?: throw IOException("Incomplete background command")
    }
}
