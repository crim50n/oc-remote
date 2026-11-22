package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerAuthenticationException
import dev.minios.ocremote.data.api.ServerProtocol
import dev.minios.ocremote.data.api.ServerProtocolRegistry
import dev.minios.ocremote.data.api.V2LimitedInputStream
import dev.minios.ocremote.data.api.V2ResponseLimits
import dev.minios.ocremote.data.api.readV2Response
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.*
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@Serializable
data class VoiceModel(
    val model: String,
    val provider: String,
    val transports: List<String>,
    /** Broker readiness/local route support, NOT proof of account entitlement or runtime success. */
    val available: Boolean,
    val catalogOrigin: VoiceCatalogOrigin = VoiceCatalogOrigin.BROKER,
)
@Serializable
enum class VoiceCatalogOrigin { BROKER, IMPLEMENTED_PHONE_ROUTE }
@Serializable
data class VoiceModels(val models: List<VoiceModel>, val default: String? = null)

/** Deliberately not a data class: neither token nor SDP belongs in diagnostics/state/persistence. */
class VoiceTicket internal constructor(
    val type: String,
    val sdp: String? = null,
    val url: String? = null,
    val token: String? = null,
    val expiresAt: Long? = null,
    private val release: (suspend () -> Unit)? = null,
    private val providerClosed: (() -> Unit)? = null,
    internal val liveReceipt: VoiceLiveSessionReceipt? = null,
) {
    private val releaseLock = Mutex()
    private var released = false
    internal fun confirmProviderClosed() { providerClosed?.invoke() }
    // Every closer waits for the same bounded release before its owner may erase the key.
    // A cancelled owner must not skip cleanup or race another closer's in-flight hangup.
    suspend fun close() = withContext(NonCancellable) {
        releaseLock.withLock {
            if (!released) { released = true; release?.invoke() }
        }
    }
    override fun toString() = "VoiceTicket(redacted)"
}

class VoiceFailure internal constructor(
    val reason: Reason,
    internal val diagnostic: VoiceDiagnostic,
) : IOException("Voice operation failed: ${reason.name}") {
    constructor(reason: Reason) : this(reason, VoiceDiagnostic())
    enum class Reason {
        UNSUPPORTED, AUTH, UNAVAILABLE, CONNECTION, PROTOCOL, MICROPHONE, AUDIO_FOCUS, SECURE_TRANSPORT,
        MODEL_ACCESS_DENIED,
        BACKGROUND_UNAVAILABLE, NOTIFICATIONS_REQUIRED,
    }
}

internal suspend fun <T : Any> voiceTimeout(milliseconds: Long, block: suspend CoroutineScope.() -> T): T =
    withTimeoutOrNull(milliseconds, block) ?: throw VoiceFailure(VoiceFailure.Reason.CONNECTION,
        VoiceDiagnostic(stage = kotlinx.coroutines.currentCoroutineContext()[VoiceTrace]?.stage, fault = VoiceFault.TIMEOUT))

