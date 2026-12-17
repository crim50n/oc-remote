package dev.minios.ocremote.data.api

import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.domain.model.MessageWithParts
import dev.minios.ocremote.logging.AppLogger as Log
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.contentLength
import io.ktor.http.isSuccess
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter

/** Message reads and streaming export; these operations never admit, retry, or replay a prompt. */
internal class SessionHistory(
    private val httpClient: HttpClient,
    private val json: Json,
    private val settingsRepository: SettingsRepository,
    private val messageImageCache: MessageImageCache,
    private val v2: OpenCodeV2Api,
    private val isV2: suspend (ServerConnection) -> Boolean,
) {
    suspend fun page(
        conn: ServerConnection,
        sessionId: String,
        limit: Int? = null,
        before: String? = null,
        directory: String? = null,
        workspaceId: String? = null,
    ): MessagePage {
        if (isV2(conn)) return v2.messagesPage(conn, sessionId, limit, before,
            settingsRepository.messageHistoryResponseLimitMb.first() * BYTES_PER_MEGABYTE)
        val maxResponseBytes = settingsRepository.messageHistoryResponseLimitMb.first() * BYTES_PER_MEGABYTE
        return legacyPage(conn, sessionId, limit, before, directory, maxResponseBytes, workspaceId)
    }

    @OptIn(ExperimentalSerializationApi::class)
    private suspend fun legacyPage(
        conn: ServerConnection,
        sessionId: String,
        limit: Int?,
        before: String?,
        directory: String?,
        maxResponseBytes: Long,
        workspaceId: String?,
    ): MessagePage {
        val response = httpClient.get("${conn.baseUrl}/session/$sessionId/message") {
            conn.authHeader?.let { header("Authorization", it) }
            limit?.let { parameter("limit", it) }
            before?.let { parameter("before", it) }
            directoryHeader(directory)
            workspaceId?.let { parameter("workspace", it) }
        }
        val contentLength = response.contentLength()
        if (contentLength != null && contentLength > maxResponseBytes && limit != null && limit > 1) {
            response.bodyAsChannel().cancel(null)
            val reducedLimit = (limit / 2).coerceAtLeast(1)
            Log.w(TAG, "Reducing message page limit from $limit to $reducedLimit ($contentLength bytes) for session $sessionId")
            return legacyPage(conn, sessionId, reducedLimit, before, directory, maxResponseBytes, workspaceId)
        }
        val rawFile = withContext(Dispatchers.IO) { File.createTempFile("oc-messages-", ".json") }
        var decodeFile = rawFile
        try {
            withContext(Dispatchers.IO) {
                FileOutputStream(rawFile).use { output ->
                    val channel = response.bodyAsChannel()
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (!channel.isClosedForRead) {
                        val read = channel.readAvailable(buffer)
                        if (read < 0) break
                        if (read > 0) output.write(buffer, 0, read)
                    }
                }
            }
            val oversized = rawFile.length() > maxResponseBytes
            decodeFile = withContext(Dispatchers.IO) {
                File.createTempFile("oc-messages-transformed-", ".json").also { transformed ->
                    InputStreamReader(FileInputStream(rawFile), Charsets.UTF_8).use { input ->
                        OutputStreamWriter(FileOutputStream(transformed), Charsets.UTF_8).use { output ->
                            transformMessageJson(
                                input = input,
                                output = output,
                                omitPayloadFields = oversized,
                                cacheImageDataUrl = messageImageCache::cacheDataUrl,
                            )
                        }
                    }
                }
            }
            if (oversized) {
                Log.w(TAG, "Sanitized oversized message response (${rawFile.length()} bytes) for session $sessionId")
            }
            val messages = withContext(Dispatchers.IO) {
                FileInputStream(decodeFile).use { json.decodeFromStream<List<MessageWithParts>>(it) }
            }
            return MessagePage(
                messages = messages,
                nextCursor = response.headers["X-Next-Cursor"]?.takeIf { it.isNotBlank() },
            )
        } finally {
            withContext(Dispatchers.IO) {
                rawFile.delete()
                if (decodeFile != rawFile) decodeFile.delete()
            }
        }
    }

    /** Stream export JSON directly, with progress and cancellation tied to network reads. */
    suspend fun exportToStream(
        conn: ServerConnection,
        sessionId: String,
        outputStream: OutputStream,
        onProgress: (Long) -> Unit = {},
    ) {
        if (isV2(conn)) {
            v2.exportToStream(conn, sessionId, outputStream, onProgress)
            return
        }
        var bytesWritten = 0L
        // Write session info (small, safe to hold in memory).
        val sessionResponse = httpClient.get("${conn.baseUrl}/session/$sessionId") {
            conn.authHeader?.let { header("Authorization", it) }
        }
        check(sessionResponse.status.isSuccess()) { "Session export failed: HTTP ${sessionResponse.status.value}" }
        val sessionJson = sessionResponse.bodyAsText()
        val header = """{"info":$sessionJson,"messages":"""
        outputStream.write(header.toByteArray())
        bytesWritten += header.toByteArray().size
        outputStream.flush()
        onProgress(bytesWritten)

        httpClient.withOwnedStreamCall { owner ->
            httpClient.prepareGet("${conn.baseUrl}/session/$sessionId/message") {
                owner.tag(this)
                conn.authHeader?.let { header("Authorization", it) }
                timeout { requestTimeoutMillis = HttpTimeout.INFINITE_TIMEOUT_MS; socketTimeoutMillis = 120_000 }
            }.execute { response ->
                owner.consume(response) {
                    check(response.status.isSuccess()) { "Session export failed: HTTP ${response.status.value}" }
                    val source = response.bodyAsChannel()
                    val buffer = ByteArray(8192)
                    while (true) {
                        val read = source.readAvailable(buffer)
                        if (read == -1) break
                        outputStream.write(buffer, 0, read)
                        bytesWritten += read
                        onProgress(bytesWritten)
                    }
                }
            }
        }

        outputStream.write("}".toByteArray())
        bytesWritten += 1
        outputStream.flush()
        onProgress(bytesWritten)
    }

    suspend fun message(
        conn: ServerConnection, sessionId: String, messageId: String,
        directory: String? = null, workspaceId: String? = null,
    ): MessageWithParts {
        if (isV2(conn)) return v2.message(conn, sessionId, messageId)
        return httpClient.get("${conn.baseUrl}/session/$sessionId/message/$messageId") {
            conn.authHeader?.let { header("Authorization", it) }
            directoryHeader(directory)
            workspaceId?.let { parameter("workspace", it) }
        }.body()
    }

    private companion object {
        const val TAG = "OpenCodeApi"
        const val BYTES_PER_MEGABYTE = 1024L * 1024L
    }
}
