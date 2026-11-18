package dev.minios.ocremote.di

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.minios.ocremote.distribution.distributionTransport
import dev.minios.ocremote.data.api.ownedStreamCalls
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import javax.inject.Qualifier
import javax.inject.Singleton

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class TransferHttpClient

@Module
@InstallIn(SingletonComponent::class)
object TransferNetworkModule {
    /** Resume must target the captured endpoint, without transparent redirects, compression or retries. */
    @Provides
    @Singleton
    @TransferHttpClient
    fun provideTransferHttpClient(): HttpClient = HttpClient(OkHttp) {
        ownedStreamCalls()
        distributionTransport()
        followRedirects = false
        install(HttpTimeout) {
            requestTimeoutMillis = HttpTimeout.INFINITE_TIMEOUT_MS
            connectTimeoutMillis = 15_000
            socketTimeoutMillis = 120_000
        }
        engine { config {
            distributionTransport()
            followRedirects(false)
            followSslRedirects(false)
            retryOnConnectionFailure(false)
        } }
    }
}
