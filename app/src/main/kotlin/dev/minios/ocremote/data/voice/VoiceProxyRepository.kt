package dev.minios.ocremote.data.voice

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton

/** Status contains no username/password. Proxy URL is encrypted outside backups and app sync. */
data class VoiceProxyStatus(val loaded: Boolean = false, val enabled: Boolean = false,
    val endpoint: String = "", val failed: Boolean = false)

@Singleton
class VoiceProxyRepository internal constructor(private val store: PhoneVoiceKeyStore, private val json: Json) {
    @Inject constructor(@ApplicationContext context: Context, json: Json) : this(phoneProxyStore(context), json)
    private val gate = Mutex()
    private var cached: VoiceProxyConfiguration? = null
    private val _state = MutableStateFlow(VoiceProxyStatus())
    val state = _state.asStateFlow()

    suspend fun inspect() {
        try { snapshot() } catch (e: CancellationException) { throw e }
        catch (_: Exception) { _state.value = VoiceProxyStatus(loaded = true, failed = true) }
    }
    suspend fun snapshot(): VoiceProxyConfiguration = gate.withLock {
        cached ?: run {
            val config = when (val stored = store.read()) {
                PhoneVoiceKeyRead.Missing -> VoiceProxyConfiguration()
                PhoneVoiceKeyRead.Corrupt -> throw java.io.IOException("Proxy settings unavailable")
                is PhoneVoiceKeyRead.Available -> stored.key.use { key ->
                    val encoded = key.bytes()
                    val plain = try { Base64.getDecoder().decode(encoded) } finally { encoded.fill(0) }
                    try {
                        val root = subscriptionJson(json, plain.toString(Charsets.UTF_8))
                        require(root.keys == setOf("enabled", "url", "noProxy"))
                        VoiceProxyConfiguration(root.getValue("enabled").jsonPrimitive.boolean,
                            root.getValue("url").jsonPrimitive.content, root.getValue("noProxy").jsonPrimitive.content).validated()
                    } finally { plain.fill(0) }
                }
            }
            cached = config; publish(config); config
        }
    }
    suspend fun save(value: VoiceProxyConfiguration) = gate.withLock {
        val config = value.validated()
        // Once Save is admitted, finish both durable storage and the live snapshot even if
        // the editor is dismissed. A canceled UI must not leave a different route on disk.
        withContext(NonCancellable) {
            val plain = buildJsonObject { put("enabled", config.enabled); put("url", config.url); put("noProxy", config.noProxy) }
                .toString().toByteArray(Charsets.UTF_8)
            val encoded = try { Base64.getEncoder().encodeToString(plain).toCharArray() } finally { plain.fill(0) }
            try { PhoneVoiceKey.fromUserInput(encoded).use { store.save(it) } } finally { encoded.fill('\u0000') }
            cached = config
            publish(config)
        }
    }

    private fun publish(config: VoiceProxyConfiguration) {
        _state.value = VoiceProxyStatus(loaded = true, enabled = config.enabled, endpoint = config.displayEndpoint())
    }
}

/** A changed proxy gets a fresh isolated pool; stale direct connections cannot bypass the setting. */
internal class VoiceProviderClients(
    private val factory: io.ktor.client.engine.HttpClientEngineFactory<*> = io.ktor.client.engine.okhttp.OkHttp,
    private val network: VoiceProxyRepository? = null,
) : AutoCloseable {
    private var configuration: VoiceProxyConfiguration? = null
    private var active: io.ktor.client.HttpClient? = null
    private var closed = false
    suspend fun current(): io.ktor.client.HttpClient {
        val wanted = network?.snapshot() ?: VoiceProxyConfiguration()
        return synchronized(this) {
            check(!closed)
            if (active == null || configuration != wanted) {
                active?.close()
                active = voiceBrokerClient(factory, wanted)
                configuration = wanted
            }
            requireNotNull(active)
        }
    }
    @Synchronized override fun close() { closed = true; active?.close(); active = null; configuration = null }
}

internal fun subscriptionNetworkAuth(json: Json, proxy: VoiceProxyRepository): PhoneSubscriptionAuth {
    val clients = VoiceProviderClients(network = proxy)
    return PhoneSubscriptionAuth(json, clientProvider = { clients.current() })
}
