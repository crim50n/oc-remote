package dev.minios.ocremote.data.api

import dev.minios.ocremote.domain.model.SubagentJob
import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.*
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

/** Null means a genuinely unsupported endpoint, not an empty list or an authentication failure. */
internal suspend fun listV2SubagentJobs(
    client: HttpClient,
    json: Json,
    conn: ServerConnection,
    parentSessionId: String,
): List<SubagentJob>? = client.prepareGet("${conn.baseUrl}/api/experimental/job") {
    conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
    parameter("sessionID", parentSessionId)
    parameter("kind", "subagent")
    parameter("descendants", "true")
}.execute { response ->
    if (response.status.value in setOf(405, 501)) return@execute null
    if (response.status.value == 404) {
        val text = withContext(Dispatchers.IO) {
            V2LimitedInputStream(response.bodyAsChannel().toInputStream(), 65_536)
                .reader(Charsets.UTF_8).use { it.readText() }.trim()
        }
        // Only recognizable route absence is unsupported. Malformed/typed resource errors
        // remain errors; in particular a missing parent does not disable the endpoint.
        if (text in setOf("", "Not Found", "404 Not Found", "404 page not found")) return@execute null
        val error = try {
            readV2Response(json, text.reader(), "/error", V2ResponseLimits(
                maxNodes = 2048, maxRetainedChars = 65_536, maxLiteralChars = 16_384, maxDepth = 16,
            )) as? JsonObject
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: java.io.IOException) {
            null
        }
        val kind = ((error?.get("kind") ?: error?.get("type") ?: error?.get("_tag")) as? JsonPrimitive)?.contentOrNull
        val message = ((error?.get("message") ?: error?.get("error")) as? JsonPrimitive)?.contentOrNull
        if (kind == "RouteNotFoundError" || kind == null && error?.size == 1 && message == "Not Found") return@execute null
        throw OpenCodeHttpException(404, kind)
    }
    requireOpenCodeResponse(response, json)
    val value = withContext(Dispatchers.IO) {
        V2LimitedInputStream(response.bodyAsChannel().toInputStream(), 524_288).reader(Charsets.UTF_8).use {
            readV2Response(json, it, "/subagent-jobs", V2ResponseLimits(
                maxNodes = 16_384, maxRetainedChars = 524_288, maxLiteralChars = 16_384, maxDepth = 16,
            ))
        }
    }
    val data = (value as? JsonObject)?.get("data") as? JsonArray
        ?: throw java.io.IOException("Invalid subagent jobs response")
    require(data.size <= 512) { "Too many subagent jobs" }
    data.mapNotNull { element ->
        val job = element as? JsonObject ?: throw java.io.IOException("Invalid subagent job")
        fun text(name: String) = (job[name] as? JsonPrimitive)?.contentOrNull
        if (text("kind") != "subagent") return@mapNotNull null
        fun required(name: String) = text(name)?.takeIf(String::isNotBlank)
            ?: throw java.io.IOException("Incomplete subagent job")
        val time = job["time"] as? JsonObject ?: throw java.io.IOException("Missing subagent job time")
        SubagentJob(
            id = required("id"), parentSessionId = required("sessionID"), childSessionId = required("childSessionID"),
            agent = required("agent"), description = text("description").orEmpty(), title = text("title"),
            status = required("status"),
            started = (time["started"] as? JsonPrimitive)?.longOrNull ?: throw java.io.IOException("Missing job start"),
            completed = (time["completed"] as? JsonPrimitive)?.longOrNull,
        )
    }
}
