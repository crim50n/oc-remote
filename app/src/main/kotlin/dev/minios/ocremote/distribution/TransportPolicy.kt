package dev.minios.ocremote.distribution

import dev.minios.ocremote.BuildConfig
import io.ktor.client.HttpClientConfig
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.client.plugins.api.SendingRequest
import okhttp3.OkHttpClient

/** Runs before the engine even for fixture engines; the OkHttp boundary also checks every redirect. */
val DistributionTransport = createClientPlugin("DistributionTransport") {
    onRequest { request, _ -> DistributionPolicy.requireTransport(request.url.buildString()) }
    on(SendingRequest) { request, _ -> DistributionPolicy.requireTransport(request.url.buildString()) }
}

fun HttpClientConfig<*>.distributionTransport() {
    if (BuildConfig.IS_PLAY) install(DistributionTransport)
}

fun OkHttpClient.Builder.distributionTransport(): OkHttpClient.Builder = apply {
    if (BuildConfig.IS_PLAY) {
        addInterceptor { chain ->
            if (!DistributionPolicy.allowsTransport(chain.request().url.toString())) {
                throw java.io.IOException("HTTPS is required except for loopback connections")
            }
            chain.proceed(chain.request())
        }
        addNetworkInterceptor { chain ->
            if (!DistributionPolicy.allowsTransport(chain.request().url.toString())) {
                throw java.io.IOException("HTTPS is required except for loopback connections")
            }
            chain.proceed(chain.request())
        }
    }
}
