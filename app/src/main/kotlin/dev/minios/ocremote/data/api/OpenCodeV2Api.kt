package dev.minios.ocremote.data.api

import dev.minios.ocremote.domain.model.*
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.serialization.json.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import io.ktor.utils.io.jvm.javaio.toInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.InputStream
import java.io.FilterInputStream
import java.io.Reader
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import dev.minios.ocremote.logging.AppLogger as Log

/** Bounded, page-verified session catalogue for voice/search. */
internal data class BoundedSessionCatalogue(
    val sessions: List<Session>,
    val complete: Boolean,
    /** V2-only continuation. Never invent a V1 pagination token. */
    val nextCursor: String? = null,
)

/** Adapter for the released @opencode/client 2.0.30 HTTP contract. */
internal class OpenCodeV2Api(private val client: HttpClient, private val json: Json,
    private val imageCache: MessageImageCache? = null,
    private val historyLimits: V2ResponseLimits = V2ResponseLimits(),
    private val maxHistoryBytes: Long = 128L * 1024 * 1024,
) {
    private data class CatalogContext(val conn: ServerConnection, val directory: String?)
    private val oauthAttempts = ConcurrentHashMap<Pair<CatalogContext, String>, Pair<String, String>>()
    private data class CatalogEntry(val value: ProviderCatalogResponse, val expiresAt: Long, val generation: Long)
    private val catalogGenerations = ConcurrentHashMap<ServerConnection, Long>()
    private val catalogCache = ConcurrentHashMap<CatalogContext, CatalogEntry>()
    private val catalogLocks = ConcurrentHashMap<CatalogContext, Mutex>()

    // Current MCP and integration endpoints use a deep-object location query.
    // Keep the directory header for servers predating that contract.
    private fun io.ktor.client.request.HttpRequestBuilder.scopedDirectory(path: String, directory: String?) {
        directoryHeader(directory)
        if (!directory.isNullOrBlank() && (path == "/api/mcp" || path.startsWith("/api/mcp/") ||
                path.startsWith("/api/experimental/mcp/") || path.startsWith("/api/experimental/client-mcp") ||
                path.startsWith("/api/integration/"))) {
            parameter("location[directory]", directory)
        }
    }

    suspend fun request(
        conn: ServerConnection, path: String, method: HttpMethod = HttpMethod.Get,
        body: JsonElement? = null, directory: String? = null,
        query: Map<String, String?> = emptyMap(), headers: Map<String, String> = emptyMap(),
    ) {
        client.prepareRequest("${conn.baseUrl}$path") {
            this.method = method
            conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
            scopedDirectory(path, directory)
            query.forEach { (key, value) -> value?.let { parameter(key, it) } }
            headers.forEach { (key, value) -> header(key, value) }
            body?.let { contentType(ContentType.Application.Json); setBody(it) }
        }.execute { response ->
            verifyResponse(response)
            withContext(Dispatchers.IO) {
                V2LimitedInputStream(response.bodyAsChannel().toInputStream(), 1024L * 1024).use { input ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (input.read(buffer) >= 0) Unit
                }
            }
        }
    }

    private suspend fun verifyResponse(response: HttpResponse) = requireOpenCodeResponse(response, json)

    private suspend fun copyResponse(response: HttpResponse, output: java.io.OutputStream,
        maxBytes: Long? = null, onProgress: (Long) -> Unit = {},
    ) {
        val channel = response.bodyAsChannel()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var written = 0L
        while (!channel.isClosedForRead) {
            val count = channel.readAvailable(buffer)
            if (count < 0) break
            if (count > 0) {
                if (maxBytes != null && count > maxBytes - written) throw V2ResponseLimitException()
                output.write(buffer, 0, count)
                written += count
                onProgress(written)
            }
        }
        output.flush()
    }

    suspend fun exportToStream(conn: ServerConnection, sessionId: String, output: java.io.OutputStream, onProgress: (Long) -> Unit) {
        client.withOwnedStreamCall { owner ->
            client.prepareGet("${conn.baseUrl}/api/experimental/session/${id(sessionId)}/export") {
                owner.tag(this)
                conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
            }.execute { response ->
                owner.consume(response) {
                    verifyResponse(response)
                    withContext(Dispatchers.IO) {
                        var written = 0L
                        val progressOutput = object : java.io.FilterOutputStream(output) {
                            override fun write(value: Int) {
                                out.write(value); written++; onProgress(written)
                            }
                            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                                out.write(bytes, offset, length); written += length; onProgress(written)
                            }
                        }
                        InputStreamReader(response.bodyAsChannel().toInputStream(), Charsets.UTF_8).use { input ->
                            val writer = OutputStreamWriter(progressOutput, Charsets.UTF_8)
                            unwrapV2DataJson(input, writer)
                            writer.flush()
                        }
                    }
                }
            }
        }
    }

    suspend fun payload(conn: ServerConnection, path: String, method: HttpMethod = HttpMethod.Get,
        body: JsonElement? = null, directory: String? = null, query: Map<String, String?> = emptyMap(),
        headers: Map<String, String> = emptyMap(),
    ): JsonElement = client.prepareRequest("${conn.baseUrl}$path") {
        this.method = method
        conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
        scopedDirectory(path, directory)
        headers.forEach { (name, value) -> header(name, value) }
        query.forEach { (key, value) -> value?.let { parameter(key, it) } }
        body?.let { contentType(ContentType.Application.Json); setBody(it) }
    }.execute { response ->
        verifyResponse(response)
        val resource = path.removePrefix("/api/").substringBefore('/')
        Log.d("OpenCodeApi", "V2 response resource=$resource bytes=${response.contentLength() ?: -1}")
        val maxBytes = if (isProjectedV2Endpoint(path)) 64L * 1024 * 1024 else 8L * 1024 * 1024
        if ((response.contentLength() ?: 0L) > maxBytes) {
            throw V2ResponseLimitException()
        }
        withContext(Dispatchers.IO) {
            val input = V2LimitedInputStream(response.bodyAsChannel().toInputStream(), maxBytes)
            InputStreamReader(input, Charsets.UTF_8).use { readV2Response(json, it, path) }
        }
    }

    private fun JsonElement.data(): JsonElement = jsonObject["data"] ?: error("Missing OpenCode v2 response data")
    private fun JsonObject.str(key: String): String = this[key]?.jsonPrimitive?.contentOrNull.orEmpty()
    private fun id(value: String) = value.encodeURLPathPart()

    suspend fun health(conn: ServerConnection): ServerHealth {
        val info = payload(conn, "/api/info").jsonObject
        return ServerHealth(healthy = true, version = info.str("version"))
    }

    suspend fun persistentTerminalCapability(conn: ServerConnection): Boolean? =
        payload(conn, "/api/info").jsonObject.persistentPtyCapability().also { ServerProtocolRegistry.observePersistentPty(conn, it) }

    suspend fun featureAvailability(conn: ServerConnection, feature: dev.minios.ocremote.domain.model.ApiFeature, directory: String?): dev.minios.ocremote.domain.model.FeatureAvailability {
        val info = payload(conn, "/api/info").jsonObject
        if (feature == dev.minios.ocremote.domain.model.ApiFeature.PERSISTENT_TERMINAL) {
            val available = info.persistentPtyCapability()
            ServerProtocolRegistry.observePersistentPty(conn, available)
            return when (available) {
                true -> dev.minios.ocremote.domain.model.FeatureAvailability.AVAILABLE
                false -> dev.minios.ocremote.domain.model.FeatureAvailability.UNSUPPORTED
                null -> dev.minios.ocremote.domain.model.FeatureAvailability.UNKNOWN
            }
        }
        val key = if (feature == dev.minios.ocremote.domain.model.ApiFeature.SCHEDULES) "schedules" else "artifacts"
        val documents = payload(conn, "/api/config", directory = directory).jsonArray
        val enabled = documents.mapNotNull { document ->
            (((document.jsonObject["info"] as? JsonObject)?.get("experimental") as? JsonObject)?.get(key) as? JsonPrimitive)?.booleanOrNull
        }.lastOrNull()
        if (enabled != null) return if (enabled) dev.minios.ocremote.domain.model.FeatureAvailability.AVAILABLE else dev.minios.ocremote.domain.model.FeatureAvailability.DISABLED
        val version = info.str("version").removePrefix("v").split('.').map { it.toIntOrNull() }
        val currentDefaults = version.size == 3 && version.all { it != null } && version[0] == 2 &&
            (version[1]!! > 2 || version[1] == 2 && version[2]!! >= 4)
        return if (currentDefaults) dev.minios.ocremote.domain.model.FeatureAvailability.DISABLED else dev.minios.ocremote.domain.model.FeatureAvailability.UNKNOWN
    }

    suspend fun schedules(conn: ServerConnection, sessionId: String): List<dev.minios.ocremote.domain.model.ServerSchedule> =
        json.decodeFromJsonElement(payload(conn, "/api/experimental/schedule", query = mapOf("sessionID" to sessionId)).data())

    suspend fun createSchedule(conn: ServerConnection, sessionId: String, request: JsonObject): dev.minios.ocremote.domain.model.ServerSchedule {
        require(request.keys.all { it in setOf("name", "when", "if", "until", "ends", "prompt") })
        return json.decodeFromJsonElement(payload(conn, "/api/experimental/schedule", HttpMethod.Post,
            JsonObject(request + ("sessionID" to JsonPrimitive(sessionId)))).data())
    }

    suspend fun updateSchedule(conn: ServerConnection, scheduleId: String, pause: Boolean): dev.minios.ocremote.domain.model.ServerSchedule =
        json.decodeFromJsonElement(payload(conn, "/api/experimental/schedule/${id(scheduleId)}/${if (pause) "pause" else "resume"}", HttpMethod.Post).data())

    suspend fun removeSchedule(conn: ServerConnection, scheduleId: String) = request(conn, "/api/experimental/schedule/${id(scheduleId)}", HttpMethod.Delete)

    suspend fun artifactProviders(conn: ServerConnection, directory: String): List<dev.minios.ocremote.domain.model.ServerArtifact.Provider> =
        json.decodeFromJsonElement(payload(conn, "/api/experimental/artifacts/providers", directory = directory).data())
    suspend fun artifacts(conn: ServerConnection, directory: String, sessionId: String?): List<dev.minios.ocremote.domain.model.ServerArtifact> =
        json.decodeFromJsonElement(payload(conn, "/api/experimental/artifacts", directory = directory, query = mapOf("sessionID" to sessionId)).data())
    suspend fun artifact(conn: ServerConnection, directory: String, artifactId: String): dev.minios.ocremote.domain.model.ServerArtifact.Content =
        json.decodeFromJsonElement(payload(conn, "/api/experimental/artifacts/${id(artifactId)}", directory = directory).data())
    suspend fun saveArtifact(conn: ServerConnection, directory: String, artifactId: String?, sessionId: String, title: String,
        entry: String, files: Map<String, String>, provider: String?): dev.minios.ocremote.domain.model.ServerArtifact {
        require(files.isNotEmpty() && entry in files)
        require(files.entries.sumOf { it.key.length.toLong() + it.value.length } <= 2L * 1024 * 1024)
        val body = buildJsonObject {
            put("title", title); put("entry", entry); put("sessionID", sessionId)
            put("files", JsonObject(files.mapValues { JsonPrimitive(it.value) }))
            if (artifactId == null) provider?.let { put("provider", it) }
        }
        return json.decodeFromJsonElement(payload(conn, "/api/experimental/artifacts" + artifactId?.let { "/${id(it)}" }.orEmpty(),
            if (artifactId == null) HttpMethod.Post else HttpMethod.Patch, body, directory).data())
    }
    suspend fun removeArtifact(conn: ServerConnection, directory: String, artifactId: String) =
        request(conn, "/api/experimental/artifacts/${id(artifactId)}", HttpMethod.Delete, directory = directory)

    suspend fun importSession(conn: ServerConnection, transfer: JsonObject, directory: String): Session {
        require(directory.isNotBlank() && transfer["info"] is JsonObject && transfer["messages"] is JsonArray)
        val body = buildJsonObject {
            put("info", transfer.getValue("info")); put("messages", transfer.getValue("messages"))
            putJsonObject("location") { put("directory", directory) }
        }
        return V2Protocol.session(json, payload(conn, "/api/experimental/session/import", HttpMethod.Post, body).data().jsonObject)
    }

    suspend fun instructions(conn: ServerConnection, sessionId: String): List<dev.minios.ocremote.domain.model.SessionDetails.Instruction> =
        json.decodeFromJsonElement(payload(conn, "/api/experimental/session/${id(sessionId)}/instructions/entries").data())
    suspend fun putInstruction(conn: ServerConnection, sessionId: String, key: String, value: JsonElement) {
        require(key.matches(Regex("^[a-z0-9][a-z0-9._-]*$")))
        require(value.toString().toByteArray(Charsets.UTF_8).size <= 256 * 1024)
        request(conn, "/api/experimental/session/${id(sessionId)}/instructions/entries/${id(key)}", HttpMethod.Put, buildJsonObject { put("value", value) })
    }
    suspend fun removeInstruction(conn: ServerConnection, sessionId: String, key: String) =
        request(conn, "/api/experimental/session/${id(sessionId)}/instructions/entries/${id(key)}", HttpMethod.Delete)
    suspend fun references(conn: ServerConnection, directory: String): List<dev.minios.ocremote.domain.model.SessionDetails.Reference> =
        json.decodeFromJsonElement(payload(conn, "/api/reference", directory = directory).data())
    suspend fun sessionContext(conn: ServerConnection, sessionId: String): List<MessageWithParts> =
        payload(conn, "/api/session/${id(sessionId)}/context").data().jsonArray.mapNotNull { V2Protocol.message(json, it.jsonObject, sessionId) }
    suspend fun sessionGoal(conn: ServerConnection, sessionId: String, directory: String): dev.minios.ocremote.domain.model.SessionDetails.Goal? {
        val response = try {
            payload(conn, "/api/rpc/opencode.goal/get", HttpMethod.Post,
                buildJsonObject { putJsonObject("input") { put("sessionID", sessionId) } }, directory).jsonObject["output"]
        } catch (e: OpenCodeHttpException) {
            if (e.kind in setOf("rpc.unavailable", "rpc.method_not_found")) return null
            throw e
        }
        return if (response == null || response == JsonNull) null else json.decodeFromJsonElement(response)
    }

    suspend fun shellJobs(conn: ServerConnection, directory: String): List<dev.minios.ocremote.domain.model.ServerShellJob> =
        json.decodeFromJsonElement(payload(conn, "/api/shell", directory = directory).data())
    suspend fun shellJob(conn: ServerConnection, directory: String, jobId: String): dev.minios.ocremote.domain.model.ServerShellJob =
        json.decodeFromJsonElement<dev.minios.ocremote.domain.model.ServerShellJob>(payload(conn, "/api/shell/${id(jobId)}", directory = directory).data()).also { check(it.id == jobId) }
    suspend fun createShellJob(conn: ServerConnection, directory: String, sessionId: String, command: String): dev.minios.ocremote.domain.model.ServerShellJob =
        json.decodeFromJsonElement(payload(conn, "/api/shell", HttpMethod.Post, buildJsonObject {
            put("command", command); put("cwd", directory); putJsonObject("metadata") { put("sessionID", sessionId) }
        }, directory).data())
    suspend fun shellOutput(conn: ServerConnection, directory: String, jobId: String, cursor: Long): dev.minios.ocremote.domain.model.ServerShellJob.Output {
        require(cursor >= 0)
        return json.decodeFromJsonElement<dev.minios.ocremote.domain.model.ServerShellJob.Output>(payload(conn, "/api/shell/${id(jobId)}/output", directory = directory,
            query = mapOf("cursor" to cursor.toString(), "limit" to "65536")).data()).also {
            check(it.cursor >= cursor && it.cursor <= it.size) { "Invalid shell output cursor" }
        }
    }
    suspend fun removeShellJob(conn: ServerConnection, directory: String, jobId: String) = request(conn, "/api/shell/${id(jobId)}", HttpMethod.Delete, directory = directory)
    suspend fun sessionStatistics(conn: ServerConnection, from: Long?, to: Long?, projectId: String?, timezone: String): dev.minios.ocremote.domain.model.SessionStatistics {
        require(from == null || to == null || from < to)
        return json.decodeFromJsonElement(payload(conn, "/api/experimental/session/stats", query = mapOf(
            "from" to from?.toString(), "to" to to?.toString(), "project" to projectId?.takeIf { it.isNotBlank() }, "timezone" to timezone, "tools" to "detail")).data())
    }

    suspend fun shellSettings(conn: ServerConnection): dev.minios.ocremote.domain.model.ServerShellSettings {
        val options = json.decodeFromJsonElement<List<dev.minios.ocremote.domain.model.ServerShellOption>>(payload(conn, "/api/config/shell"))
        val entries = payload(conn, "/api/config").jsonArray
        val shell = entries.mapNotNull { (it.jsonObject["info"] as? JsonObject)?.get("shell")?.jsonPrimitive?.contentOrNull }.lastOrNull()
        return dev.minios.ocremote.domain.model.ServerShellSettings(options, shell)
    }

    suspend fun setGlobalShell(conn: ServerConnection, shell: String?) {
        request(conn, "/api/experimental/config", HttpMethod.Patch,
            buildJsonObject { put("shell", shell?.let(::JsonPrimitive) ?: JsonNull) })
    }

    suspend fun paths(conn: ServerConnection, directory: String? = null): ServerPaths {
        val location = payload(conn, "/api/location", directory = directory).jsonObject
        val directory = location.str("directory")
        return ServerPaths(home = location.str("home").ifBlank { directory },
            worktree = location["project"]?.jsonObject?.str("canonical").orEmpty(), directory = directory)
    }

    suspend fun projects(conn: ServerConnection, archived: Boolean = false): List<Project> =
        payload(conn, "/api/project", query = mapOf("archived" to "true".takeIf { archived }))
            .jsonArray.map { V2Protocol.project(json, it.jsonObject) }

    suspend fun projectIdAt(conn: ServerConnection, directory: String? = null): String {
        val location = payload(conn, "/api/location", directory = directory).jsonObject
        return location["project"]!!.jsonObject.str("id").also { check(it.isNotBlank()) }
    }

    suspend fun currentProject(conn: ServerConnection, directory: String? = null): Project {
        val projectId = projectIdAt(conn, directory)
        return projects(conn, archived = directory != null).firstOrNull { it.id == projectId }
            ?: error("Current OpenCode project is unavailable")
    }

    suspend fun agents(conn: ServerConnection, directory: String? = null): List<AgentInfo> =
        payload(conn, "/api/agent", directory = directory).data().jsonArray.map { V2Protocol.agent(json, it.jsonObject) }

    suspend fun sessions(conn: ServerConnection, directory: String? = null, parentId: String? = "null", archived: Boolean? = null): List<Session> {
        val result = mutableListOf<Session>()
        val cursors = mutableSetOf<String>()
        var cursor: String? = null
        do {
            val query = if (cursor == null) mapOf(
                "directory" to directory, "parentID" to parentId, "limit" to "100", "order" to "desc",
                "archived" to archived?.toString(),
            ) else mapOf("limit" to "100", "cursor" to cursor)
            val page = payload(conn, "/api/session", query = query).jsonObject
            result += page.data().jsonArray.map { V2Protocol.session(json, it.jsonObject) }
            cursor = page["cursor"]?.jsonObject?.get("next")?.jsonPrimitive?.contentOrNull
            check(cursor == null || cursors.add(cursor)) { "Repeated OpenCode session pagination cursor" }
        } while (cursor != null)
        return result.distinctBy { it.id }
    }

    /** Full-server root discovery, same endpoint as sessions(), but with a strict request budget.
     * More than maxRows results accurately report complete=false. */
    suspend fun boundedRootSessions(
        conn: ServerConnection, maxRows: Int = 500, after: String? = null,
    ): BoundedSessionCatalogue {
        require(maxRows in 1..500)
        require(after == null || after.length in 1..2048 && after.none(Char::isISOControl))
        val found = mutableListOf<Session>()
        val cursors = mutableSetOf<String>()
        var cursor: String? = after
        if (cursor != null) cursors += cursor
        var complete = false
        do {
            val left = maxRows - found.size
            if (left <= 0) break
            val query = if (cursor == null)
                mapOf("parentID" to "null", "archived" to "false",
                    "order" to "desc", "limit" to minOf(left, 100).toString())
            else mapOf("limit" to minOf(left, 100).toString(), "cursor" to cursor)
            val page = payload(conn, "/api/session", query = query).jsonObject
            val rows = page.data().jsonArray
            require(rows.size <= minOf(left, 100))
            found += rows.map { V2Protocol.session(json, it.jsonObject) }
            cursor = page["cursor"]?.jsonObject?.get("next")?.jsonPrimitive?.contentOrNull
            complete = cursor == null
            check(cursor == null || cursors.add(cursor)) { "Repeated OpenCode session cursor" }
        } while (!complete && found.size < maxRows)
        return BoundedSessionCatalogue(found.distinctBy { it.id }, complete, cursor)
    }

    /** Child-family recovery has a caller budget; do not fetch the unbounded all-session pager first. */
    internal suspend fun childSessions(conn: ServerConnection, directory: String?, parentId: String, budget: Int): List<Session> {
        require(budget in 1..100)
        val result = mutableListOf<Session>()
        val cursors = mutableSetOf<String>()
        var cursor: String? = null
        var remaining = budget
        do {
            val query = if (cursor == null) mapOf("directory" to directory, "parentID" to parentId,
                "limit" to remaining.toString(), "order" to "desc")
            else mapOf("limit" to remaining.toString(), "cursor" to cursor)
            val page = payload(conn, "/api/session", query = query).jsonObject
            val rows = page.data().jsonArray
            result += rows.take(remaining).map { V2Protocol.session(json, it.jsonObject) }
            // Count rows, not unique IDs: duplicate pages cannot create an unbounded request loop.
            remaining -= minOf(remaining, rows.size)
            if (remaining == 0 || rows.isEmpty()) break
            cursor = page["cursor"]?.jsonObject?.get("next")?.jsonPrimitive?.contentOrNull
            check(cursor == null || cursors.add(cursor)) { "Repeated OpenCode child pagination cursor" }
        } while (cursor != null)
        return result.distinctBy { it.id }
    }

    suspend fun statuses(conn: ServerConnection): Map<String, SessionStatus> =
        payload(conn, "/api/session/active").data().jsonObject.mapValues { V2Protocol.sessionStatus(it.value.jsonObject) }

    suspend fun session(conn: ServerConnection, sessionId: String): Session =
        V2Protocol.session(json, payload(conn, "/api/session/${id(sessionId)}").data().jsonObject)

    suspend fun createSession(conn: ServerConnection, title: String?, parentId: String?, directory: String?): Session {
        val body = buildJsonObject {
            title?.let { put("title", it) }; parentId?.let { put("parentID", it) }
            directory?.let { putJsonObject("location") { put("directory", it) } }
        }
        return V2Protocol.session(json, payload(conn, "/api/session", HttpMethod.Post, body).data().jsonObject)
    }

    suspend fun updateSession(conn: ServerConnection, sessionId: String, title: String): Session {
        request(conn, "/api/session/${id(sessionId)}", HttpMethod.Patch, buildJsonObject { put("title", title) })
        return session(conn, sessionId)
    }

    suspend fun setSessionArchived(conn: ServerConnection, sessionId: String, archived: Boolean): Session {
        request(conn, "/api/session/${id(sessionId)}", HttpMethod.Patch, buildJsonObject { put("archived", archived) })
        return session(conn, sessionId).also {
            check(it.isArchived == archived) { "Server did not apply the session archive change" }
        }
    }

    suspend fun moveSession(conn: ServerConnection, sessionId: String, directory: String) {
        require(directory.isNotBlank())
        request(conn, "/api/session/${id(sessionId)}/move", HttpMethod.Post,
            buildJsonObject { put("directory", directory); put("delivery", "queue") })
    }

    suspend fun action(conn: ServerConnection, sessionId: String, action: String, body: JsonObject = JsonObject(emptyMap())): Boolean {
        request(conn, "/api/session/${id(sessionId)}/$action", HttpMethod.Post, body)
        return true
    }

    suspend fun diffs(conn: ServerConnection, sessionId: String): List<FileDiff> =
        json.decodeFromJsonElement(payload(conn, "/api/session/${id(sessionId)}/diff").data())

    suspend fun revert(conn: ServerConnection, sessionId: String, messageId: String): Session {
        action(conn, sessionId, "revert/stage", buildJsonObject { put("messageID", messageId) })
        return session(conn, sessionId)
    }

    suspend fun unrevert(conn: ServerConnection, sessionId: String): Session {
        request(conn, "/api/session/${id(sessionId)}/revert", HttpMethod.Delete)
        return session(conn, sessionId)
    }

    suspend fun fork(conn: ServerConnection, sessionId: String, messageId: String?, current: () -> Boolean = { true }): Session =
        forkSessionRequest(client, json, conn, sessionId, messageId, true, current = current)

    private suspend fun messagePagePayload(conn: ServerConnection, sessionId: String, limit: Int, before: String?,
        maxResponseBytes: Long,
    ): JsonObject = client.prepareGet("${conn.baseUrl}/api/session/${id(sessionId)}/message") {
        conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
        parameter("limit", limit)
        header(CAPABILITIES_HEADER, MEDIA_URI_CAPABILITY)
        if (before == null) parameter("order", "desc") else parameter("cursor", before)
    }.execute { response ->
        verifyResponse(response)
        if ((response.contentLength() ?: 0) > maxResponseBytes && limit > 1) {
            response.bodyAsChannel().cancel(null)
            return@execute messagePagePayload(conn, sessionId, (limit / 2).coerceAtLeast(1), before, maxResponseBytes)
        }
        if ((response.contentLength() ?: 0) > maxHistoryBytes) throw V2ResponseLimitException()
        val raw = withContext(Dispatchers.IO) { File.createTempFile("oc-v2-messages-", ".json") }
        var transformed: File? = null
        try {
            withContext(Dispatchers.IO) {
                FileOutputStream(raw).use { output -> copyResponse(response, output, maxBytes = maxHistoryBytes) }
                val safe = File.createTempFile("oc-v2-safe-messages-", ".json")
                transformed = safe
                V2HistoryGuardReader(InputStreamReader(FileInputStream(raw), Charsets.UTF_8), historyLimits).use { input ->
                    OutputStreamWriter(FileOutputStream(safe), Charsets.UTF_8).use { output ->
                        transformMessageJson(input, output, omitPayloadFields = raw.length() > maxResponseBytes,
                            cacheImageDataUrl = imageCache?.let { cache -> cache::cacheDataUrl },
                            preserveEnvelopeData = true)
                    }
                }
                InputStreamReader(FileInputStream(safe), Charsets.UTF_8).use {
                    readV2Response(json, it, "/api/session/${id(sessionId)}/message", historyLimits).jsonObject
                }
            }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { raw.delete(); transformed?.delete() }
        }
    }

    suspend fun messagesPage(conn: ServerConnection, sessionId: String, limit: Int?, before: String?,
        maxResponseBytes: Long = 32L * 1024 * 1024,
    ): MessagePage {
        val page = messagePagePayload(conn, sessionId, limit ?: 100, before, maxResponseBytes)
        var parentId = ""
        val messages = page.data().jsonArray.map { it.jsonObject }
            .sortedWith(compareBy({ it["time"]?.jsonObject?.get("created")?.jsonPrimitive?.longOrNull ?: 0 }, { it.str("id") }))
            .mapNotNull { value ->
                if (value.str("type") == "user") parentId = value.str("id")
                V2Protocol.message(json, value, sessionId, parentId)?.let { message ->
                    message.copy(parts = message.parts.map { part ->
                        if (part is Part.File && part.url != null && imageCache != null) {
                            part.copy(url = imageCache.cacheDataUrl(part.url) ?: part.url)
                        } else part
                    })
                }
            }
            .sortedWith(compareBy({ it.info.time.created }, { it.info.id }))
        return MessagePage(messages, page["cursor"]?.jsonObject?.get("next")?.jsonPrimitive?.contentOrNull)
    }

    suspend fun message(conn: ServerConnection, sessionId: String, messageId: String): MessageWithParts =
        V2Protocol.message(json, payload(conn, "/api/session/${id(sessionId)}/message/${id(messageId)}",
            headers = mapOf(CAPABILITIES_HEADER to MEDIA_URI_CAPABILITY)).data().jsonObject, sessionId)
            ?: error("This OpenCode message has no chat content")

    suspend fun inbox(conn: ServerConnection, sessionID: String): JsonArray =
        payload(conn, "/api/session/${id(sessionID)}/inbox", headers = mapOf(CAPABILITIES_HEADER to MEDIA_URI_CAPABILITY)).data().jsonArray

    suspend fun cancelInbox(conn: ServerConnection, sessionId: String, inboxId: String) {
        request(conn, "/api/session/${id(sessionId)}/inbox/${id(inboxId)}", HttpMethod.Delete)
    }

    suspend fun changeInboxDelivery(conn: ServerConnection, sessionId: String, inboxId: String, delivery: String) {
        require(delivery == "queue" || delivery == "steer")
        request(conn, "/api/session/${id(sessionId)}/inbox/${id(inboxId)}", HttpMethod.Patch,
            buildJsonObject { put("delivery", delivery) })
    }

    suspend fun export(conn: ServerConnection, sessionId: String): String =
        payload(conn, "/api/experimental/session/${id(sessionId)}/export").data().toString()

    suspend fun prompt(conn: ServerConnection, sessionId: String, messageId: String, parts: List<PromptPart>,
        model: ModelSelection?, agent: String?, variant: String?,
        metadata: JsonObject? = null,
    ) {
        agent?.let { action(conn, sessionId, "agent", buildJsonObject { put("agent", it) }) }
        model?.let { switchModel(conn, sessionId, it, variant) }
        action(conn, sessionId, "prompt", v2PromptBody(messageId, parts, metadata))
    }

    suspend fun switchModel(conn: ServerConnection, sessionId: String, model: ModelSelection, variant: String?) {
        action(conn, sessionId, "model", buildJsonObject {
            putJsonObject("model") { put("providerID", model.providerId); put("id", model.modelId); variant?.let { put("variant", it) } }
        })
    }

    suspend fun permissions(conn: ServerConnection, directory: String?): List<PermissionRequest> =
        payload(conn, "/api/permission/request", directory = directory).data().jsonArray.map { V2Protocol.permission(json, it.jsonObject) }

    suspend fun savedPermissions(conn: ServerConnection, projectId: String?): List<dev.minios.ocremote.domain.model.SavedPermission> {
        val value = try { payload(conn, "/api/permission/saved", query = mapOf("projectID" to projectId)).data() }
        catch (e: OpenCodeHttpException) {
            if (e.statusCode in listOf(404, 405)) throw UnsupportedOperationException("Saved permissions unavailable", e)
            throw e
        }
        return json.decodeFromJsonElement(value)
    }

    suspend fun updateSavedPermission(conn: ServerConnection, permissionId: String, action: String, resource: String): dev.minios.ocremote.domain.model.SavedPermission =
        json.decodeFromJsonElement(payload(conn, "/api/permission/saved/${id(permissionId)}", HttpMethod.Patch,
            buildJsonObject { put("action", action); put("resource", resource) }).data())

    suspend fun removeSavedPermission(conn: ServerConnection, permissionId: String) {
        request(conn, "/api/permission/saved/${id(permissionId)}", HttpMethod.Delete)
    }

    suspend fun replyPermission(conn: ServerConnection, requestId: String, reply: String, message: String?, directory: String?): Boolean {
        val pending = permissions(conn, directory).firstOrNull { it.id == requestId } ?: error("Permission request is no longer pending")
        action(conn, pending.sessionId, "permission/${id(requestId)}/reply", buildJsonObject {
            put("decision", reply); message?.let { put("message", it) }
        })
        return true
    }

    private suspend fun pendingForms(conn: ServerConnection, directory: String?): List<JsonObject> =
        payload(conn, "/api/form", directory = directory, query = mapOf("location[directory]" to directory))
            .data().jsonArray.map { it.jsonObject }

    suspend fun questions(conn: ServerConnection, directory: String?): List<QuestionRequest> =
        pendingForms(conn, directory).mapNotNull { V2Protocol.question(json, it) }

    private suspend fun pendingForm(
        conn: ServerConnection, requestId: String, directory: String?, sessionId: String?,
    ): JsonObject {
        require(requestId.isNotBlank() && (sessionId == null || sessionId.isNotBlank()))
        if (sessionId != null) {
            val form = try {
                payload(conn, "/api/session/${id(sessionId)}/form/${id(requestId)}", directory = directory)
                    .data().jsonObject
            } catch (e: OpenCodeHttpException) {
                // An older server may not expose this read. Never fall back for a typed missing resource.
                if (!(e.statusCode == 405 || e.statusCode == 404 && e.kind == null)) throw e
                null
            }
            if (form != null) {
                check(form.str("id") == requestId && form.str("sessionID") == sessionId) {
                    "OpenCode returned a different form"
                }
                check((form["state"] as? JsonObject)?.str("status") == "pending") {
                    "OpenCode form is no longer pending"
                }
                return form
            }
        }
        return pendingForms(conn, directory).singleOrNull {
            it.str("id") == requestId && it.str("sessionID").isNotBlank() &&
                (sessionId == null || it.str("sessionID") == sessionId)
        } ?: error("OpenCode form is no longer pending")
    }

    suspend fun replyQuestion(
        conn: ServerConnection, requestId: String, answers: List<List<String>>, directory: String?, sessionId: String? = null,
    ): Boolean {
        val form = pendingForm(conn, requestId, directory, sessionId)
        val answer = v2FormAnswer(form, answers, canonical = true)
        action(conn, form.str("sessionID"), "form/${id(requestId)}/reply", buildJsonObject { put("answer", answer) })
        return true
    }

    suspend fun rejectQuestion(
        conn: ServerConnection, requestId: String, directory: String?, sessionId: String? = null,
    ): Boolean {
        val form = pendingForm(conn, requestId, directory, sessionId)
        request(conn, "/api/session/${id(form.str("sessionID"))}/form/${id(requestId)}", HttpMethod.Delete)
        return true
    }

    suspend fun providers(conn: ServerConnection, directory: String? = null): ProviderCatalogResponse {
        val context = CatalogContext(conn, directory)
        return catalogLocks.getOrPut(context) { Mutex() }.withLock {
            var generation = catalogGenerations[conn] ?: 0L
            catalogCache[context]?.takeIf {
                it.expiresAt > System.currentTimeMillis() && it.generation == generation
            }?.let { return@withLock it.value }
            var catalog = loadProviders(conn, directory)
            while (generation != (catalogGenerations[conn] ?: 0L)) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                generation = catalogGenerations[conn] ?: 0L
                catalog = loadProviders(conn, directory)
            }
            // Share model instances between the chat and settings consumers of the same catalog.
            catalogCache.entries.removeIf { it.value.expiresAt <= System.currentTimeMillis() }
            catalogCache[context] = CatalogEntry(catalog, System.currentTimeMillis() + 30_000L, generation)
            catalog
        }
    }

    private suspend fun loadProviders(conn: ServerConnection, directory: String?): ProviderCatalogResponse {
        val providers = payload(conn, "/api/provider", directory = directory).data().jsonArray
        val models = payload(conn, "/api/model", directory = directory).data().jsonArray
        val catalog = V2Protocol.providers(json, providers, models)
        val default = payload(conn, "/api/model/default", directory = directory).data() as? JsonObject
        return if (default == null) catalog else catalog.copy(default = mapOf(default.str("providerID") to default.str("id")))
    }

    private suspend fun <T> catalogMutation(
        conn: ServerConnection, directory: String?, canMutate: () -> Boolean = { true }, operation: suspend () -> T,
    ): T {
        val context = CatalogContext(conn, directory)
        return catalogLocks.getOrPut(context) { Mutex() }.withLock {
            if (!canMutate()) throw kotlinx.coroutines.CancellationException("Provider connection changed")
            try {
                operation()
            } finally {
                // Credentials are shared server-wide, even though catalogs and their locks are local.
                catalogGenerations.merge(conn, 1L, Long::plus)
                catalogCache.keys.removeIf { it.conn == conn }
            }
        }
    }

    suspend fun mcp(conn: ServerConnection, directory: String? = null): Map<String, McpStatus> =
        payload(conn, "/api/mcp", directory = directory).data().jsonArray.associate {
            val server = it.jsonObject
            server.str("name") to json.decodeFromJsonElement<McpStatus>(server["status"]!!).copy(
                title = server.str("title").ifBlank { null }, integrationId = server.str("integrationID").ifBlank { null })
        }

    suspend fun updateMcp(conn: ServerConnection, name: String, connect: Boolean, directory: String? = null): Boolean {
        request(conn, "/api/experimental/mcp/${id(name)}/${if (connect) "connect" else "disconnect"}", HttpMethod.Post, directory = directory)
        return true
    }

    suspend fun addMcp(conn: ServerConnection, name: String, config: JsonObject, directory: String?) {
        request(conn, "/api/experimental/mcp/${id(name)}", HttpMethod.Put,
            buildJsonObject { put("config", config) }, directory = directory)
    }
    suspend fun clientMcpSocket(conn: ServerConnection, name: String, directory: String?): ClientMcpSocket {
        require(Regex("^[a-zA-Z0-9_-]+$").matches(name))
        val ticket = payload(conn, "/api/experimental/client-mcp/token", HttpMethod.Post, directory = directory,
            query = mapOf("name" to name), headers = mapOf("x-opencode-ticket" to "1")).data().jsonObject.str("ticket")
        require(ticket.isNotBlank())
        val base = conn.baseUrl.replaceFirst("https://", "wss://").replaceFirst("http://", "ws://")
        val socket = try {
            client.webSocketSession {
                url("$base/api/experimental/client-mcp")
                conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
                scopedDirectory("/api/experimental/client-mcp", directory)
                parameter("name", name); parameter("ticket", ticket)
            }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { throw java.io.IOException("Client MCP connection failed: ${e.javaClass.simpleName}") }
        return ClientMcpSocket(socket, json)
    }

    suspend fun mcpOAuthMethods(conn: ServerConnection, name: String, directory: String?): dev.minios.ocremote.domain.model.McpOAuthMethods {
        val integrationId = mcp(conn, directory)[name]?.integrationId ?: error("MCP integration ID unavailable")
        val info = payload(conn, "/api/integration/${id(integrationId)}", directory = directory).data().jsonObject
        check(info.str("id") == integrationId)
        val methods = info["methods"]!!.jsonArray.filter { it.jsonObject.str("type") == "oauth" }
            .map { json.decodeFromJsonElement<dev.minios.ocremote.domain.model.McpOAuthMethod>(it) }
        return dev.minios.ocremote.domain.model.McpOAuthMethods(integrationId, methods)
    }

    suspend fun beginMcpOAuth(conn: ServerConnection, integrationId: String, methodId: String, answer: JsonObject?, directory: String?): dev.minios.ocremote.domain.model.McpOAuthChallenge {
        val result = payload(conn, "/api/integration/${id(integrationId)}/connect/oauth", HttpMethod.Post,
            buildJsonObject { put("methodID", methodId); answer?.let { put("answer", it) } }, directory).data().jsonObject
        val mode = result.str("mode")
        val attemptId = result.str("attemptID")
        check(mode in setOf("auto", "code") && attemptId.isNotBlank()) { "Invalid OAuth attempt" }
        return dev.minios.ocremote.domain.model.McpOAuthChallenge(
            result.str("url"), mode, result.str("instructions"), attemptId,
            paste = (result["paste"] as? JsonPrimitive)?.booleanOrNull == true,
            notice = result.str("notice"),
        )
    }
    suspend fun mcpOAuthStatus(conn: ServerConnection, integrationId: String, attemptId: String, directory: String?): dev.minios.ocremote.domain.model.McpOAuthStatus =
        json.decodeFromJsonElement(payload(conn, "/api/integration/${id(integrationId)}/connect/oauth/${id(attemptId)}", directory = directory).data())
    suspend fun completeMcpOAuth(conn: ServerConnection, integrationId: String, attemptId: String, code: String?, directory: String?) {
        request(conn, "/api/integration/${id(integrationId)}/connect/oauth/${id(attemptId)}/complete", HttpMethod.Post,
            buildJsonObject { code?.let { put("code", it) } }, directory)
    }
    suspend fun cancelMcpOAuth(conn: ServerConnection, integrationId: String, attemptId: String, directory: String?) {
        request(conn, "/api/integration/${id(integrationId)}/connect/oauth/${id(attemptId)}", HttpMethod.Delete, directory = directory)
    }
    suspend fun removeMcp(conn: ServerConnection, name: String, directory: String?) {
        request(conn, "/api/experimental/mcp/${id(name)}", HttpMethod.Delete, directory = directory)
    }
    suspend fun mcpResources(conn: ServerConnection, directory: String?): dev.minios.ocremote.domain.model.McpResourceCatalog =
        json.decodeFromJsonElement(extensionPayload(conn, "/api/mcp/resource", directory).data())

    private suspend fun extensionPayload(conn: ServerConnection, path: String, directory: String?,
        method: HttpMethod = HttpMethod.Get, body: JsonObject? = null,
    ): JsonElement = try { payload(conn, path, method, body, directory) }
    catch (e: OpenCodeHttpException) {
        if (e.statusCode in listOf(404, 405)) throw UnsupportedOperationException("Extension API unavailable", e)
        throw e
    }

    suspend fun skills(conn: ServerConnection, directory: String?): List<dev.minios.ocremote.domain.model.ServerSkill> =
        json.decodeFromJsonElement(extensionPayload(conn, "/api/skill", directory).data())
    suspend fun activateSkill(conn: ServerConnection, sessionId: String, skillId: String) {
        request(conn, "/api/experimental/session/${id(sessionId)}/skill", HttpMethod.Post,
            buildJsonObject { put("id", skillId); put("resume", true) })
    }
    suspend fun plugins(conn: ServerConnection, directory: String?): List<dev.minios.ocremote.domain.model.ServerPlugin> =
        json.decodeFromJsonElement(extensionPayload(conn, "/api/plugin", directory).data())
    suspend fun checkPlugins(conn: ServerConnection, directory: String?): List<dev.minios.ocremote.domain.model.ServerPlugin> =
        json.decodeFromJsonElement(extensionPayload(conn, "/api/plugin/check", directory, HttpMethod.Post, JsonObject(emptyMap())).data())
    suspend fun updatePlugin(conn: ServerConnection, target: String, directory: String?) {
        require(target.isNotBlank())
        request(conn, "/api/plugin/update", HttpMethod.Post,
            buildJsonObject { put("targets", JsonArray(listOf(JsonPrimitive(target)))) }, directory = directory)
    }

    private suspend fun integration(conn: ServerConnection, providerId: String, directory: String?): JsonObject {
        val provider = payload(conn, "/api/provider/${id(providerId)}", directory = directory).data().jsonObject
        val integrationId = provider.str("integrationID").ifBlank { providerId }
        return payload(conn, "/api/integration/${id(integrationId)}", directory = directory).data().jsonObject
    }

    suspend fun providerIntegrationMethods(conn: ServerConnection, providerId: String, directory: String?): dev.minios.ocremote.domain.model.McpOAuthMethods {
        val info = integration(conn, providerId, directory)
        return dev.minios.ocremote.domain.model.McpOAuthMethods(info.str("id"), info["methods"]!!.jsonArray.mapNotNull {
            val method = it.jsonObject
            val type = method.str("type")
            if (type !in setOf("key", "oauth", "external", "command")) null
            else decodeIntegrationMethod(method)
        })
    }

    suspend fun connectIntegrationMethod(conn: ServerConnection, integrationId: String, method: dev.minios.ocremote.domain.model.McpOAuthMethod,
        answer: JsonObject?, key: String?, directory: String?, canMutate: () -> Boolean = { true },
    ): dev.minios.ocremote.domain.model.McpOAuthChallenge {
        if (!canMutate()) throw kotlinx.coroutines.CancellationException("Integration connection changed")
        require(method.type in setOf("key", "external", "command", "oauth"))
        if (method.type == "oauth") return beginMcpOAuth(conn, integrationId, method.id, answer, directory)
        val path = "/api/integration/${id(integrationId)}/connect/${method.type}"
        val body = buildJsonObject {
            if (method.type == "key") put("key", requireNotNull(key).also { require(it.isNotBlank()) })
            else put("methodID", method.id)
            if (method.type != "command") answer?.let { put("answer", it) }
        }
        if (method.type == "command") {
            val attempt = payload(conn, path, HttpMethod.Post, body, directory).data().jsonObject
            val attemptId = attempt.str("attemptID")
            check(attemptId.isNotBlank()) { "Invalid command attempt" }
            return dev.minios.ocremote.domain.model.McpOAuthChallenge("", "command", attemptId = attemptId)
        }
        catalogMutation(conn, directory, canMutate) { request(conn, path, HttpMethod.Post, body, directory) }
        return dev.minios.ocremote.domain.model.McpOAuthChallenge("", "complete")
    }

    suspend fun integrationCommandStatus(conn: ServerConnection, integrationId: String, attemptId: String, directory: String?): dev.minios.ocremote.domain.model.McpOAuthStatus =
        json.decodeFromJsonElement(payload(conn, "/api/integration/${id(integrationId)}/connect/command/${id(attemptId)}", directory = directory).data())

    suspend fun cancelIntegrationCommand(conn: ServerConnection, integrationId: String, attemptId: String, directory: String?) {
        request(conn, "/api/integration/${id(integrationId)}/connect/command/${id(attemptId)}", HttpMethod.Delete, directory = directory)
    }

    suspend fun invalidateProviderCatalog(conn: ServerConnection, directory: String?) = catalogMutation(conn, directory) { Unit }

    suspend fun credentials(conn: ServerConnection): List<dev.minios.ocremote.domain.model.ServerCredential> =
        json.decodeFromJsonElement(payload(conn, "/api/credential").data())

    suspend fun renameCredential(conn: ServerConnection, credentialId: String, label: String, canMutate: () -> Boolean = { true }) =
        catalogMutation(conn, null, canMutate) {
            request(conn, "/api/credential/${id(credentialId)}", HttpMethod.Patch, buildJsonObject { put("label", label) })
        }

    suspend fun activateCredential(conn: ServerConnection, credentialId: String, canMutate: () -> Boolean = { true }) =
        catalogMutation(conn, null, canMutate) {
            request(conn, "/api/credential/${id(credentialId)}/activate", HttpMethod.Post)
        }

    suspend fun removeCredential(conn: ServerConnection, credentialId: String, canMutate: () -> Boolean = { true }) =
        catalogMutation(conn, null, canMutate) {
            request(conn, "/api/credential/${id(credentialId)}", HttpMethod.Delete)
        }

    suspend fun authMethods(conn: ServerConnection, directory: String? = null): Map<String, List<ProviderAuthMethod>> {
        val integrations = payload(conn, "/api/integration", directory = directory).data().jsonArray.associateBy { it.jsonObject.str("id") }
        return payload(conn, "/api/provider", directory = directory).data().jsonArray.associate {
            val provider = it.jsonObject
            val methods = integrations[provider.str("integrationID")]?.jsonObject?.get("methods") as? JsonArray
            provider.str("id") to methods.orEmpty().mapNotNull { method ->
                val obj = method.jsonObject
                when (obj.str("type")) {
                    "oauth" -> ProviderAuthMethod("oauth", obj.str("label"))
                    "key" -> ProviderAuthMethod("api", obj.str("label").ifBlank { "API key" })
                    else -> null
                }
            }
        }
    }

    suspend fun setApiKey(conn: ServerConnection, providerId: String, key: String, directory: String? = null): Boolean = catalogMutation(conn, directory) {
        val integration = integration(conn, providerId, directory)
        request(conn, "/api/integration/${id(integration.str("id"))}/connect/key", HttpMethod.Post,
            buildJsonObject { put("key", key) }, directory = directory)
        true
    }

    suspend fun removeAuth(conn: ServerConnection, providerId: String, directory: String? = null): Boolean = catalogMutation(conn, directory) {
        val integrationId = integration(conn, providerId, directory).str("id")
        val providers = payload(conn, "/api/provider", directory = directory).data().jsonArray
        val sharedProviders = providers.filter {
            it.jsonObject.str("integrationID").ifBlank { it.jsonObject.str("id") } == integrationId
        }
        require(sharedProviders.size <= 1) {
            "Cannot disconnect this provider: its integration is shared by multiple providers. Manage shared credentials in the OpenCode web client."
        }
        val credentials = payload(conn, "/api/credential", directory = directory).data().jsonArray
        for (credential in credentials) {
            val obj = credential.jsonObject
            if (obj.str("integrationID") == integrationId) request(conn, "/api/credential/${id(obj.str("id"))}", HttpMethod.Delete, directory = directory)
        }
        true
    }

    suspend fun authorizeOauth(conn: ServerConnection, providerId: String, methodIndex: Int, directory: String? = null): ProviderOauthAuthorization {
        val integration = integration(conn, providerId, directory)
        val methods = integration["methods"]!!.jsonArray.filter { it.jsonObject.str("type") in listOf("oauth", "key") }
        val method = methods.getOrNull(methodIndex)?.jsonObject ?: error("OAuth method is unavailable")
        require(method.str("type") == "oauth") { "Selected method is not OAuth" }
        require((method["form"] as? JsonArray).isNullOrEmpty()) { "This OAuth method requires a form; connect it using the OpenCode web client" }
        val integrationId = integration.str("id")
        val attempt = payload(conn, "/api/integration/${id(integrationId)}/connect/oauth", HttpMethod.Post,
            buildJsonObject { put("methodID", method.str("id")) }, directory = directory).data().jsonObject
        oauthAttempts[CatalogContext(conn, directory) to providerId] = integrationId to attempt.str("attemptID")
        return ProviderOauthAuthorization(url = attempt.str("url"),
            method = if (attempt.str("mode") == "code") "code" else "auto",
            instructions = attempt.str("instructions"))
    }

    suspend fun completeOauth(conn: ServerConnection, providerId: String, code: String?, directory: String? = null): Boolean = catalogMutation(conn, directory) {
        val (integrationId, attemptId) = oauthAttempts[CatalogContext(conn, directory) to providerId] ?: error("Start OAuth authorization again")
        val path = "/api/integration/${id(integrationId)}/connect/oauth/${id(attemptId)}"
        if (code != null) request(conn, "$path/complete", HttpMethod.Post, buildJsonObject { put("code", code) }, directory = directory)
        val status = payload(conn, path, directory = directory).data().jsonObject
        status.str("status") == "complete"
    }

    suspend fun config(conn: ServerConnection, directory: String? = null): ServerConfigResponse {
        val entries = payload(conn, "/api/config", directory = directory).jsonArray
        val config = entries.fold(JsonObject(emptyMap())) { result, entry ->
            val info = entry.jsonObject["info"] as? JsonObject ?: JsonObject(emptyMap())
            JsonObject(result + info)
        }
        val providers = payload(conn, "/api/provider", directory = directory).data().jsonArray
        val disabled = providers.filter { it.jsonObject.str("activation") == "disabled" }.map { it.jsonObject.str("id") }
        val model = when (val ref = config["model"]) {
            is JsonPrimitive -> ref.contentOrNull
            is JsonObject -> "${ref.str("providerID")}/${ref.str("model")}"
            else -> null
        }
        return ServerConfigResponse(disabledProviders = disabled, model = model,
            modelVariant = (config["model"] as? JsonObject)?.str("variant")?.ifBlank { null },
            defaultAgent = config.str("default_agent").ifBlank { null }, readOnly = true)
    }

    suspend fun commands(conn: ServerConnection, directory: String? = null): List<CommandInfo> =
        json.decodeFromJsonElement(payload(conn, "/api/command", directory = directory).data())

    suspend fun vcsStatus(conn: ServerConnection, directory: String): List<WorkspaceVcsChange> =
        json.decodeFromJsonElement(payload(conn, "/api/vcs/status", directory = directory).data())

    suspend fun watchFile(conn: ServerConnection, path: String, directory: String): Boolean {
        val target = serverFileRequest(path, directory)
        return try {
            request(conn, "/api/experimental/fs/watch", HttpMethod.Post,
                buildJsonObject { put("path", target.path) }, directory = target.directory)
            true
        } catch (e: OpenCodeHttpException) {
            if (e.statusCode == 404 || e.statusCode == 405) false else throw e
        }
    }

    suspend fun vcsReviewBase(conn: ServerConnection, directory: String): WorkspaceReviewBase? =
        json.decodeFromJsonElement(payload(conn, "/api/vcs/base", directory = directory).data())

    suspend fun vcsBranches(conn: ServerConnection, directory: String): List<String> =
        json.decodeFromJsonElement(payload(conn, "/api/vcs/branch", directory = directory, query = mapOf("limit" to "50")).data())

    suspend fun vcsDiff(conn: ServerConnection, directory: String, mode: WorkspaceDiffMode, base: String? = null): List<WorkspaceVcsChange> =
        json.decodeFromJsonElement(payload(conn, "/api/vcs/diff", directory = directory,
            query = mapOf("mode" to workspaceDiffMode(mode, true), "context" to "3", "base" to base)).data())

    suspend fun findFiles(conn: ServerConnection, query: String, type: String?, directory: String?, limit: Int?): List<String> =
        payload(conn, "/api/fs/find", directory = directory,
            query = mapOf("query" to query, "type" to type, "limit" to limit?.toString())).data().jsonArray.map { entry ->
            if (entry is JsonPrimitive) entry.content else entry.jsonObject.str("path")
        }

    suspend fun readFile(conn: ServerConnection, path: String, directory: String?, maxBytes: Long = 8L * 1024 * 1024): FileContent {
        val target = directory?.takeIf { it.isNotBlank() }?.let { serverFileRequest(path, it) }
            ?: if (path.startsWith('/') || isWindowsServerPath(path)) serverFileRequest(path, "") else null
        val encoded = (target?.path ?: path).split('/').joinToString("/") { id(it) }
        return client.withOwnedStreamCall { owner ->
            client.prepareGet("${conn.baseUrl}/api/fs/read/$encoded") {
                owner.tag(this)
                conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
                directoryHeader(target?.directory ?: directory)
            }.execute { response ->
                owner.consume(response) {
                    verifyResponse(response)
                    val mime = response.contentType()?.withoutParameters()?.toString() ?: "application/octet-stream"
                    if ((response.contentLength() ?: 0) > maxBytes) throw V2ResponseLimitException()
                    val bytes = withContext(Dispatchers.IO) {
                        V2LimitedInputStream(response.bodyAsChannel().toInputStream(), maxBytes).use { input ->
                            val output = java.io.ByteArrayOutputStream()
                            input.copyTo(output)
                            output.toByteArray()
                        }
                    }
                    val text = mime.startsWith("text/") || mime in listOf("application/json", "application/xml", "application/javascript") ||
                        (mime == "application/octet-stream" && bytes.none { it == 0.toByte() } && runCatching {
                            Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes))
                        }.isSuccess)
                    val specificMime = mime.takeUnless { it == "application/octet-stream" }
                    if (text) FileContent("text", bytes.toString(Charsets.UTF_8), mimeType = specificMime)
                        else FileContent("binary", Base64.getEncoder().encodeToString(bytes), encoding = "base64", mimeType = specificMime)
                }
            }
        }
    }

    suspend fun listDirectory(conn: ServerConnection, path: String, directory: String?): List<FileNode> =
        payload(conn, "/api/fs/list", directory = directory, query = mapOf("path" to path)).data().jsonArray.map {
            val obj = it.jsonObject
            val entryPath = obj.str("path")
            FileNode(name = entryPath.trimEnd('/').substringAfterLast('/'), path = entryPath, type = obj.str("type"))
        }

    suspend fun downloadFile(
        conn: ServerConnection, path: String, directory: String?, output: java.io.OutputStream,
        onProgress: (Long, Long?) -> Unit,
    ): String? {
        val target = directory?.takeIf(String::isNotBlank)?.let { serverFileRequest(path, it) }
            ?: if (path.startsWith('/') || isWindowsServerPath(path)) serverFileRequest(path, "") else null
        val encoded = (target?.path ?: path).split('/').joinToString("/") { id(it) }
        return client.withOwnedStreamCall { owner ->
            client.prepareGet("${conn.baseUrl}/api/fs/read/$encoded") {
                owner.tag(this)
                conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
                directoryHeader(target?.directory ?: directory)
                header(HttpHeaders.AcceptEncoding, "identity")
            }.execute { response ->
                owner.consume(response) {
                    verifyResponse(response)
                    val total = response.contentLength()?.takeIf { it >= 0 }
                    var count = 0L
                    onProgress(count, total)
                    withContext(Dispatchers.IO) {
                        copyResponse(response, output) { bytes -> count = bytes; onProgress(bytes, total) }
                    }
                    check(total == null || count == total) { "Incomplete file download" }
                    response.contentType()?.withoutParameters()?.toString()
                }
            }
        }
    }

    suspend fun writeFile(conn: ServerConnection, path: String, directory: String, bytes: ByteArray) {
        client.preparePost("${conn.baseUrl}/api/experimental/fs/write") {
            conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
            directoryHeader(directory)
            parameter("path", path)
            contentType(ContentType.Application.OctetStream)
            setBody(bytes)
        }.execute { verifyResponse(it) }
    }

    suspend fun uploadFile(conn: ServerConnection, path: String, directory: String, input: InputStream,
        onProgress: (Long) -> Unit) {
        client.preparePost("${conn.baseUrl}/api/experimental/fs/write") {
            conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
            directoryHeader(directory)
            parameter("path", path)
            setBody(object : io.ktor.http.content.OutgoingContent.WriteChannelContent() {
                override val contentType = ContentType.Application.OctetStream
                override suspend fun writeTo(channel: io.ktor.utils.io.ByteWriteChannel) {
                    withContext(Dispatchers.IO) {
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        var total = 0L
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            if (count == 0) continue
                            channel.writeFully(buffer, 0, count)
                            total += count
                            onProgress(total)
                        }
                    }
                }
            })
        }.execute { verifyResponse(it) }
    }

    suspend fun createPty(conn: ServerConnection, title: String?, cwd: String?, directory: String?,
        command: String? = null, args: List<String>? = null,
    ): PtyInfo =
        json.decodeFromJsonElement(payload(conn, "/api/pty", HttpMethod.Post, buildJsonObject {
            title?.let { put("title", it) }; cwd?.let { put("cwd", it) }
            command?.let { put("command", it) }
            args?.let { put("args", JsonArray(it.map(::JsonPrimitive))) }
        }, directory).data())

    suspend fun getPty(conn: ServerConnection, ptyId: String, directory: String?): PtyInfo =
        json.decodeFromJsonElement<PtyInfo>(payload(conn, "/api/pty/${id(ptyId)}", directory = directory).data())
            .also { check(it.id == ptyId) }

    suspend fun removePty(conn: ServerConnection, ptyId: String, directory: String?) =
        request(conn, "/api/pty/${id(ptyId)}", HttpMethod.Delete, directory = directory)

    suspend fun persistentTerminals(conn: ServerConnection, sessionId: String): List<dev.minios.ocremote.domain.model.PersistentTerminal> {
        val result = try { payload(conn, "/api/experimental/session/${id(sessionId)}/terminal").data() }
        catch (e: OpenCodeHttpException) {
            if (e.statusCode in listOf(404, 405)) throw UnsupportedOperationException("Persistent terminals unavailable", e)
            throw e
        }
        return json.decodeFromJsonElement<List<dev.minios.ocremote.domain.model.PersistentTerminal>>(result).also { terminals ->
            check(terminals.all { it.sessionId == sessionId }) { "Persistent terminal session mismatch" }
        }
    }

    suspend fun createPersistentTerminal(conn: ServerConnection, sessionId: String, title: String, cwd: String): dev.minios.ocremote.domain.model.PersistentTerminal =
        json.decodeFromJsonElement(payload(conn, "/api/experimental/session/${id(sessionId)}/terminal", HttpMethod.Post,
            buildJsonObject {
                put("title", title); put("cwd", cwd); put("args", JsonArray(emptyList())); put("env", JsonObject(emptyMap()))
                putJsonObject("size") { put("cols", 80); put("rows", 24) }
            }).data())

    suspend fun persistentSnapshot(conn: ServerConnection, ptyId: String): dev.minios.ocremote.domain.model.PersistentTerminal.Snapshot =
        json.decodeFromJsonElement<dev.minios.ocremote.domain.model.PersistentTerminal.Snapshot>(
            payload(conn, "/api/experimental/persistent-pty/${id(ptyId)}/snapshot").data()).also {
            check(it.info.id == ptyId) { "Persistent terminal snapshot mismatch" }
        }

    suspend fun persistentRead(conn: ServerConnection, sessionId: String, lines: Int = 500): dev.minios.ocremote.domain.model.PersistentTerminal.ReadResult? {
        require(lines in 1..65535)
        val data = payload(conn, "/api/experimental/session/${id(sessionId)}/terminal/read", query = mapOf("lines" to lines.toString())).data()
        return if (data == JsonNull) null else json.decodeFromJsonElement(data)
    }

    suspend fun removePersistentTerminal(conn: ServerConnection, ptyId: String) {
        request(conn, "/api/experimental/persistent-pty/${id(ptyId)}", HttpMethod.Delete)
    }

    suspend fun persistentSocket(conn: ServerConnection, terminal: dev.minios.ocremote.domain.model.PersistentTerminal, attachmentId: String,
        takeover: Boolean, control: Boolean = true,
    ): PersistentTerminalSocket {
        require(terminal.output.tail >= 0) { "Invalid terminal output cursor" }
        val ticket = payload(conn, "/api/experimental/persistent-pty/${id(terminal.id)}/connect-token", HttpMethod.Post,
            headers = mapOf("x-opencode-ticket" to "1")).data().jsonObject.str("ticket")
        require(ticket.isNotBlank()) { "Missing terminal ticket" }
        val wsBase = conn.baseUrl.replaceFirst("https://", "wss://").replaceFirst("http://", "ws://")
        val socket = try {
            client.webSocketSession {
                url("$wsBase/api/experimental/persistent-pty/${id(terminal.id)}/connect")
                conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
                parameter("ticket", ticket); parameter("role", if (control) "controller" else "observer"); parameter("takeover", takeover && control)
                parameter("attachment_id", attachmentId); parameter("input_protocol", "1")
                parameter("cursor", terminal.output.tail)
            }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) {
            // Never expose the one-use ticket URL through exceptions or diagnostics.
            throw java.io.IOException("Persistent terminal connection failed: ${e.javaClass.simpleName}")
        }
        return PersistentTerminalSocket(socket, json, attachmentId)
    }

    suspend fun resizePersistentTerminal(conn: ServerConnection, ptyId: String, attachmentId: String, cols: Int, rows: Int) {
        require(cols in 1..1000 && rows in 1..1000 && cols.toLong() * rows <= 100_000)
        request(conn, "/api/experimental/persistent-pty/${id(ptyId)}", HttpMethod.Put, buildJsonObject {
            put("attachmentID", attachmentId)
            putJsonObject("size") { put("cols", cols); put("rows", rows) }
        })
    }

    suspend fun renamePersistentTerminal(conn: ServerConnection, ptyId: String, title: String?): dev.minios.ocremote.domain.model.PersistentTerminal =
        json.decodeFromJsonElement<dev.minios.ocremote.domain.model.PersistentTerminal>(
            payload(conn, "/api/experimental/persistent-pty/${id(ptyId)}", HttpMethod.Put,
                buildJsonObject { put("title", title?.let(::JsonPrimitive) ?: JsonNull) }).data()).also {
            check(it.id == ptyId) { "Persistent terminal rename mismatch" }
        }

    suspend fun resizePty(conn: ServerConnection, ptyId: String, cols: Int, rows: Int, directory: String?): Boolean {
        request(conn, "/api/pty/${id(ptyId)}", HttpMethod.Put,
            buildJsonObject { putJsonObject("size") { put("cols", cols); put("rows", rows) } }, directory)
        return true
    }

    suspend fun ptySocket(conn: ServerConnection, ptyId: String, cursor: Long?, directory: String?): PtySocket {
        val token = payload(conn, "/api/pty/${id(ptyId)}/connect-token", HttpMethod.Post,
            directory = directory, headers = mapOf("x-opencode-ticket" to "1")).data().jsonObject.str("ticket")
        require(token.isNotBlank()) { "OpenCode did not issue a PTY connection ticket" }
        val wsBase = conn.baseUrl.replaceFirst("https://", "wss://").replaceFirst("http://", "ws://")
        val socket = try {
            client.webSocketSession {
                url("$wsBase/api/pty/${id(ptyId)}/connect")
                conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
                cursor?.let { parameter("cursor", it) }
                parameter("ticket", token)
                directoryHeader(directory)
            }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) {
            request(conn, "/api/pty/${id(ptyId)}", directory = directory)
            throw java.io.IOException("PTY connection failed: ${e.javaClass.simpleName}")
        }
        return PtySocket(socket, json)
    }
}

