package dev.minios.ocremote.data.api

import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.SessionShareResult
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.*
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.*
import io.ktor.http.content.OutgoingContent
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.coroutineContext

/** Empty wire payload, but one-shot for the production OkHttp transport's connection retry policy. */
internal class SessionShareRequestBody : OutgoingContent.ReadChannelContent() {
    private val consumed = AtomicBoolean(false)
    override val contentLength = 0L
    override fun readFrom(): ByteReadChannel {
        check(consumed.compareAndSet(false, true)) { "Session share request cannot be replayed" }
        return ByteReadChannel(ByteArray(0))
    }
}

/**
 * Fresh plugin pipeline borrowing the engine explicitly, never client.config(): Ktor 2.3.11
 * copies manageEngine through config(), so closing that copy can close the singleton's engine.
 * HttpClient(existingEngine) is non-owning; only this request client's job is closed. No redirect
 * plugin is inherited from NetworkModule. The one-shot body also prevents OkHttp transport replay.
 */
private fun sessionShareClient(shared: HttpClient) = HttpClient(shared.engine) {
    followRedirects = false
    install(HttpTimeout) {
        requestTimeoutMillis = 120_000
        connectTimeoutMillis = 15_000
        socketTimeoutMillis = 120_000
    }
}

internal fun requirePublicShareUrl(value: String): String {
    require(value.isNotBlank() && value.length <= 8192 && value.none { it.isWhitespace() || it.isISOControl() }) {
        "Invalid public share URL"
    }
    val uri = try { URI(value) } catch (_: Exception) { throw IllegalArgumentException("Invalid public share URL") }
    require(uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank() && uri.rawUserInfo == null) {
        "Invalid public share URL"
    }
    return value
}

internal class SessionUnshareNotConfirmedException : IllegalStateException(
    "Unshare was not confirmed: the server still returns a public link; the session may remain shared",
)

private suspend fun readSessionShareResponse(response: HttpResponse, json: Json): JsonObject {
    requireOpenCodeResponse(response, json)
    return withContext(Dispatchers.IO) {
        V2LimitedInputStream(response.bodyAsChannel().toInputStream(), 1024L * 1024)
            .reader(Charsets.UTF_8).use { input ->
                // Deliberately full-value parsing: the V2 session projection has no V1 share field.
                readV2Response(json, input, "/session-share", V2ResponseLimits(
                    maxNodes = 16_384, maxRetainedChars = 1024 * 1024, maxDepth = 32,
                    maxLiteralChars = 65_536, rejectDuplicateKeys = true,
                )) as? JsonObject ?: error("Invalid session share response")
            }
    }
}

private fun decodeSessionShareSession(json: Json, value: JsonObject, sessionId: String, workspaceId: String?): Session {
    require((value["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content == sessionId &&
        (value["directory"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.isNotBlank() == true) {
        "Invalid shared session identity"
    }
    val time = value["time"] as? JsonObject ?: error("Missing shared session time")
    require(listOf("created", "updated").all { field ->
        (time[field] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.let { it >= 0 } == true
    }) { "Invalid shared session time" }
    value["share"]?.takeUnless { it == JsonNull }?.let { share ->
        require(((share as? JsonObject)?.get("url") as? JsonPrimitive)?.isString == true) {
            "Invalid shared session URL field"
        }
    }
    val session = try { json.decodeFromJsonElement<Session>(value) }
    catch (_: SerializationException) { throw IllegalArgumentException("Invalid session share snapshot") }
    require(workspaceId == null || session.workspaceId == workspaceId) { "Unexpected shared workspace" }
    // V1 Share.url is a required String (including ""); fromRow treats an empty stored URL as absent.
    // Decode first so an empty object, null/missing URL, or wrong type cannot acquire a default URL.
    return if (session.share?.url == "") session.copy(share = null) else session
}

/**
 * Pinned V1 1.19.5 declares raw Session.Info for both methods (sharing itself now fails upstream).
 * A strict URL-only POST variant handles the diagnostic's possible non-Session response without
 * inventing id/time or assuming a data envelope. Only a DELETE snapshot still containing a real link
 * gets one scoped, bounded GET for confirmation; neither mutation is replayed.
 * V2 2.2.5 has neither endpoint and must be rejected by the facade before reaching this adapter.
 */
internal suspend fun sessionShareRequest(
    client: HttpClient,
    json: Json,
    conn: ServerConnection,
    sessionId: String,
    unshare: Boolean,
    directory: String? = null,
    workspaceId: String? = null,
    current: () -> Boolean = { true },
): SessionShareResult {
    require(sessionId.isNotBlank() && sessionId.none(Char::isISOControl)) { "Invalid session ID" }
    val sessionPath = "/session/${sessionId.encodeURLPathPart()}"
    fun HttpRequestBuilder.shareScope() {
        if (!current()) throw CancellationException("Session share context changed before dispatch")
        conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
        directoryHeader(directory)
        directory?.let { parameter("directory", it) }
        workspaceId?.let { parameter("workspace", it) }
    }
    suspend fun checkCurrent() {
        coroutineContext.ensureActive()
        if (!current()) throw CancellationException("Session share context changed after response")
    }
    return sessionShareClient(client).use { mutationClient ->
        checkCurrent()
        val value = mutationClient.prepareRequest("${conn.baseUrl}$sessionPath/share") {
            shareScope()
            method = if (unshare) HttpMethod.Delete else HttpMethod.Post
            setBody(SessionShareRequestBody())
        }.execute { readSessionShareResponse(it, json) }
        checkCurrent()
        if (!unshare && value.keys == setOf("url")) {
            val url = (value["url"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: error("Missing public share URL")
            return@use SessionShareResult.Published(requirePublicShareUrl(url))
        }
        val session = withContext(Dispatchers.IO) { decodeSessionShareSession(json, value, sessionId, workspaceId) }
        checkCurrent()
        if (!unshare) return@use SessionShareResult.Published(requirePublicShareUrl(
            session.share?.url ?: error("Missing public share URL")), session)
        if (session.share == null) return@use SessionShareResult.Unpublished(session)
        requirePublicShareUrl(session.share.url)

        // Pinned V1 reads the DB again after setShare; its projector's undefined share_url can leave
        // the old link stored. Do not erase that evidence. One GET also tolerates a stale DELETE
        // snapshot on other builds, but a persistently nonempty link is never acknowledged as private.
        val confirmed = withTimeoutOrNull(15_000) {
            checkCurrent()
            mutationClient.prepareGet("${conn.baseUrl}$sessionPath") {
                shareScope()
                header(HttpHeaders.CacheControl, "no-cache")
            }.execute {
                val snapshot = readSessionShareResponse(it, json)
                withContext(Dispatchers.IO) { decodeSessionShareSession(json, snapshot, sessionId, workspaceId) }
            }
        } ?: error("Unshare confirmation timed out; the session may remain shared")
        checkCurrent()
        require(confirmed.directory == session.directory && confirmed.workspaceId == session.workspaceId &&
            confirmed.projectId == session.projectId && confirmed.time.created == session.time.created &&
            confirmed.time.updated >= session.time.updated) { "Unshare confirmation has a different or older session context" }
        if (confirmed.share != null) throw SessionUnshareNotConfirmedException()
        SessionShareResult.Unpublished(confirmed)
    }
}
