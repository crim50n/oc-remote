package dev.minios.ocremote.data.api

import io.ktor.client.HttpClient
import io.ktor.client.request.accept
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.net.URI

internal class PairingTarget(val baseUrl: String, val code: String) {
    override fun toString() = "PairingTarget(redacted)"
}

class PairingCredentials(val url: String, val password: String) {
    override fun toString() = "PairingCredentials(redacted)"
}

enum class PairingFailure { INVALID_INPUT, EXPIRED, UNAVAILABLE, NETWORK }
class PairingException(val reason: PairingFailure) : Exception(reason.name)

internal fun pairingTarget(input: String, serverUrl: String): PairingTarget {
    try {
        val value = input.trim()
        require(value.length in 1..4096)
        val code: String
        val base: URI
        if (value.contains("://")) {
            val link = URI(value)
            require(link.rawQuery == null && link.rawFragment == null && link.rawUserInfo == null)
            code = Regex("^/auth/connect/([A-Za-z0-9_-]{1,256})$").matchEntire(link.rawPath)?.groupValues?.get(1)
                ?: throw IllegalArgumentException()
            base = URI(link.scheme, null, link.host, link.port, null, null, null)
        } else {
            code = value
            base = URI(serverUrl.trim().trimEnd('/'))
        }
        require(code.matches(Regex("[A-Za-z0-9_-]{1,256}")))
        require(base.scheme in setOf("http", "https") && !base.host.isNullOrBlank())
        require(base.rawUserInfo == null && base.rawQuery == null && base.rawFragment == null)
        require(base.port == -1 || base.port in 1..65535)
        require(dev.minios.ocremote.distribution.DistributionPolicy.allowsTransport(base.toASCIIString()))
        require(!base.rawPath.orEmpty().split('/').any { it == "." || it == ".." })
        return PairingTarget(base.toASCIIString().trimEnd('/'), code)
    } catch (_: Exception) { throw PairingException(PairingFailure.INVALID_INPUT) }
}

/** Use a redirect-free, unauthenticated client: the URL path contains a single-use credential. */
internal suspend fun redeemPairing(client: HttpClient, json: Json, input: String, serverUrl: String): PairingCredentials {
    return redeemPairing(client, json, pairingTarget(input, serverUrl))
}

internal suspend fun redeemPairing(client: HttpClient, json: Json, target: PairingTarget): PairingCredentials {
    try {
        return client.prepareGet("${target.baseUrl}/auth/connect/${target.code}") {
            accept(ContentType.Application.Json)
        }.execute { response ->
            if (response.status.value == 401) throw PairingException(PairingFailure.EXPIRED)
            if (response.status.value != 200) throw PairingException(PairingFailure.UNAVAILABLE)
            val body = withContext(Dispatchers.IO) {
                response.bodyAsChannel().toInputStream().use { stream ->
                    val bytes = ByteArray(16_385)
                    var size = 0
                    while (size < bytes.size) {
                        val count = stream.read(bytes, size, bytes.size - size)
                        if (count < 0) break
                        size += count
                    }
                    if (size > 16_384) throw PairingException(PairingFailure.UNAVAILABLE)
                    bytes.decodeToString(0, size)
                }
            }
            val token = try { json.parseToJsonElement(body).jsonObject["token"]?.jsonPrimitive?.contentOrNull }
            catch (_: Exception) { null }
            if (token.isNullOrBlank() || token.length > 8192 || token.any(Char::isWhitespace)) {
                throw PairingException(PairingFailure.UNAVAILABLE)
            }
            PairingCredentials(target.baseUrl, token)
        }
    } catch (e: CancellationException) { throw e }
    catch (e: PairingException) { throw e }
    // Never attach a transport exception: it may contain the code-bearing request URL.
    catch (_: Exception) { throw PairingException(PairingFailure.NETWORK) }
}
