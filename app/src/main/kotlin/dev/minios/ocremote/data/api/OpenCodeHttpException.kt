package dev.minios.ocremote.data.api

import dev.minios.ocremote.logging.AppLogger as Log
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.isSuccess
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

class OpenCodeHttpException(val statusCode: Int, val kind: String? = null) : RuntimeException("OpenCode request failed (HTTP $statusCode)")

/** Classify bounded error metadata without exposing response text or credential-bearing URLs. */
internal suspend fun requireOpenCodeResponse(response: HttpResponse, json: Json) {
    if (response.status.value == 401) throw ServerAuthenticationException(401)
    if (response.status.isSuccess()) return
    val kind = try {
        withContext(Dispatchers.IO) {
            V2LimitedInputStream(response.bodyAsChannel().toInputStream(), 65_536).reader(Charsets.UTF_8).use { input ->
                val value = readV2Response(json, input, "/error", V2ResponseLimits(maxNodes = 2048,
                    maxRetainedChars = 65_536, maxLiteralChars = 16_384)) as? JsonObject
                ((value?.get("kind") ?: value?.get("type") ?: value?.get("_tag")) as? JsonPrimitive)?.contentOrNull
            }
        }
    } catch (e: CancellationException) { throw e }
    catch (e: Exception) { Log.d("OpenCodeApi", "HTTP error classification unavailable: ${e.javaClass.simpleName}"); null }
    throw OpenCodeHttpException(response.status.value, kind)
}
