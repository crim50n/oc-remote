package dev.minios.ocremote.data.api

import io.ktor.client.HttpClient
import io.ktor.client.plugins.ResponseException
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.*
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.net.ProtocolException

internal fun HttpRequestBuilder.legacyPtyScope(directory: String?, workspaceId: String?) {
    // V1 accepts x-opencode-directory when the query field is absent. Use the same source
    // for REST and upgrade: URLSearchParams decodes the query before V1 also decodes the
    // selected directory, which could resolve literal percent escapes differently.
    directory?.let {
        val value = if (it != it.trim() || it.any(Char::isISOControl)) it.encodeURLParameter()
        else directoryHeaderValue(it)
        header("x-opencode-directory", value)
    }
    workspaceId?.let { parameter("workspace", it) }
}

internal suspend fun legacyPtyTicket(client: HttpClient, json: Json, conn: ServerConnection, ptyId: String,
    directory: String?, workspaceId: String?,
): String? = client.preparePost("${conn.baseUrl}/pty/${ptyId.encodeURLPathPart()}/connect-token") {
    conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
    header("x-opencode-ticket", "1")
    legacyPtyScope(directory, workspaceId)
}.execute { response ->
    if (response.status.value in setOf(404, 405)) return@execute null
    if (response.status.value == 401) throw ServerAuthenticationException(401)
    if (!response.status.isSuccess()) throw OpenCodeHttpException(response.status.value)
    withContext(Dispatchers.IO) {
        V2LimitedInputStream(response.bodyAsChannel().toInputStream(), 65_536).reader(Charsets.UTF_8).use { input ->
            val value = readV2Response(json, input, "/pty-ticket").jsonObject
            (value["ticket"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.also {
                require(it.isNotBlank() && it.length <= 4096) { "Invalid PTY ticket" }
            } ?: error("Missing PTY ticket")
        }
    }
}

internal suspend fun isLegacyPtyMissing(client: HttpClient, conn: ServerConnection, ptyId: String,
    directory: String?, workspaceId: String?,
): Boolean = try {
    client.prepareGet("${conn.baseUrl}/pty/${ptyId.encodeURLPathPart()}") {
        conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
        legacyPtyScope(directory, workspaceId)
    }.execute { response -> response.status == HttpStatusCode.NotFound }
} catch (e: CancellationException) {
    throw e
} catch (e: ResponseException) {
    e.response.status == HttpStatusCode.NotFound
} catch (_: Exception) {
    // A failed probe can't establish that the scoped PTY is gone.
    false
}

private val okHttpUpgradeStatus = Regex("""^Expected HTTP 101 response but was '([1-5][0-9]{2}) """)

internal fun legacyPtyHandshakeStatus(error: Exception): Int? {
    if (error is ResponseException) return error.response.status.value
    if (error !is ProtocolException) return null
    // Ktor 2.3.11's OkHttp engine drops the onFailure response. Match only OkHttp's known
    // upgrade errors and keep the numeric status; never retain the reason phrase or headers.
    val message = error.message ?: return null
    return when {
        message.startsWith("Expected 'Connection' header value 'Upgrade' but was '") ||
            message.startsWith("Expected 'Upgrade' header value 'websocket' but was '") ||
            message.startsWith("Expected 'Sec-WebSocket-Accept' header value '") ||
            message == "Web Socket exchange missing: bad interceptor?" -> 101
        else -> okHttpUpgradeStatus.find(message)?.groupValues?.get(1)?.toInt()
    }
}
