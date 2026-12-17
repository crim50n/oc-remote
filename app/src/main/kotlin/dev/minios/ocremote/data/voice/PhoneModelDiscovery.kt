package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.V2LimitedInputStream
import dev.minios.ocremote.data.api.V2ResponseLimits
import dev.minios.ocremote.data.api.readV2Response
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.io.IOException

/** One published model ID from the user's selected endpoint; not a capability entitlement. */
internal data class PhoneDiscoveredModel(val id: String, val name: String, val type: String?)

/**
 * The catalog is fetched with the user's saved BYOK key on demand. Neither an OpenCode
 * server credential nor another endpoint's key may be substituted. No stored model list.
 */
internal class PhoneModelDiscovery(
    private val json: Json,
    engineFactory: HttpClientEngineFactory<*> = OkHttp,
    network: VoiceProxyRepository? = null,
) : AutoCloseable {
    private val clients = VoiceProviderClients(engineFactory, network)

    suspend fun list(key: PhoneVoiceKey, endpoint: String = OPENAI_TEXT_ENDPOINT,
        current: () -> Boolean): List<PhoneDiscoveredModel> {
        currentCoroutineContext().ensureActive()
        if (!current()) throw CancellationException("Model catalog scope changed")
        val url = normalizedVoiceTextEndpoint(endpoint) + "/models"
        try {
            val result = clients.current().prepareGet(url) {
                header(HttpHeaders.Authorization, key.authorization())
                header(HttpHeaders.CacheControl, "no-store")
                header(HttpHeaders.Accept, "application/json")
            }.execute { response ->
                if (!response.status.isSuccess()) throw IOException("Model catalog unavailable")
                require(response.contentType()?.match(ContentType.Application.Json) == true)
                withContext(Dispatchers.IO) {
                    V2LimitedInputStream(
                        response.bodyAsChannel().toInputStream(currentCoroutineContext()[Job]), 512 * 1024L,
                    ).reader(Charsets.UTF_8).use { input ->
                        parsePhoneModelCatalogue(
                            readV2Response(json, input, "phone-model-catalog",
                                V2ResponseLimits(24_000, 512 * 1024, 24, 4096, rejectDuplicateKeys = true)))
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            if (!current()) throw CancellationException("Model catalog scope changed")
            return result
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { throw IOException("Model catalog unavailable") }
    }

    override fun close() = clients.close()
}

/** Basic GET /models describes IDs; it does not establish tool-call/Responses support. */
internal fun parsePhoneModelCatalogue(payload: JsonElement): List<PhoneDiscoveredModel> {
    val root = payload as? JsonObject ?: error("Invalid model catalogue")
    val data = root["data"] as? JsonArray ?: error("Missing model catalogue")
    require(data.size <= 1024)
    val ids = HashSet<String>()
    return data.map { raw ->
        val model = raw as? JsonObject ?: error("Invalid model entry")
        val id = (model["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: error("Missing model ID")
        require(id.matches(Regex("[A-Za-z0-9][A-Za-z0-9._:/-]{0,255}")) && ids.add(id))
        val name = (model["name"] as? JsonPrimitive)?.takeIf { it.isString }
            ?.content?.takeIf { it.length in 1..160 && it.none(Char::isISOControl) } ?: id
        val type = (model["type"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            ?.takeIf { it.length <= 32 }
        PhoneDiscoveredModel(id, name, type)
    }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
}


/** Capability family gate, not a catalog. The actual IDs must come from GET /models. */
internal fun supportedRealtimePhoneModel(model: String): Boolean =
    model.length <= 256 && model.matches(Regex("gpt-realtime(?:-[A-Za-z0-9][A-Za-z0-9._-]*)?"))

/** Live revisions are explicit protocol choices, not an inferred model-name family. */
internal const val DEFAULT_PHONE_LIVE_MODEL = "gpt-live-1.1"
private val phoneLiveModelIds = listOf(DEFAULT_PHONE_LIVE_MODEL, "gpt-live-1")

internal fun supportedLivePhoneModel(model: String): Boolean =
    model in phoneLiveModelIds

/**
 * The native Live route supports these exact, documented IDs. A key can create a session
 * without having model-list permissions. Availability here is route support, not key access;
 * the first user-authorized create checks whether the selected credential can use the model.
 */
internal fun phoneLiveModels(): VoiceModels = VoiceModels(
    phoneLiveModelIds.map {
        VoiceModel(it, "openai", listOf("webrtc"), true, VoiceCatalogOrigin.IMPLEMENTED_PHONE_ROUTE)
    },
    default = DEFAULT_PHONE_LIVE_MODEL,
)

internal fun supportedPhoneVoiceModel(model: String): Boolean =
    supportedLivePhoneModel(model) || supportedRealtimePhoneModel(model)
