package dev.minios.ocremote.data.api

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.io.IOException
import java.io.InputStreamReader
import java.nio.charset.CodingErrorAction

internal interface GuiPluginSource {
    suspend fun catalog(conn: ServerConnection, directory: String, current: () -> Boolean): List<String>
    suspend fun bundle(conn: ServerConnection, directory: String, id: String, current: () -> Boolean): GuiPluginBundle
}

/** Secret-bearing, memory-only value. Never include payloads in diagnostics or saved state. */
internal class GuiPluginBundle(val id: String, val revision: String, private val code: String, private val options: JsonObject) {
    fun injection(): JsonObject = buildJsonObject {
        check(dev.minios.ocremote.distribution.DistributionPolicy.SERVER_GUI) { "Server GUI execution is unavailable in this distribution" }
        put("id", id); put("revision", revision); put("code", code); put("options", options)
    }
    override fun toString() = "GuiPluginBundle(redacted)"
}

/** Only native explicit reads. The renderer never receives this client or connection. */
internal class GuiPluginApi(private val client: HttpClient, private val json: Json) : GuiPluginSource {
    override suspend fun catalog(conn: ServerConnection, directory: String, current: () -> Boolean): List<String> {
        check(dev.minios.ocremote.distribution.DistributionPolicy.SERVER_GUI) { "Server GUI loading is unavailable in this distribution" }
        val data = read(conn, directory, null, current) as? JsonArray ?: invalid()
        if (data.size > 256) invalid()
        return data.mapNotNull { value ->
            val row = value as? JsonObject ?: invalid()
            val id = (row["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            fun field(group: String, key: String) = ((row[group] as? JsonObject)?.get(key) as? JsonPrimitive)
            val source = field("source", "type")?.takeIf { it.isString }?.content ?: invalid()
            val status = field("state", "status")?.takeIf { it.isString }?.content ?: invalid()
            val features = row["features"] as? JsonObject ?: invalid()
            val gui = if ("gui" in features) field("features", "gui")?.takeUnless { it.isString }?.booleanOrNull ?: invalid() else false
            if (source != "builtin" && status == "active" && gui && !id.isNullOrBlank()) {
                if (id.length > 256) invalid()
                id
            } else null
        }.also { if (it.distinct().size != it.size) invalid() }
    }

    override suspend fun bundle(conn: ServerConnection, directory: String, id: String, current: () -> Boolean): GuiPluginBundle {
        check(dev.minios.ocremote.distribution.DistributionPolicy.SERVER_GUI) { "Server GUI loading is unavailable in this distribution" }
        require(id.isNotBlank() && id.length <= 256)
        val data = read(conn, directory, id, current) as? JsonObject ?: invalid()
        fun text(key: String, max: Int): String = (data[key] as? JsonPrimitive)
            ?.takeIf { it.isString && it.content.isNotBlank() && it.content.toByteArray(Charsets.UTF_8).size <= max }
            ?.content ?: invalid()
        val code = text("code", MAX_CODE_BYTES)
        val revision = text("revision", 256)
        val options = data["options"] as? JsonObject ?: invalid()
        if (options.toString().toByteArray(Charsets.UTF_8).size > MAX_OPTIONS_BYTES) invalid()
        var nodes = 0
        fun validate(value: JsonElement, depth: Int) {
            if (++nodes > 2048 || depth > 16) invalid()
            when (value) {
                is JsonObject -> value.values.forEach { validate(it, depth + 1) }
                is JsonArray -> value.forEach { validate(it, depth + 1) }
                is JsonPrimitive -> if (value !== JsonNull && !value.isString && value.booleanOrNull == null &&
                    value.doubleOrNull?.isFinite() != true) invalid()
            }
        }
        validate(options, 0)
        return GuiPluginBundle(id, revision, code, options)
    }

    private suspend fun read(conn: ServerConnection, directory: String, id: String?, current: () -> Boolean): JsonElement {
        require(directory.isNotBlank() && directory.length <= 4096)
        try {
            if (!current()) throw CancellationException()
            if (ServerProtocolRegistry.resolve(client, json, conn) != ServerProtocol.V2) {
                throw UnsupportedOperationException("GUI bundles require OpenCode V2")
            }
            if (!current()) throw CancellationException()
            val endpoint = if (id == null) "/api/plugin" else "/api/plugin/gui"
            return client.prepareGet("${conn.baseUrl}$endpoint") {
                conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
                directoryHeader(directory)
                if (id != null) parameter("id", id)
                header(HttpHeaders.CacheControl, "no-store")
            }.execute { response ->
                requireOpenCodeResponse(response, json)
                withContext(Dispatchers.IO) {
                    val maxBytes = if (id == null) 512L * 1024 else 2L * 1024 * 1024
                    if ((response.headers[HttpHeaders.ContentLength]?.toLongOrNull() ?: 0) > maxBytes) invalid()
                    val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                    val envelope = InputStreamReader(V2LimitedInputStream(response.bodyAsChannel().toInputStream(), maxBytes), decoder).use {
                        readV2Response(json, it, if (id == null) "/gui-plugin-catalog" else "/gui-plugin-envelope",
                            V2ResponseLimits(maxNodes = 8192, maxDepth = 24, maxRetainedChars = 1_200_000,
                                maxLiteralChars = MAX_CODE_BYTES, rejectDuplicateKeys = true))
                    } as? JsonObject ?: invalid()
                    envelope["data"] ?: invalid()
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (e: UnsupportedOperationException) { throw e }
        catch (e: ServerAuthenticationException) { throw ServerAuthenticationException(401) }
        catch (e: OpenCodeHttpException) { throw OpenCodeHttpException(e.statusCode) }
        catch (_: Exception) { invalid() }
    }

    private fun invalid(): Nothing = throw IOException("Invalid or oversized GUI plugin response")

    companion object {
        const val MAX_CODE_BYTES = 1024 * 1024
        const val MAX_OPTIONS_BYTES = 32 * 1024
    }
}
