package dev.minios.ocremote.data.api

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.okhttp.OkHttpConfig
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.client.plugins.pluginOrNull
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import kotlinx.coroutines.*
import okhttp3.Call
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal const val OWNED_STREAM_OWNER_HEADER = "X-OC-Local-Stream-Owner"
private val OwnedStreamCalls = createClientPlugin("OwnedStreamCalls") {}
private val streamOwners = ConcurrentHashMap<String, OwnedStreamCall>()

/** Ktor 2.3.x closes the OkHttp body only after the call job completes. Its body producer can be
 * blocked in a native socket read, so cancellation must reach the native Call before that join.
 * The local ownership marker is stripped before network I/O and is never sent to the server. */
internal fun HttpClientConfig<OkHttpConfig>.ownedStreamCalls() {
    install(OwnedStreamCalls)
    engine {
        addInterceptor { chain ->
            val request = chain.request()
            val token = request.header(OWNED_STREAM_OWNER_HEADER)
            if (token == null) chain.proceed(request)
            else {
                val owner = streamOwners[token]
                if (owner == null) {
                    chain.call().cancel()
                    throw IOException("Streaming request owner retired")
                }
                owner.attach(chain.call())
                chain.proceed(request.newBuilder().removeHeader(OWNED_STREAM_OWNER_HEADER).build())
            }
        }
    }
}

internal class OwnedStreamCall(private val native: Boolean) {
    private val token = UUID.randomUUID().toString()
    private val lock = Any()
    private val calls = mutableSetOf<Call>()
    private var canceled = false

    init { if (native) streamOwners[token] = this }

    fun tag(request: HttpRequestBuilder) {
        // Fixture engines without the OkHttp interceptor never receive an internal wire marker.
        if (native) request.header(OWNED_STREAM_OWNER_HEADER, token)
    }

    fun attach(call: Call) = synchronized(lock) {
        if (canceled) call.cancel() else calls.add(call)
        Unit
    }

    fun cancel() {
        val owned = synchronized(lock) { canceled = true; calls.toList() }
        owned.forEach(Call::cancel)
    }

    suspend fun <T> consume(response: HttpResponse, block: suspend () -> T): T {
        try { return block() }
        finally {
            // Run before HttpStatement.cleanup() joins the response job, including early rejection.
            cancel()
            response.coroutineContext[Job]?.cancel(CancellationException("Streaming response released"))
        }
    }

    fun release() { try { cancel() } finally { if (native) streamOwners.remove(token, this) } }
}

internal suspend fun <T> HttpClient.withOwnedStreamCall(block: suspend (OwnedStreamCall) -> T): T {
    val owner = OwnedStreamCall(pluginOrNull(OwnedStreamCalls) != null)
    try {
        return coroutineScope {
            // This watcher only calls non-suspending Call.cancel(). Resume on the cancelling
            // thread instead of queueing behind the very IO workers blocked in socket reads.
            val closer = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() }
                finally { withContext(NonCancellable) { owner.cancel() } }
            }
            try { block(owner) }
            finally {
                closer.cancel()
                withContext(NonCancellable) { closer.join() }
            }
        }
    } finally { owner.release() }
}
