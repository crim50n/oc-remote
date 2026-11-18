package dev.minios.ocremote.data.api

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.encodeURLPathPart
import io.ktor.utils.io.ByteReadChannel
import kotlinx.serialization.json.Json
import dev.minios.ocremote.di.TransferHttpClient
import javax.inject.Inject
import javax.inject.Singleton

internal data class RawFileResponse(
    val status: Int,
    val etag: String?,
    val lastModified: String?,
    val contentRange: String?,
    val length: Long?,
    val encoding: String?,
    val mime: String?,
    val acceptsRanges: Boolean,
)

internal interface RawRangeSource {
    suspend fun read(offset: Long?, validator: String?, end: Long? = null,
        consume: suspend (RawFileResponse, ByteReadChannel) -> Unit)
}

/** Only the V2 raw fs endpoint. V1 JSON/Base64 and media-reference endpoints do not inherit this contract.
 * Verified against anomalyco/opencode fedc6f208aa2bd54c1019227214568083f6380ad (v2.2.7),
 * packages/server/src/handlers/fs.ts: serveFile/matchesIfRange/parseRange.
 */
@Singleton
class V2RawFileRanges @Inject constructor(@TransferHttpClient private val client: HttpClient, private val json: Json) {
    internal suspend fun read(conn: ServerConnection, path: String, directory: String?, offset: Long?, validator: String?,
        end: Long?, consume: suspend (RawFileResponse, ByteReadChannel) -> Unit) {
        val target = directory?.takeIf(String::isNotBlank)?.let { serverFileRequest(path, it) }
            ?: if (path.startsWith('/') || isWindowsServerPath(path)) serverFileRequest(path, "") else null
        val encoded = (target?.path ?: path).split('/').joinToString("/") { it.encodeURLPathPart() }
        client.withOwnedStreamCall { owner ->
            client.prepareGet("${conn.baseUrl}/api/fs/read/$encoded") {
                owner.tag(this)
                conn.authHeader?.let { header("Authorization", it) }
                directoryHeader(target?.directory ?: directory)
                header("Accept-Encoding", "identity")
                offset?.let {
                    header("Range", "bytes=$it-${end ?: ""}")
                    validator?.let { value -> header("If-Range", value) }
                }
            }.execute { response ->
                owner.consume(response) {
                    if (response.status.value !in listOf(200, 206, 416)) requireOpenCodeResponse(response, json)
                    val headers = response.headers
                    val length = headers["Content-Length"]?.let {
                        it.toLongOrNull()?.takeIf { value -> value >= 0 } ?: throw java.io.IOException("Invalid body length")
                    }
                    consume(RawFileResponse(response.status.value, headers["ETag"], headers["Last-Modified"],
                        headers["Content-Range"], length, headers["Content-Encoding"], headers["Content-Type"],
                        headers["Accept-Ranges"].equals("bytes", true)), response.bodyAsChannel())
                }
            }
        }
    }
}
