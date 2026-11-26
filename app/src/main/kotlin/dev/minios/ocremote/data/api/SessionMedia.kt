package dev.minios.ocremote.data.api

import io.ktor.client.HttpClient
import java.io.OutputStream

/** Authenticated, content-addressed session attachments; never follows a markdown image URL. */
internal class SessionMedia(
    private val httpClient: HttpClient,
    private val messageImageCache: MessageImageCache,
    private val isV2: suspend (ServerConnection) -> Boolean,
) {
    suspend fun download(
        conn: ServerConnection, uri: String, output: OutputStream,
        maxBytes: Long? = null, onProgress: (Long, Long?) -> Unit,
    ) {
        check(isV2(conn)) { "Media references require OpenCode V2" }
        downloadV2Media(httpClient, conn, uri, output, maxBytes, onProgress)
    }

    suspend fun image(conn: ServerConnection, uri: String, allowNetwork: Boolean = true): String =
        messageImageCache.cacheMedia(uri) { output ->
            check(allowNetwork) { "Server is disconnected" }
            download(conn, uri, output, maxBytes = 32L * 1024 * 1024, onProgress = { _, _ -> })
        }
}