/** Base/global configuration, never a chat session or directory/workspace-scoped request. */
class VoiceApi internal constructor(
    private val json: Json,
    engineFactory: HttpClientEngineFactory<*> = OkHttp,
) : AutoCloseable {
    private val broker = voiceBrokerClient(engineFactory)

    suspend fun models(conn: ServerConnection, current: () -> Boolean): VoiceModels {
        val data = call(conn, "models", null, current)
        return try {
            json.decodeFromJsonElement<VoiceModels>(data).also { catalog ->
                require(catalog.models.size <= 64)
                require(catalog.models.map { it.model }.distinct().size == catalog.models.size)
                require(catalog.models.all { it.model.length in 1..256 && it.provider.length in 1..256 &&
                    it.transports.size <= 8 && it.transports.all { transport -> transport.length <= 32 } })
            }
        } catch (e: Exception) { throw voiceFailure(e, VoiceStage.RESPONSE_PARSE, VoiceFailure.Reason.PROTOCOL) }
    }

    suspend fun session(
        conn: ServerConnection,
        model: String,
        session: JsonObject,
        transport: String,
        sdp: String? = null,
        current: () -> Boolean,
    ): VoiceTicket {
        require(model.length in 1..256 && transport in listOf("webrtc", "websocket"))
        require(sdp == null || sdp.length in 1..128_000)
        val data = call(conn, "session", buildJsonObject {
            put("model", model)
            put("session", session) // Provider configuration object, NOT OpenCode sessionID.
            putJsonObject("transport") {
                put("type", transport)
                if (transport == "webrtc") { put("sdp", requireNotNull(sdp)); put("dcid", 4) }
            }
        }, current)
        return try {
            val value = data.getValue("transport").jsonObject
            require(value.getValue("type").jsonPrimitive.content == transport)
            if (transport == "webrtc") VoiceTicket(transport, sdp = value.getValue("sdp").jsonPrimitive.content.also {
                require(it.length in 1..128_000)
            }) else VoiceTicket(transport,
                url = value.getValue("url").jsonPrimitive.content.also { require(it.length <= 4096) },
                token = value.getValue("token").jsonPrimitive.content.also { require(it.length in 1..16_384) },
                expiresAt = value.getValue("expiresAt").jsonPrimitive.long)
        } catch (e: Exception) { throw voiceFailure(e, VoiceStage.RESPONSE_PARSE, VoiceFailure.Reason.PROTOCOL) }
    }

    private suspend fun call(conn: ServerConnection, action: String, body: JsonObject?, current: () -> Boolean): JsonObject {
        if (!current()) throw CancellationException("Voice configuration changed")
        var stage = if (action == "models") VoiceStage.CATALOG else VoiceStage.BROKER_SESSION
        try {
            if (!VoiceServerTransport.allows(conn.baseUrl))
                throw VoiceFailure(VoiceFailure.Reason.SECURE_TRANSPORT)
            if (voiceStage(VoiceStage.BROKER_DISCOVERY) {
                    ServerProtocolRegistry.resolve(broker, json, conn)
                } != ServerProtocol.V2)
                throw VoiceFailure(VoiceFailure.Reason.UNSUPPORTED)
            if (!current()) throw CancellationException("Voice configuration changed")
            val statement = if (body == null) broker.prepareGet("${conn.baseUrl}/api/experimental/voice/$action") {
                conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
            } else broker.preparePost("${conn.baseUrl}/api/experimental/voice/$action") {
                conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
                contentType(ContentType.Application.Json)
                setBody(body.toString())
            }
            return voiceStage(stage) { statement.execute { response ->
                if (!response.status.isSuccess()) throw voiceHttpFailure(response, stage, json)
                val readStage = stage
                stage = VoiceStage.RESPONSE_PARSE
                voiceStage(stage) { withContext(Dispatchers.IO) {
                    V2LimitedInputStream(response.bodyAsChannel().toInputStream(), 256 * 1024L).reader(Charsets.UTF_8).use {
                        val root = readV2Response(json, voiceResponseReader(it, readStage), "voice",
                            V2ResponseLimits(4096, 256 * 1024, 24, 128_000))
                        root.jsonObject.getValue("data").jsonObject
                    }
                } }
            } }
        } catch (e: CancellationException) { throw e }
        catch (e: VoiceFailure) { throw e }
        catch (e: ServerAuthenticationException) {
            throw VoiceFailure(VoiceFailure.Reason.AUTH, voiceDiagnostic(e, VoiceStage.BROKER_DISCOVERY).copy(fault = VoiceFault.AUTH))
        }
        // HTTP/parser exceptions can include ephemeral tokens, SDP, URLs or provider bodies.
        catch (e: Exception) { throw voiceFailure(e, stage) }
    }

    override fun close() = broker.close()
}
