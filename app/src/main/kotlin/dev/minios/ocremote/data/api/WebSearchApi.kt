package dev.minios.ocremote.data.api

import dev.minios.ocremote.domain.model.WebSearchInput
import dev.minios.ocremote.domain.model.WebSearchProvider
import dev.minios.ocremote.domain.model.WebSearchResponse
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpStatement
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.io.InputStreamReader
import java.io.Reader
import java.nio.charset.CodingErrorAction

/** Native V2 2.2.5 websearch. No V1 substitute, cache, session mutation or external-URL fetching. */
class WebSearchApi(private val client: HttpClient, private val json: Json) {
    suspend fun providers(
        conn: ServerConnection,
        directory: String?,
        isCurrent: () -> Boolean = { true },
    ): List<WebSearchProvider> {
        requireV2(conn, isCurrent)
        return read(client.prepareGet("${conn.baseUrl}/api/websearch/provider") {
            conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
            directoryHeader(scopedDirectory(directory))
        }, ::readWebSearchProviders)
    }

    suspend fun search(
        conn: ServerConnection,
        directory: String?,
        input: WebSearchInput,
        isCurrent: () -> Boolean = { true },
    ): WebSearchResponse {
        require(input.query.isNotBlank() && input.query.length <= MAX_QUERY_CHARS)
        require(input.providerId == null || input.providerId.isNotBlank() && input.providerId.length <= 1024)
        requireV2(conn, isCurrent)
        return read(client.preparePost("${conn.baseUrl}/api/websearch") {
            conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
            directoryHeader(scopedDirectory(directory))
            contentType(ContentType.Application.Json)
            // Omit providerID entirely for the configured default, independent of Json.encodeDefaults.
            setBody(buildJsonObject {
                put("query", input.query)
                input.providerId?.let { put("providerID", it) }
            })
        }, ::readWebSearchResponse)
    }

    private suspend fun requireV2(conn: ServerConnection, isCurrent: () -> Boolean) {
        if (!isCurrent()) throw CancellationException("Web search context changed")
        if (ServerProtocolRegistry.resolve(client, json, conn) != ServerProtocol.V2) {
            throw UnsupportedOperationException("Native web search requires V2")
        }
        // Protocol negotiation can suspend. Never send an obsolete query after it returns.
        if (!isCurrent()) throw CancellationException("Web search context changed")
    }

    private fun scopedDirectory(value: String?): String? {
        require(value == null || value.length <= MAX_DIRECTORY_CHARS)
        return value?.trim()?.ifEmpty { null }
    }

    private suspend fun <T> read(statement: HttpStatement, decode: (Reader) -> T): T = statement.execute { response ->
        requireOpenCodeResponse(response, json)
        withContext(Dispatchers.IO) {
            try {
                if ((response.headers[HttpHeaders.ContentLength]?.toLongOrNull() ?: 0L) > MAX_RESPONSE_BYTES) {
                    throw V2ResponseLimitException()
                }
                val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                InputStreamReader(V2LimitedInputStream(response.bodyAsChannel().toInputStream(), MAX_RESPONSE_BYTES), decoder)
                    .use(decode)
            } catch (e: CancellationException) { throw e }
            catch (e: V2ResponseLimitException) { throw e }
            // Detach the original parser error, including its causes/suppressed exceptions: diagnostics
            // can contain server text/URLs or query values. Coroutine stacktrace recovery may later
            // attach safe copies of this sanitized IOException as causes.
            catch (_: Exception) { throw IOException("Invalid or oversized web search response") }
        }
    }

    companion object {
        const val MAX_QUERY_CHARS = 16_384
        const val MAX_DIRECTORY_CHARS = 4096
        internal const val MAX_RESPONSE_BYTES = 8L * 1024 * 1024
    }
}
