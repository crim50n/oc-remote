package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.V2LimitedInputStream
import dev.minios.ocremote.data.api.V2ResponseLimits
import dev.minios.ocremote.data.api.readV2Response
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.header
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.utils.io.jvm.javaio.toInputStream
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Phone-owned OpenAI key -> direct Live session or short-lived Realtime credential -> media ticket.
 * Fresh isolated no-redirect/no-auth-plugin client; no configured OpenCode URL or credentials accepted.
 *
 * Contract checked against official docs (2026-11-14), not inferred from APK URL strings:
 * developers.openai.com/api/reference/resources/realtime/subresources/client_secrets/methods/create
 * developers.openai.com/api/reference/resources/realtime/subresources/calls/methods/create
 * developers.openai.com/api/docs/guides/realtime-webrtc (ephemeral token, application/sdp variant)
 * developers.openai.com/api/docs/guides/realtime-websocket (ephemeral credentials supported)
 *
 * Unlike a hosted application's backend key, this is the user's explicitly supplied BYOK secret.
 * It goes only to OpenAI HTTPS APIs: Live creation/hangup or Realtime client_secrets.
 * Never put it in a broker request, URL, media socket or diagnostic record.
 */
class OpenAiPhoneVoiceApi internal constructor(
    private val json: Json,
    engineFactory: HttpClientEngineFactory<*> = OkHttp,
    private val now: () -> Long = System::currentTimeMillis,
    private val reportLiveCleanup: (VoiceLiveCleanupResult) -> Unit = { result ->
        when (result.outcome) {
            VoiceLiveCleanupOutcome.SESSION_CLOSED -> dev.minios.ocremote.logging.AppLogger.i("Voice",
                "Direct Live session closure confirmed " + result.fields())
            VoiceLiveCleanupOutcome.HANGUP_ACCEPTED, VoiceLiveCleanupOutcome.ALREADY_ABSENT ->
                dev.minios.ocremote.logging.AppLogger.i("Voice",
                    "Direct Live hangup acknowledged; finalization unconfirmed " + result.fields())
            VoiceLiveCleanupOutcome.UNCONFIRMED -> dev.minios.ocremote.logging.AppLogger.e("Voice",
                "Direct Live session closure unconfirmed " + result.fields())
        }
    },
    network: VoiceProxyRepository? = null,
) : AutoCloseable {
    internal constructor(json: Json, engineFactory: HttpClientEngineFactory<*>, now: () -> Long) :
        this(json, engineFactory, now, network = null)

    private val clients = VoiceProviderClients(engineFactory, network)
    private val liveClientLock = Any()
    private var liveOwners = 0
    private var closing = false

    /** Owner disposal cannot tear down the HTTP pool before its captured Live cleanup finishes. */
    private fun retainLiveClient(): () -> Unit {
        synchronized(liveClientLock) { check(!closing); liveOwners++ }
        val released = AtomicBoolean()
        return {
            if (released.compareAndSet(false, true)) synchronized(liveClientLock) {
                liveOwners--
                if (closing && liveOwners == 0) clients.close()
            }
        }
    }

    suspend fun session(
        key: PhoneVoiceKey,
        model: String,
        session: JsonObject,
        transport: String,
        sdp: String? = null,
        current: () -> Boolean,
    ): VoiceTicket {
        var stage = VoiceStage.CREDENTIAL
        try {
            synchronized(liveClientLock) { check(!closing) }
            if (supportedLivePhoneModel(model)) return liveSession(key, model, session, transport, sdp, current)
            if (!supportedRealtimePhoneModel(model) || transport !in setOf("webrtc", "websocket"))
                throw VoiceFailure(VoiceFailure.Reason.UNSUPPORTED)
            require(session["type"] == JsonPrimitive("realtime"))
            require(session["model"] == null || session["model"] == JsonPrimitive(model))
            require(session.toString().length <= 64 * 1024)
            require(if (transport == "webrtc") validSdp(sdp) else sdp == null)
            checkCurrent(current)
            val boundSession = if (transport == "webrtc") voiceRealtimeRtcSession(session) else session
            val config = JsonObject(boundSession + ("model" to JsonPrimitive(model)))
            val body = buildJsonObject {
                putJsonObject("expires_after") { put("anchor", "created_at"); put("seconds", TOKEN_SECONDS) }
                put("session", config)
            }
            stage = VoiceStage.PHONE_TOKEN
            val credential = voiceStage(stage) { clients.current().preparePost(CLIENT_SECRETS) {
                header(HttpHeaders.Authorization, key.authorization())
                header(HttpHeaders.CacheControl, "no-store")
                contentType(ContentType.Application.Json)
                setBody(body.toString())
            }.execute { response ->
                rejectFailure(response, stage)
                try {
                    require(response.contentType()?.match(ContentType.Application.Json) == true)
                    withContext(Dispatchers.IO) {
                        V2LimitedInputStream(response.bodyAsChannel().toInputStream(), 256 * 1024L)
                            .reader(Charsets.UTF_8).use { input ->
                                val root = readV2Response(json, voiceResponseReader(input, VoiceStage.PHONE_TOKEN), "voice",
                                    V2ResponseLimits(4096, 256 * 1024, 24, 128_000, rejectDuplicateKeys = true)).jsonObject
                                parseCredential(root, model)
                            }
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: VoiceFailure) { throw e }
                catch (e: Exception) {
                    response.coroutineContext[Job]?.cancel()
                    throw voiceFailure(e, VoiceStage.RESPONSE_PARSE, VoiceFailure.Reason.PROTOCOL)
                }
            } }
            checkCurrent(current)
            credential.requireUsable(now() / 1000)
            if (transport == "websocket") {
                val url = "https://api.openai.com/v1/realtime".toHttpUrl().newBuilder()
                    .addQueryParameter("model", model).build().toString().replaceFirst("https://", "wss://")
                return VoiceTicket("websocket", url = url, token = credential.value, expiresAt = credential.expiresAt)
            }
            // Session config is bound to the ephemeral credential; no multipart/long-lived key here.
            stage = VoiceStage.PHONE_SDP
            return voiceStage(stage) { clients.current().preparePost(CALLS) {
                header(HttpHeaders.Authorization, "Bearer ${credential.value}")
                header(HttpHeaders.CacheControl, "no-store")
                contentType(ContentType("application", "sdp"))
                setBody(requireNotNull(sdp))
            }.execute { response ->
                rejectFailure(response, stage)
                try {
                    // The GA WebRTC example consumes the answer as response.text(); it does not
                    // require the response to repeat the offer's MIME. Still reject explicit
                    // non-SDP representations before accepting a bounded, shape-checked answer.
                    val type = response.contentType()
                    require(type == null || type.match(ContentType("application", "sdp")) ||
                        type.match(ContentType.Text.Plain))
                    val answer = readPhoneVoiceSdp(response.bodyAsChannel())
                    require(validSdp(answer))
                    checkCurrent(current)
                    VoiceTicket("webrtc", sdp = answer)
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    response.coroutineContext[Job]?.cancel()
                    throw voiceFailure(e, VoiceStage.RESPONSE_PARSE, VoiceFailure.Reason.PROTOCOL)
                }
            } }
        } catch (e: CancellationException) { throw e }
        catch (e: VoiceFailure) { throw e }
        catch (e: PhoneVoiceKeyFailure) { throw voiceFailure(e, stage, VoiceFailure.Reason.AUTH) }
        // No causes: HTTP/parser/TLS exception messages may contain headers, SDP or provider bodies.
        catch (e: IOException) { throw voiceFailure(e, stage) }
        catch (e: Exception) { throw voiceFailure(e, stage, VoiceFailure.Reason.PROTOCOL) }
    }

    /** Public Live WebRTC: user-supplied BYOK belongs to this trusted native client only.
     * Official voice-webrtc guide and Live Console: JSON SDP exchange, in-band data channel,
     * no Realtime client-secret mint, no hosted Responses backend and no subscription token. */
    private suspend fun liveSession(key: PhoneVoiceKey, model: String, session: JsonObject,
        transport: String, sdp: String?, current: () -> Boolean): VoiceTicket {
        if (transport != "webrtc") throw VoiceFailure(VoiceFailure.Reason.UNSUPPORTED)
        require(validSdp(sdp) && session.toString().length <= 64 * 1024)
        require(session["model"] == null || session["model"] == JsonPrimitive(model))
        val delegation = session["delegation"] as? JsonObject
        require(delegation?.get("type") in setOf(JsonPrimitive("client"), JsonPrimitive("responses")))
        if (delegation?.get("type") == JsonPrimitive("responses")) {
            val responses = requireNotNull(delegation["responses"] as? JsonObject)
            require(responses["model"] == JsonPrimitive(VoiceLiveResponsesConfig.INTERNAL_MODEL))
            require(responses["tools"] is JsonArray && responses["instructions"] is JsonPrimitive)
        }
        require(session["type"] == null && session["tools"] == null)
        val requestedSession = voiceLiveRequestSession(model, session)
        checkCurrent(current)
        val releaseClient = retainLiveClient()
        var ticketOwnsClient = false
        var ownedId: String? = null
        try {
            val root = clients.current().preparePost(LIVE_SESSIONS) {
                header(HttpHeaders.Authorization, key.authorization())
                header(HttpHeaders.CacheControl, "no-store")
                contentType(ContentType.Application.Json)
                setBody(buildJsonObject {
                    put("session", requestedSession)
                    putJsonObject("transport") { put("type", "webrtc"); put("sdp", sdp) }
                }.toString())
            }.execute { response ->
                rejectFailure(response, VoiceStage.PHONE_SDP)
                require(response.contentType()?.match(ContentType.Application.Json) == true)
                withContext(Dispatchers.IO) {
                    V2LimitedInputStream(response.bodyAsChannel().toInputStream(currentCoroutineContext()[Job]), 256 * 1024L)
                        .reader(Charsets.UTF_8).use { input ->
                            readV2Response(json, voiceResponseReader(input, VoiceStage.PHONE_SDP), "voice",
                                V2ResponseLimits(4096, 256 * 1024, 24, 128_000, rejectDuplicateKeys = true)).jsonObject
                                .also { value ->
                                    ownedId = ((value["session"] as? JsonObject)?.get("id") as? JsonPrimitive)
                                        ?.takeIf { it.isString }?.content
                                        ?.takeIf { it.matches(Regex("[a-zA-Z0-9_-]{1,256}")) }
                                }
                        }
                }
            }
            val id = requireNotNull(ownedId)
            val resolved = root.getValue("session").jsonObject
            require(resolved["model"] == null || resolved["model"] == JsonPrimitive(model))
            resolved["delegation"]?.let {
                require((it as? JsonObject)?.get("type") == delegation?.get("type"))
            }
            val answer = root.getValue("transport").jsonObject
            require(answer["type"] == JsonPrimitive("webrtc"))
            val text = answer.getValue("sdp").jsonPrimitive.content
            require(validSdp(text))
            checkCurrent(current)
            val cleanup = liveCleanup(key, id)
            val ticket = VoiceTicket("webrtc", sdp = text,
                release = { try { reportLiveCleanup(cleanup.close()) } finally { releaseClient() } },
                providerClosed = cleanup::confirmFinalized,
                liveReceipt = VoiceLiveSessionReceipt.accepted(id, model, requestedSession, requireNotNull(sdp), text))
            ticketOwnsClient = true
            return ticket
        } catch (e: Exception) {
            ownedId?.let { reportLiveCleanup(liveCleanup(key, it).close()) }
            throw e
        } finally {
            if (!ticketOwnsClient) releaseClient()
        }
    }

    private fun liveCleanup(key: PhoneVoiceKey, id: String) = VoiceLiveCleanup {
        clients.current().preparePost("$LIVE_SESSIONS/$id/hangup") {
            header(HttpHeaders.Authorization, key.authorization())
            header(HttpHeaders.CacheControl, "no-store")
        }.execute { response ->
            when {
                response.status.isSuccess() -> VoiceLiveHangupResult.ACCEPTED
                response.status.value == 404 -> VoiceLiveHangupResult.ALREADY_ABSENT
                else -> throw voiceHttpFailure(response, VoiceStage.CLEANUP, json)
            }
        }
    }

    private fun parseCredential(root: JsonObject, model: String): Credential {
        val value = root.getValue("value").jsonPrimitive
        require(value.isString && value.content.startsWith("ek_") && value.content.length in 4..16_384)
        require(value.content.all { it in '!'..'~' })
        val expiry = root.getValue("expires_at").jsonPrimitive
        require(!expiry.isString)
        val expiresAt = expiry.long
        // Reject unexpected long-lived/legacy responses instead of silently falling back to the raw key.
        // Use receipt time, not request start: the provider may mint after a slow outbound handshake.
        require(expiresAt <= now() / 1000 + TOKEN_SECONDS + CLOCK_SKEW_SECONDS)
        val config = root.getValue("session").jsonObject
        require(config["type"] == JsonPrimitive("realtime") && config["model"] == JsonPrimitive(model))
        require(config.getValue("id").jsonPrimitive.let { it.isString && it.content.length in 1..256 })
        return Credential(value.content, expiresAt).also { it.requireUsable(now() / 1000) }
    }

    private class Credential(val value: String, val expiresAt: Long) {
        fun requireUsable(nowSeconds: Long) {
            if (expiresAt <= nowSeconds + MIN_REMAINING_SECONDS) throw VoiceFailure(VoiceFailure.Reason.AUTH)
        }
        override fun toString() = "OpenAiRealtimeCredential(redacted)"
    }

    private suspend fun checkCurrent(current: () -> Boolean) {
        currentCoroutineContext().ensureActive()
        if (!current()) throw CancellationException("Voice credential route changed")
    }

    private suspend fun rejectFailure(response: HttpResponse, stage: VoiceStage) {
        if (response.status.isSuccess()) return
        throw voiceHttpFailure(response, stage, json)
    }

    override fun close() = synchronized(liveClientLock) {
        closing = true
        if (liveOwners == 0) clients.close()
    }

    companion object {
        private const val LIVE_SESSIONS = "https://api.openai.com/v1/live/sessions"
        private const val CLIENT_SECRETS = "https://api.openai.com/v1/realtime/client_secrets"
        private const val CALLS = "https://api.openai.com/v1/realtime/calls"
        private const val TOKEN_SECONDS = 60
        private const val CLOCK_SKEW_SECONDS = 5
        private const val MIN_REMAINING_SECONDS = 5

        private fun validSdp(value: String?) = value != null && value.length in 1..128_000 &&
            value.startsWith("v=0") && value.contains("\nm=") && '\u0000' !in value
    }
}

/** Production answer-reader seam: bounded bytes, UTF-8, and cancellation of blocked native reads. */
internal suspend fun readPhoneVoiceSdp(body: ByteReadChannel): String = withContext(Dispatchers.IO) {
    V2LimitedInputStream(body.toInputStream(currentCoroutineContext()[Job]), 128_000L)
        .reader(Charsets.UTF_8).use { it.readText() }
}
