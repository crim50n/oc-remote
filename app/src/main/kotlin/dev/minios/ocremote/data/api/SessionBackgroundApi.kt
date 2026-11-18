package dev.minios.ocremote.data.api

import dev.minios.ocremote.domain.model.SessionBackgroundResult
import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.*
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

internal suspend fun backgroundV1Session(client: HttpClient, json: Json, conn: ServerConnection, sessionId: String, directory: String?): SessionBackgroundResult {
    suspend fun call(path: String, method: HttpMethod): JsonElement = client.prepareRequest("${conn.baseUrl}$path") {
        this.method = method
        conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
        directoryHeader(directory)
    }.execute { response ->
        if (response.status.value == 401) throw ServerAuthenticationException(401)
        if (!response.status.isSuccess()) throw OpenCodeHttpException(response.status.value)
        withContext(Dispatchers.IO) {
            V2LimitedInputStream(response.bodyAsChannel().toInputStream(), 65_536).reader(Charsets.UTF_8).use { readV2Response(json, it, "/background") }
        }
    }
    val capabilities = try { call("/experimental/capabilities", HttpMethod.Get).jsonObject }
    catch (e: OpenCodeHttpException) { if (e.statusCode in setOf(404, 405)) return SessionBackgroundResult.UNSUPPORTED else throw e }
    if (capabilities["backgroundSubagents"]?.jsonPrimitive?.booleanOrNull != true) return SessionBackgroundResult.UNSUPPORTED
    return if (call("/experimental/session/${sessionId.encodeURLPathPart()}/background", HttpMethod.Post).jsonPrimitive.boolean)
        SessionBackgroundResult.REQUESTED else SessionBackgroundResult.NO_ACTIVE_TASK
}
