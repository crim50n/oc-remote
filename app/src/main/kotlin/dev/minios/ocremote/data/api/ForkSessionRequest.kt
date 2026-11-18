package dev.minios.ocremote.data.api

import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.Message
import dev.minios.ocremote.domain.model.MessageWithParts
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpRedirect
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.*
import io.ktor.http.content.OutgoingContent
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.util.concurrent.atomic.AtomicBoolean

/** No mutation was dispatched: safe to explicitly retry this source check. */
internal class ForkSourceCheckException(cause: Exception) : Exception("Fork source could not be verified", cause)

/** Ktor OkHttp maps ReadChannelContent to an isOneShot request body. Never replay a fork POST. */
internal class ForkRequestBody(value: JsonObject) : OutgoingContent.ReadChannelContent() {
    private val bytes = value.toString().toByteArray(Charsets.UTF_8)
    private val consumed = AtomicBoolean(false)
    override val contentType = ContentType.Application.Json
    override val contentLength = bytes.size.toLong()
    override fun readFrom(): ByteReadChannel {
        check(consumed.compareAndSet(false, true)) { "Fork request cannot be replayed" }
        return ByteReadChannel(bytes)
    }
}

internal suspend fun forkSessionRequest(
    client: HttpClient,
    json: Json,
    conn: ServerConnection,
    sessionId: String,
    messageId: String?,
    v2: Boolean,
    directory: String? = null,
    workspaceId: String? = null,
    current: () -> Boolean = { true },
): Session {
    val path = "${if (v2) "/api" else ""}/session/${sessionId.encodeURLPathPart()}/fork"
    // V1 silently copies ALL history for an unknown messageID (session.ts:704-706). Confirm
    // the boundary still belongs to this session. V1 has no atomic conditional fork contract;
    // a deletion between this read and POST remains a server-side race.
    if (!v2 && messageId != null) {
        try {
            client.prepareGet("${conn.baseUrl}/session/${sessionId.encodeURLPathPart()}/message/${messageId.encodeURLPathPart()}") {
                if (!current()) throw CancellationException("Fork context changed before source check")
                conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
                directoryHeader(directory)
                directory?.let { parameter("directory", it) }
                workspaceId?.let { parameter("workspace", it) }
            }.execute { response ->
                requireOpenCodeResponse(response, json)
                withContext(Dispatchers.IO) {
                    V2LimitedInputStream(response.bodyAsChannel().toInputStream(), 32L * 1024 * 1024)
                        .reader(Charsets.UTF_8).use { input ->
                            val source = json.decodeFromJsonElement<MessageWithParts>(readV2Response(json, input, "/fork-source"))
                            check(source.info is Message.User && source.info.role == "user" &&
                                source.info.id == messageId && source.info.sessionId == sessionId)
                        }
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { throw ForkSourceCheckException(e) }
    }
    // Override the app's POST redirect policy for this one non-idempotent operation. The child
    // shares the engine, but owns only its client job; closing it does not close the injected client.
    return client.config { install(HttpRedirect) { checkHttpMethod = true } }.use { forkClient ->
        forkClient.preparePost("${conn.baseUrl}$path") {
            if (!current()) throw CancellationException("Fork context changed before dispatch")
            conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
            // V2 resolves location by session ID. V1 creates in the request's instance context.
            if (!v2) {
                directoryHeader(directory)
                directory?.let { parameter("directory", it) }
                workspaceId?.let { parameter("workspace", it) }
            }
            setBody(ForkRequestBody(buildJsonObject { messageId?.let { put(if (v2) "before" else "messageID", it) } }))
        }.execute { response ->
            requireOpenCodeResponse(response, json)
            withContext(Dispatchers.IO) {
                V2LimitedInputStream(response.bodyAsChannel().toInputStream(), 8L * 1024 * 1024)
                    .reader(Charsets.UTF_8).use { input ->
                        val value = readV2Response(json, input, path).jsonObject
                        val session = if (v2) V2Protocol.session(json, value.getValue("data").jsonObject)
                            else json.decodeFromJsonElement<Session>(value)
                        check(session.id.isNotBlank()) { "Missing fork session ID" }
                        session
                    }
            }
        }
    }
}
