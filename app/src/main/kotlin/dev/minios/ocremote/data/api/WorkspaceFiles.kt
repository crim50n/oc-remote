package dev.minios.ocremote.data.api

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.decodeFromJsonElement
import java.io.InputStream
import java.io.OutputStream
import java.util.Base64

/** Workspace file discovery and byte I/O. Transfer admission and local copies belong to the queue. */
internal class WorkspaceFiles(
    private val httpClient: HttpClient,
    private val json: Json,
    private val v2: OpenCodeV2Api,
    // Streaming full-replacement uploads must not be transparently reissued.
    private val transferV2: OpenCodeV2Api,
    private val isV2: suspend (ServerConnection) -> Boolean,
) {
    suspend fun usesV2(conn: ServerConnection, workspaceId: String? = null): Boolean {
        val modern = isV2(conn)
        if (modern && workspaceId != null) throw UnsupportedOperationException("Legacy workspace IDs are not V2 locations")
        return modern
    }

    suspend fun capabilities(conn: ServerConnection, workspaceId: String? = null): WorkspaceFileCapabilities =
        workspaceFileCapabilities(if (usesV2(conn, workspaceId)) ServerProtocol.V2 else ServerProtocol.V1)

    suspend fun watch(conn: ServerConnection, path: String, directory: String): Boolean =
        if (isV2(conn)) v2.watchFile(conn, path, directory) else false

    suspend fun download(
        conn: ServerConnection, path: String, directory: String?, output: OutputStream,
        base64Encoded: Boolean = false, workspaceId: String? = null, onProgress: (Long, Long?) -> Unit,
    ): String? {
        if (usesV2(conn, workspaceId)) return v2.downloadFile(conn, path, directory, output, onProgress)
        if (base64Encoded) {
            val target = if (workspaceId == null) directory?.takeIf(String::isNotBlank)?.let { serverFileRequest(path, it) } else null
            return httpClient.withOwnedStreamCall { owner ->
                httpClient.prepareGet("${conn.baseUrl}/file/content") {
                    owner.tag(this)
                    conn.authHeader?.let { header("Authorization", it) }
                    (target?.directory ?: directory)?.let { parameter("directory", it) }
                    directoryHeader(target?.directory ?: directory)
                    parameter("path", target?.path ?: path)
                    workspaceId?.let { parameter("workspace", it) }
                }.execute { response ->
                    owner.consume(response) {
                        requireOpenCodeResponse(response, json)
                        withContext(Dispatchers.IO) {
                            val context = currentCoroutineContext()
                            var written = 0L
                            var reported = 0L
                            val progress = object : OutputStream() {
                                override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)
                                override fun write(bytes: ByteArray, offset: Int, length: Int) {
                                    context.ensureActive()
                                    output.write(bytes, offset, length)
                                    written += length
                                    if (written - reported >= 65_536) {
                                        onProgress(written, null)
                                        reported = written
                                    }
                                }
                            }
                            val mime = downloadV1Binary(response.bodyAsChannel().toInputStream(), progress)
                            output.flush()
                            onProgress(written, written)
                            mime
                        }
                    }
                }
            }
        }
        val content = read(conn, path, directory, workspaceId = workspaceId)
        check(content.type != "binary" || content.content.isNotEmpty()) { "This V1 server does not expose the binary file contents" }
        val bytes = if (content.encoding == "base64") Base64.getMimeDecoder().decode(content.content)
            else content.content.toByteArray(Charsets.UTF_8)
        withContext(Dispatchers.IO) { output.write(bytes); output.flush() }
        onProgress(bytes.size.toLong(), bytes.size.toLong())
        return content.mimeType
    }

    suspend fun upload(
        conn: ServerConnection, path: String, directory: String, input: InputStream,
        workspaceId: String? = null, beforeDispatch: () -> Unit = {}, onProgress: (Long) -> Unit,
    ) {
        check(usesV2(conn, workspaceId)) { "File upload is unavailable on the V1 API" }
        beforeDispatch()
        transferV2.uploadFile(conn, path, directory, input, onProgress)
    }

    suspend fun find(
        conn: ServerConnection, query: String, type: String? = null, directory: String? = null,
        limit: Int? = null, dirs: String? = null, workspaceId: String? = null,
    ): List<String> {
        if (usesV2(conn, workspaceId)) return v2.findFiles(conn, query, type, directory, limit)
        return httpClient.get("${conn.baseUrl}/find/file") {
            conn.authHeader?.let { header("Authorization", it) }
            directory?.let { parameter("directory", it) }
            directoryHeader(directory)
            parameter("query", query)
            type?.let { parameter("type", it) }
            limit?.let { parameter("limit", it) }
            dirs?.let { parameter("dirs", it) }
            workspaceId?.let { parameter("workspace", it) }
        }.body()
    }

    suspend fun read(
        conn: ServerConnection, path: String, directory: String? = null,
        maxResponseBytes: Long = 32L * 1024 * 1024, workspaceId: String? = null,
    ): FileContent {
        if (usesV2(conn, workspaceId)) return v2.readFile(conn, path, directory, minOf(maxResponseBytes, 8L * 1024 * 1024))
        val target = if (workspaceId == null) directory?.takeIf(String::isNotBlank)?.let { serverFileRequest(path, it) } else null
        return httpClient.prepareGet("${conn.baseUrl}/file/content") {
            conn.authHeader?.let { header("Authorization", it) }
            (target?.directory ?: directory)?.let { parameter("directory", it) }
            directoryHeader(target?.directory ?: directory)
            parameter("path", target?.path ?: path)
            workspaceId?.let { parameter("workspace", it) }
        }.execute { response ->
            requireOpenCodeResponse(response, json)
            withContext(Dispatchers.IO) {
                V2LimitedInputStream(response.bodyAsChannel().toInputStream(), maxResponseBytes)
                    .reader(Charsets.UTF_8).use { input ->
                        json.decodeFromJsonElement<FileContent>(readV2Response(json, input, "/file/content",
                            V2ResponseLimits(maxRetainedChars = 24 * 1024 * 1024, maxLiteralChars = 24 * 1024 * 1024)))
                    }
            }
        }
    }

    suspend fun list(
        conn: ServerConnection, path: String = "", directory: String? = null, workspaceId: String? = null,
    ): List<FileNode> {
        if (usesV2(conn, workspaceId)) return v2.listDirectory(conn, path, directory)
        return httpClient.prepareGet("${conn.baseUrl}/file") {
            conn.authHeader?.let { header("Authorization", it) }
            directory?.let { parameter("directory", it) }
            directoryHeader(directory)
            parameter("path", path)
            workspaceId?.let { parameter("workspace", it) }
        }.execute { response ->
            requireOpenCodeResponse(response, json)
            withContext(Dispatchers.IO) {
                V2LimitedInputStream(response.bodyAsChannel().toInputStream(), 8L * 1024 * 1024).reader(Charsets.UTF_8).use { input ->
                    val payload = readV2Response(json, input, "/file")
                    check(payload is JsonArray) { "Server did not return a directory listing" }
                    json.decodeFromJsonElement<List<FileNode>>(payload)
                }
            }
        }
    }
}
