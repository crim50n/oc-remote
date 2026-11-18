package dev.minios.ocremote.data.api

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import dev.minios.ocremote.distribution.DistributionTransport
import javax.inject.Inject

/** Each redemption owns a fresh, unauthenticated, redirect-free transport. */
open class PairingClientFactory @Inject constructor() {
    open fun create(): HttpClient = HttpClient(OkHttp) {
        install(DistributionTransport)
        followRedirects = false
        install(HttpTimeout) {
            requestTimeoutMillis = 15_000
            connectTimeoutMillis = 10_000
            socketTimeoutMillis = 15_000
        }
        engine { config { followRedirects(false); followSslRedirects(false); retryOnConnectionFailure(false) } }
    }
}
