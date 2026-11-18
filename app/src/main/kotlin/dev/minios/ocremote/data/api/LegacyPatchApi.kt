package dev.minios.ocremote.data.api

import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.*
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import kotlin.coroutines.coroutineContext

const val MAX_WORKSPACE_PATCH_BYTES = 2 * 1024 * 1024
class PatchSizeException : IOException("Patch exceeds the byte limit")
class PatchFormatException : IOException("Invalid patch response or UTF-8 text")
class VcsApplyException(val reason: String) : IOException("VCS patch application failed: $reason")

/** V1 instance group, not the structured diff API. Never buffer an unbounded HTTP body. */
internal class LegacyPatchApi(private val client: HttpClient, private val json: Json) {
    private suspend fun requireV1(conn: ServerConnection) {
        if (ServerProtocolRegistry.resolve(client, json, conn) != ServerProtocol.V1) {
            throw UnsupportedOperationException("Raw patch operations require V1")
        }
    }

    suspend fun raw(conn: ServerConnection, directory: String, workspaceId: String?): String {
        requireV1(conn)
        return client.prepareGet("${conn.baseUrl}/vcs/diff/raw") {
            scope(conn, directory, workspaceId)
            accept(ContentType.parse("text/x-diff"))
        }.execute { response ->
            requireOpenCodeResponse(response, json)
            if (response.contentType()?.withoutParameters() != ContentType.parse("text/x-diff")) {
                throw PatchFormatException()
            }
            if ((response.headers[HttpHeaders.ContentLength]?.toLongOrNull() ?: 0) > MAX_WORKSPACE_PATCH_BYTES) {
                throw PatchSizeException()
            }
            withContext(Dispatchers.IO) { response.bodyAsChannel().toInputStream().use { readWorkspacePatch(it) } }
        }
    }

    suspend fun apply(conn: ServerConnection, directory: String, workspaceId: String?, patch: String): Boolean {
        requirePatchSize(patch)
        requireV1(conn)
        return client.preparePost("${conn.baseUrl}/vcs/apply") {
            scope(conn, directory, workspaceId)
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject { put("patch", patch) })
        }.execute { response ->
            if (response.status.value == 400) {
                val value = readMetadata(response) as? JsonObject
                val reason = ((value?.get("data") as? JsonObject)?.get("reason") as? JsonPrimitive)
                    ?.takeIf { it.isString }?.content
                if ((value?.get("name") as? JsonPrimitive)?.content == "VcsApplyError" &&
                    reason in setOf("non-git", "not-clean")) throw VcsApplyException(reason!!)
                throw OpenCodeHttpException(400)
            }
            requireOpenCodeResponse(response, json)
            val applied = (readMetadata(response) as? JsonObject)?.get("applied") as? JsonPrimitive
            if (applied == null || applied.isString || applied.booleanOrNull == null) throw PatchFormatException()
            applied.boolean
        }
    }

    private suspend fun readMetadata(response: HttpResponse): JsonElement = withContext(Dispatchers.IO) {
        try {
            V2LimitedInputStream(response.bodyAsChannel().toInputStream(), 65_536).reader(Charsets.UTF_8).use {
                readV2Response(json, it, "/patch-result", V2ResponseLimits(maxNodes = 256,
                    maxRetainedChars = 16_384, maxLiteralChars = 8192, maxDepth = 12))
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { throw PatchFormatException() }
    }

    private fun HttpRequestBuilder.scope(conn: ServerConnection, directory: String, workspaceId: String?) {
        conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
        directoryHeader(directory)
        parameter("directory", directory)
        workspaceId?.let { parameter("workspace", it) }
    }
}

internal fun requirePatchSize(text: String) {
    // Check characters first so an oversized editor paste does not require a huge temporary encoding.
    if (text.length > MAX_WORKSPACE_PATCH_BYTES || text.toByteArray(Charsets.UTF_8).size > MAX_WORKSPACE_PATCH_BYTES) {
        throw PatchSizeException()
    }
}

internal suspend fun readWorkspacePatch(input: InputStream): String {
    val bytes = ByteArrayOutputStream()
    val buffer = ByteArray(16_384)
    while (true) {
        coroutineContext.ensureActive()
        val count = input.read(buffer, 0, minOf(buffer.size, MAX_WORKSPACE_PATCH_BYTES + 1 - bytes.size()))
        if (count < 0) break
        bytes.write(buffer, 0, count)
        if (bytes.size() > MAX_WORKSPACE_PATCH_BYTES) throw PatchSizeException()
    }
    return try {
        Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
    } catch (_: Exception) { throw PatchFormatException() }
}