/** Bound sanitizer allocations too: its nextString() runs before the retained-tree reader. */
private class V2HistoryGuardReader(private val input: Reader, private val limits: V2ResponseLimits) : Reader() {
    private var depth = 0
    private var quoted = false
    private var escaped = false
    private var literalChars = 0

    override fun read(buffer: CharArray, offset: Int, length: Int): Int {
        val count = input.read(buffer, offset, length)
        for (index in offset until offset + count.coerceAtLeast(0)) {
            val char = buffer[index]
            if (quoted) {
                if (!escaped && char == '"') {
                    quoted = false
                    literalChars = 0
                } else {
                    if (++literalChars > limits.maxLiteralChars) throw V2ResponseLimitException()
                    escaped = !escaped && char == '\\'
                }
            } else {
                when (char) {
                    '"' -> { quoted = true; escaped = false; literalChars = 0 }
                    '{', '[' -> {
                        literalChars = 0
                        if (++depth > limits.maxDepth) throw V2ResponseLimitException()
                    }
                    '}', ']' -> { depth--; literalChars = 0 }
                    ',', ':', ' ', '\t', '\r', '\n' -> literalChars = 0
                    else -> if (++literalChars > limits.maxLiteralChars) throw V2ResponseLimitException()
                }
            }
        }
        return count
    }

