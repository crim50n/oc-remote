package dev.minios.ocremote.data.api

import dev.minios.ocremote.domain.model.BackgroundCommand
import dev.minios.ocremote.domain.model.ServerShellJob
import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.*
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.io.IOException

/** V2 background shell jobs, their captured output, and scoped job cancellation. */
class BackgroundCommandsApi(
    private val client: HttpClient,
    private val json: Json,
    cancellationClient: HttpClient? = null,
) {
    // Never fall back to the regular client, which can redirect POSTs.
    private val exactTransport = cancellationClient?.let { BackgroundCommandsApi(it, json) }

    private suspend fun read(conn: ServerConnection, path: String, query: Map<String, String> = emptyMap(),
        directory: String? = null, optional: Boolean = false): JsonObject? = client.withOwnedStreamCall { owner ->
        client.prepareGet("${conn.baseUrl}$path") {
            owner.tag(this)
            conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
            directoryHeader(directory)
            query.forEach { (key, value) -> parameter(key, value) }
        }.execute { response ->
            owner.consume(response) {
                if (optional && response.status.value in setOf(405, 501)) return@consume null
                val optionalNotFound = optional && response.status.value == 404
                if (!optionalNotFound) requireOpenCodeResponse(response, json)
                val value = withContext(Dispatchers.IO) {
                    V2LimitedInputStream(response.bodyAsChannel().toInputStream(), 524_288)
                        .reader(Charsets.UTF_8).use { reader ->
                            // Only recognizable route absence is optional, not resource errors
                            // or malformed proxy replies.
                            val input = if (optionalNotFound) {
                                val text = reader.readText().trim()
                                if (isAbsentRoute(text)) return@withContext null
                                text.reader()
                            } else reader
                            readV2Response(json, input, path, limits) as? JsonObject
                                ?: throw IOException("Invalid background commands response")
                        }
                }
                if (optionalNotFound) {
                    if (value == null) return@consume null
                    val error = value["error"] as? JsonObject ?: value
                    if (isAbsentRoute(error)) return@consume null
                    throw OpenCodeHttpException(404, error.text("kind") ?: error.text("type") ?: error.text("_tag"))
                }
                if (directory != null && (value?.get("location") as? JsonObject)?.text("directory") != directory)
                    throw IOException("Background command location mismatch")
                value
            }
        }
    }

    /** Null is unsupported, empty is an authoritative empty snapshot. All statuses are requested. */
    suspend fun list(conn: ServerConnection, parentSessionId: String): List<BackgroundCommand>? =
        list(conn, parentSessionId, strict = false)

    private suspend fun list(conn: ServerConnection, parentSessionId: String, strict: Boolean): List<BackgroundCommand>? {
        require(parentSessionId.isNotBlank())
        val response = read(conn, "/api/experimental/job", mapOf(
            "sessionID" to parentSessionId, "kind" to "shell", "descendants" to "true",
        ), optional = true) ?: return null
        val data = response["data"] as? JsonArray ?: throw IOException("Missing background commands")
        if (data.size > 512) throw IOException("Too many background commands")
        return data.mapNotNull { item ->
            val job = item as? JsonObject ?: throw IOException("Invalid background command")
            if (job.text("kind") != "shell") {
                if (strict) throw IOException("Unexpected kind in background shell job list")
                return@mapNotNull null
            }
            val time = job["time"] as? JsonObject ?: throw IOException("Missing background command time")
            val started = (time["started"] as? JsonPrimitive)?.takeUnless { strict && it.isString }?.longOrNull
                ?: throw IOException("Missing background command start")
            val completed = (time["completed"] as? JsonPrimitive)?.takeUnless { strict && it.isString }?.longOrNull
            if (strict && "completed" in time && completed == null)
                throw IOException("Invalid background command completion time")
            BackgroundCommand(
                id = job.required("id"), sessionId = job.required("sessionID"), shellId = job.required("shellID"),
                command = job.required("command"), title = job.text("title"), status = job.required("status"),
                started = started, completed = completed,
            )
        }
    }

    /** The documented mutation was introduced in stable 2.4. Do not probe it with a POST. */
    internal suspend fun supportsCancellation(conn: ServerConnection): Boolean =
        exactTransport?.supportsCancellationRead(conn) ?: false

    private suspend fun supportsCancellationRead(conn: ServerConnection): Boolean {
        val version = read(conn, "/api/info")?.text("version") ?: return false
        val release = CANCELLATION_VERSION.matchEntire(version) ?: return false
        return (release.groupValues[1].toIntOrNull() ?: return false) >= 4
    }

    internal enum class CancelResult { ACKNOWLEDGED, NOT_VERIFIED, UNSUPPORTED, REJECTED }

    internal suspend fun cancel(
        conn: ServerConnection,
        parentSessionId: String,
        parentDirectory: String,
        job: BackgroundCommand,
        ownerDirectory: String,
        admit: () -> Boolean,
    ): CancelResult {
        // Dot path segments can be normalized by URL clients/proxies. They are not target IDs.
        if (!job.isRunning || listOf(job.id, job.shellId, job.sessionId, parentSessionId).any {
                it.isBlank() || it == "." || it == ".."
            }) return CancelResult.NOT_VERIFIED
        val transport = exactTransport ?: return CancelResult.UNSUPPORTED
        if (!transport.supportsCancellationRead(conn)) return CancelResult.UNSUPPORTED
        val target = transport.resolve(conn, parentSessionId, job, expectedParentDirectory = parentDirectory)
        if (target.directory != ownerDirectory || target.shell.status != "running") return CancelResult.NOT_VERIFIED
        // Read job status last. Neither shell status nor the potentially stale dialog is proof
        // the exact job is still running. The server can still finish it between GET and POST.
        val jobs = transport.list(conn, parentSessionId, strict = true) ?: return CancelResult.UNSUPPORTED
        val fresh = jobs.filter { it.id == job.id }.singleOrNull()
        if (fresh == null || !fresh.isRunning || !fresh.sameRunAs(job)) return CancelResult.NOT_VERIFIED
        val path = "${conn.baseUrl}/api/experimental/job/${job.id.encodeURLPathPart()}/cancel"
        return transport.client.withOwnedStreamCall { owner ->
            currentCoroutineContext().ensureActive()
            if (!admit()) return@withOwnedStreamCall CancelResult.NOT_VERIFIED
            transport.client.preparePost(path) {
                owner.tag(this)
                conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
                setBody(OneShotEmptyRequestBody())
            }.execute { response ->
                owner.consume(response) {
                    when (response.status.value) {
                        204 -> CancelResult.ACKNOWLEDGED
                        405, 501 -> CancelResult.UNSUPPORTED
                        429 -> CancelResult.REJECTED
                        else -> {
                            if (response.status.value == 404) {
                                val text = withContext(Dispatchers.IO) {
                                    V2LimitedInputStream(response.bodyAsChannel().toInputStream(), 65_536)
                                        .reader(Charsets.UTF_8).use { it.readText() }.trim()
                                }
                                if (isAbsentRoute(text)) return@consume CancelResult.UNSUPPORTED
                                val value = readV2Response(json, text.reader(), "/error", limits) as? JsonObject
                                if (value != null && isAbsentRoute(value["error"] as? JsonObject ?: value))
                                    return@consume CancelResult.UNSUPPORTED
                            }
                            if (response.status.value == 401) throw ServerAuthenticationException(401)
                            throw OpenCodeHttpException(response.status.value)
                        }
                    }
                }
            }
        }
    }

    data class Target internal constructor(
        val parentSessionId: String,
        val job: BackgroundCommand,
        val directory: String,
        val shell: ServerShellJob,
    )

    /** Validate the current owner family and shell identity before reading any captured output. */
    suspend fun resolve(conn: ServerConnection, parentSessionId: String, job: BackgroundCommand): Target =
        resolve(conn, parentSessionId, job, expectedParentDirectory = null)

    private suspend fun resolve(
        conn: ServerConnection,
        parentSessionId: String,
        job: BackgroundCommand,
        expectedParentDirectory: String?,
    ): Target {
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
                if (expectedParentDirectory != null &&
                    (session["location"] as? JsonObject)?.text("directory") != expectedParentDirectory
                ) throw IOException("Background command parent location mismatch")
                val location = directory ?: throw IOException("Missing background command location")
                val shell = shell(conn, job, location)
                return Target(parentSessionId, job, location, shell)
            }
            id = session.text("parentID")
            if (expectedParentDirectory != null && (id == "." || id == ".."))
                throw IOException("Invalid background command ancestor")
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
        val CANCELLATION_VERSION = Regex("""v?2\.(0|[1-9]\d*)\.(?:0|[1-9]\d*)(?:\+[0-9A-Za-z.-]+)?""")
        fun isAbsentRoute(text: String) = text in setOf("", "Not Found", "404 Not Found", "404 page not found")
        fun isAbsentRoute(error: JsonObject): Boolean {
            val kind = error.text("kind") ?: error.text("type") ?: error.text("_tag")
            return kind == "RouteNotFoundError" ||
                kind == null && error.size == 1 && error.text("message") == "Not Found"
        }
        val limits = V2ResponseLimits(maxNodes = 16_384, maxRetainedChars = 524_288,
            maxLiteralChars = 262_144, maxDepth = 16)
        fun JsonObject.text(name: String) = (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        fun JsonObject.required(name: String) = text(name)?.takeIf(String::isNotBlank)
            ?: throw IOException("Incomplete background command")
    }
}
