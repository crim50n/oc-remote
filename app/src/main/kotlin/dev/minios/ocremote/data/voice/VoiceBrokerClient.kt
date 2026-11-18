package dev.minios.ocremote.data.voice

import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.engine.okhttp.OkHttpConfig
import io.ktor.client.plugins.HttpTimeout
import dev.minios.ocremote.distribution.distributionTransport

/** Owns a fresh engine and a fresh plugin pipeline, never a copy of the application's client.
 * Ktor 2.3.11 client.config copies both engine ownership and explicitly installed HttpRedirect.
 * followRedirects=false alone cannot remove that inherited plugin.
 */
internal fun voiceBrokerClient(factory: HttpClientEngineFactory<*> = OkHttp, proxy: VoiceProxyConfiguration? = null): HttpClient = HttpClient(factory) {
    distributionTransport()
    install(io.ktor.client.plugins.websocket.WebSockets)
    followRedirects = false
    install(HttpTimeout) {
        requestTimeoutMillis = 120_000
        connectTimeoutMillis = 15_000
        socketTimeoutMillis = 120_000
    }
    engine {
        // Production uses its own OkHttp engine. Other factories are only used by in-process fixtures.
        (this as? OkHttpConfig)?.config {
            distributionTransport()
            proxy?.let { voiceProxy(it) }
            followRedirects(false)
            followSslRedirects(false)
            retryOnConnectionFailure(false)
        }
    }
}