    override fun close() = input.close()
}

internal class V2LimitedInputStream(input: InputStream, private val maxBytes: Long) : FilterInputStream(input) {
    private var readBytes = 0L

    private fun account(count: Int) {
        if (count > 0) readBytes += count
        if (readBytes > maxBytes) throw V2ResponseLimitException()
    }

    override fun read(): Int = `in`.read().also { if (it >= 0) account(1) }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val boundedLength = minOf(length.toLong(), (maxBytes - readBytes + 1).coerceAtLeast(1)).toInt()
        return `in`.read(buffer, offset, boundedLength).also(::account)
    }
}

internal fun v2PromptBody(messageId: String, parts: List<PromptPart>, metadata: JsonObject? = null): JsonObject = buildJsonObject {
    put("id", messageId)
    val text = parts.filter { it.type == "text" }.mapNotNull { it.text }.joinToString("\n")
    put("text", formatQuotedPrompt(metadata.quotedDisplayText() ?: text, metadata.promptQuotes()))
    metadata?.let { put("metadata", it) }
    put("delivery", "steer"); put("resume", true)
    putJsonArray("files") {
        parts.filter { it.type == "file" }.forEach { part -> add(buildJsonObject {
            put("uri", part.url ?: part.path?.let { "file://$it" } ?: error("Attachment URI is missing"))
            part.filename?.let { put("name", it) }
            part.source?.let { put("source", it) }
        }) }
    }
    putJsonArray("agents") {
        parts.filter { it.type == "agent" }.forEach { part -> add(buildJsonObject {
            put("name", part.text ?: part.path ?: error("Agent attachment name is missing"))
        }) }
    }
    require(parts.all { it.type in listOf("text", "file", "agent") }) { "Unsupported OpenCode v2 prompt attachment" }
}

internal fun v2FormAnswer(form: JsonObject, answers: List<List<String>>, canonical: Boolean = false): JsonObject {
    require(supportsNativeForm(form)) { "This OpenCode form requires the web client" }
    val fields = nativeFormFields(form)
    require(fields.size == answers.size) { "Form answer count does not match its fields" }
    val values = if (canonical) answers else answers.mapIndexed { index, selected ->
        if (selected.all { it.isEmpty() } && !fields[index].formBool("required")) return@mapIndexed emptyList()
        selected.map { value -> (fields[index]["options"] as? JsonArray)?.firstOrNull {
            it.jsonObject.formText("label") == value
        }?.jsonObject?.formText("value") ?: value }
    }
    val evaluated = evaluateNativeForm(form, values)
    require(evaluated.invalid.isEmpty()) { "Form answers are invalid" }
    return evaluated.answer
}
