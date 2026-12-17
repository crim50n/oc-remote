package dev.minios.ocremote.data.push

import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.distribution.distributionTransport
import dev.minios.ocremote.domain.model.ServerConfig
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.CacheControl
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.URI
import java.nio.charset.CharacterCodingException
import java.time.DateTimeException
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

private const val MAX_REPLY_BYTES = 8_192L
private const val MAX_INFO_BYTES = 262_144L
private const val SERVER_PATH = "api/experimental/push"
private val JSON_MEDIA = "application/json".toMediaType()
private val CALLBACK_PATH = Regex("/v2/notify/[A-Za-z0-9_-]{1,1024}")
internal val PUSH_TOKEN = Regex("[A-Za-z0-9_:-]{100,512}")

@Serializable
internal class PushCallback(val url: String, val expiresAt: Long)

internal class PushOffer(val paused: Boolean, val deviceExists: Boolean)

/** A null status denotes an interrupted request, not a received HTTP denial or invalid payload. */
internal class PushHttpResult<out T>(val status: Int?, val value: T?)

internal fun pushRelayOrigin(relay: String): HttpUrl? {
    val parts = cleanPushUri(relay) ?: return null
    if (!parts.scheme.equals("https", ignoreCase = true) || parts.rawPath !in setOf("", "/")) return null
    return relay.toHttpUrlOrNull()
}

internal fun isPushCallback(callback: String, relay: HttpUrl): Boolean {
    val parts = cleanPushUri(callback) ?: return false
    if (!parts.scheme.equals("https", ignoreCase = true) || !CALLBACK_PATH.matches(parts.rawPath.orEmpty())) return false
    val url = callback.toHttpUrlOrNull() ?: return false
    return url.host == relay.host && url.port == relay.port && url.encodedPath == parts.rawPath
}

private fun cleanPushUri(text: String): URI? {
    val uri = runCatching { URI(text) }.getOrNull() ?: return null
    return uri.takeIf {
        it.host != null && it.rawUserInfo == null && it.rawQuery == null && it.rawFragment == null
    }
}

internal fun pushServerUrl(server: ServerConfig): HttpUrl? {
    val url = server.url.trimEnd('/')
    cleanPushUri(url) ?: return null
    return url.toHttpUrlOrNull()
}

internal class PushTransport(private val client: Call.Factory, private val deviceName: String) {
    constructor(deviceName: String) : this(
        OkHttpClient.Builder()
            .distributionTransport()
            .callTimeout(3, TimeUnit.SECONDS)
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .writeTimeout(3, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build(),
        deviceName,
    )

    suspend fun offer(server: ServerConfig, ref: String?): PushHttpResult<PushOffer> =
        call(serverRequest(server).get().build(), MAX_INFO_BYTES).parse { root ->
            val info = root["data"] as? JsonObject ?: return@parse null
            val settings = info["settings"] as? JsonObject ?: return@parse null
            val globallyPaused = settings.pushBoolean("paused") ?: return@parse null
            val devices = info["devices"] as? JsonArray ?: return@parse null
            val matches = if (ref == null) emptyList() else devices.filter {
                (it as? JsonObject)?.pushString("id") == ref
            }
            if (matches.size > 1) return@parse null
            val device = matches.singleOrNull() as? JsonObject
            val devicePaused = if (device == null) false else device.pushBoolean("paused") ?: return@parse null
            PushOffer(globallyPaused || devicePaused, device != null)
        }

    suspend fun mint(relay: HttpUrl, token: String, ref: String): PushHttpResult<PushCallback> {
        val body = buildJsonObject {
            put("token", token)
            put("environment", "fcm")
            put("ref", ref)
        }
        val url = relay.newBuilder().addPathSegments("v2/register").build()
        return call(request(url).post(body.requestBody()).build(), MAX_REPLY_BYTES).parse { output ->
            val callback = output.pushString("callbackURL")?.takeIf { isPushCallback(it, relay) } ?: return@parse null
            val expiresAt = output.pushString("expiresAt") ?: return@parse null
            PushCallback(callback, Instant.parse(expiresAt).toEpochMilli())
        }
    }

    suspend fun register(
        server: ServerConfig,
        ref: String,
        callback: PushCallback,
        publicKey: String,
    ): PushHttpResult<String> {
        val body = buildJsonObject {
            put("callbackURL", callback.url)
            put("expiresAt", callback.expiresAt)
            put("publicKey", publicKey)
            put("platform", "android")
            put("name", deviceName)
            put("settings", buildJsonObject { put("default", "all") })
        }
        return call(serverRequest(server, ref).put(body.requestBody()).build(), MAX_REPLY_BYTES).parse {
            (it["data"] as? JsonObject)?.pushString("publicKey")
        }
    }

    suspend fun unregister(server: ServerConfig, ref: String) {
        val status = call(serverRequest(server, ref).delete().build(), 0).status
        if (status == null || (status !in 200..299 && status != 404 && status != 410)) {
            throw IOException("Push removal rejected")
        }
    }

    private fun serverRequest(server: ServerConfig, ref: String? = null): Request.Builder {
        val base = requireNotNull(pushServerUrl(server))
        val builder = base.newBuilder().addPathSegments(SERVER_PATH)
        if (ref != null) builder.addPathSegment("device").addPathSegment(ref)
        return request(builder.build()).apply {
            val auth = ServerConnection.from(server.url, server.username, server.password).authHeader
            if (auth != null) header("Authorization", auth)
        }
    }

    private fun request(url: HttpUrl): Request.Builder = Request.Builder()
        .url(url)
        .cacheControl(CacheControl.FORCE_NETWORK)
        .header("Accept", "application/json")

    private fun JsonObject.requestBody() = toString().toRequestBody(JSON_MEDIA)

    private fun JsonObject.pushBoolean(key: String): Boolean? = when (this[key]) {
        JsonPrimitive(true) -> true
        JsonPrimitive(false) -> false
        else -> null
    }

    private class Reply(val status: Int?, val body: String?) {
        fun <T> parse(decode: (JsonObject) -> T?): PushHttpResult<T> {
            val value = if (status != 200 || body == null) null else try {
                parsePushJson(body)?.let(decode)
            } catch (_: IOException) {
                null
            } catch (_: DateTimeException) {
                null
            } catch (_: ArithmeticException) {
                null
            }
            return PushHttpResult(status, value)
        }
    }

    private suspend fun call(request: Request, maxBody: Long): Reply = suspendCancellableCoroutine { result ->
        val call = client.newCall(request)
        result.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                // A raw transport exception can carry a URL, including a callback capability.
                result.resume(Reply(null, null))
            }

            override fun onResponse(call: Call, response: Response) {
                val reply = try {
                    response.use {
                        val body = it.body
                        val text = if (maxBody > 0 && it.code == 200 && body != null) {
                            val source = body.source()
                            if (body.contentLength() > maxBody || source.request(maxBody + 1)) null
                            else pushUtf8(source.readByteArray())
                        } else null
                        Reply(it.code, text)
                    }
                } catch (_: CharacterCodingException) {
                    Reply(response.code, null)
                } catch (_: IOException) {
                    Reply(response.code.takeUnless { it == 200 && maxBody > 0 }, null)
                } catch (_: Exception) {
                    Reply(response.code, null)
                }
                result.resume(reply)
            }
        })
    }
}
