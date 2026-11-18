package dev.minios.ocremote.data.api

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import io.ktor.utils.io.readAvailable
import java.io.OutputStream
import java.security.MessageDigest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal const val MEDIA_URI_CAPABILITY = "experimental-media-uri"
internal const val CAPABILITIES_HEADER = "X-OpenCode-Capabilities"
private val mediaPattern = Regex("^media:([0-9a-f]{64})$")
fun mediaReferenceHash(uri: String?): String? = uri?.let { mediaPattern.matchEntire(it)?.groupValues?.get(1) }

internal suspend fun downloadV2Media(
    client: HttpClient, conn: ServerConnection, uri: String, output: OutputStream,
    maxBytes: Long? = null, onProgress: (Long, Long?) -> Unit,
) {
    val hash = requireNotNull(mediaReferenceHash(uri)) { "Invalid media reference" }
    client.withOwnedStreamCall { owner ->
        client.prepareGet("${conn.baseUrl}/api/experimental/media/$hash") {
            owner.tag(this)
            conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
        }.execute { response ->
            owner.consume(response) {
                if (response.status.value in listOf(401, 403)) throw ServerAuthenticationException(response.status.value)
                if (!response.status.isSuccess()) throw OpenCodeHttpException(response.status.value)
                val total = response.headers[HttpHeaders.ContentLength]?.toLongOrNull()?.takeIf { it >= 0 }
                require(maxBytes == null || total == null || total <= maxBytes) { "Media exceeds preview limit" }
                val digest = MessageDigest.getInstance("SHA-256")
                val channel = response.bodyAsChannel()
                val buffer = ByteArray(8192)
                var bytes = 0L
                onProgress(0, total)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = channel.readAvailable(buffer)
                    if (count < 0) break
                    if (count == 0) continue
                    bytes += count
                    require(maxBytes == null || bytes <= maxBytes) { "Media exceeds preview limit" }
                    digest.update(buffer, 0, count)
                    output.write(buffer, 0, count)
                    onProgress(bytes, total)
                }
                require(total == null || bytes == total) { "Incomplete media response" }
                require(digest.digest().joinToString("") { "%02x".format(it) } == hash) { "Media checksum mismatch" }
                onProgress(bytes, total ?: bytes)
            }
        }
    }
}
