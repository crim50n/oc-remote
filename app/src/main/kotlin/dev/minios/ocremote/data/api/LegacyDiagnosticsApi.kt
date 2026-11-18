package dev.minios.ocremote.data.api

import dev.minios.ocremote.domain.model.LegacyFormatterStatus
import dev.minios.ocremote.domain.model.LegacyLspStatus
import dev.minios.ocremote.domain.model.LegacyToolSchema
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
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import java.io.IOException

/** V1 1.19.5: groups/experimental.ts and groups/instance.ts. No equivalent V2 routes. */
internal class LegacyDiagnosticsApi(private val client: HttpClient, private val json: Json) {
    suspend fun toolIds(conn: ServerConnection, directory: String?, workspaceId: String?): List<String> =
        read(conn, "/experimental/tool/ids", directory, workspaceId) { value ->
            require(value.all { it is JsonPrimitive && it.isString && it.content.length <= 1024 })
            json.decodeFromJsonElement<List<String>>(value)
        }

    suspend fun toolSchemas(conn: ServerConnection, directory: String?, workspaceId: String?,
        provider: String, model: String,
    ): List<LegacyToolSchema> {
        require(provider.isNotBlank() && model.isNotBlank() && provider.length <= 1024 && model.length <= 1024)
        return read(conn, "/experimental/tool", directory, workspaceId, provider, model) { value ->
            require(value.all { it is JsonObject && it.hasStrings("id", "description") && "parameters" in it })
            json.decodeFromJsonElement<List<ToolSchemaResponse>>(value).map { tool ->
                require(tool.id.length <= 1024 && tool.description.length <= 65_536)
                // Construct only once, off the UI thread, then discard the bounded JSON tree.
                // Compose receives at most 16 Ki characters per schema, never a raw schema object.
                val schema = tool.parameters.toString()
                LegacyToolSchema(tool.id, tool.description.take(4096), schema.take(SCHEMA_PREVIEW_CHARS),
                    schema.length > SCHEMA_PREVIEW_CHARS)
            }
        }
    }

    suspend fun lsp(conn: ServerConnection, directory: String?, workspaceId: String?): List<LegacyLspStatus> =
        read(conn, "/lsp", directory, workspaceId) { value ->
            require(value.all { it is JsonObject && it.hasStrings("id", "name", "root", "status") })
            json.decodeFromJsonElement<List<LegacyLspStatus>>(value).also { statuses ->
                require(statuses.all { it.id.length <= 1024 && it.name.length <= 4096 &&
                    it.root.length <= 4096 && it.status.length <= 128 })
            }
        }

    suspend fun formatters(conn: ServerConnection, directory: String?, workspaceId: String?): List<LegacyFormatterStatus> =
        read(conn, "/formatter", directory, workspaceId) { value ->
            require(value.all { entry ->
                entry is JsonObject && entry.hasStrings("name") &&
                    (entry["extensions"] as? JsonArray)?.all { it is JsonPrimitive && it.isString } == true &&
                    (entry["enabled"] as? JsonPrimitive)?.let { !it.isString && it.booleanOrNull != null } == true
            })
            json.decodeFromJsonElement<List<LegacyFormatterStatus>>(value).also { statuses ->
                require(statuses.all { it.name.length <= 4096 && it.extensions.size <= 256 &&
                    it.extensions.all { extension -> extension.length <= 64 } })
            }
        }

    private suspend fun <T> read(conn: ServerConnection, path: String, directory: String?, workspaceId: String?,
        provider: String? = null, model: String? = null, decode: (JsonArray) -> T,
    ): T {
        if (ServerProtocolRegistry.resolve(client, json, conn) != ServerProtocol.V1) {
            throw UnsupportedOperationException("Native tool/LSP/formatter diagnostics require V1")
        }
        return client.prepareGet("${conn.baseUrl}$path") {
            conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
            val scopedDirectory = directory?.trim()?.takeIf(String::isNotEmpty)
            directoryHeader(scopedDirectory)
            scopedDirectory?.let { parameter("directory", it) }
            workspaceId?.trim()?.takeIf(String::isNotEmpty)?.let { parameter("workspace", it) }
            provider?.let { parameter("provider", it.trim()) }
            model?.let { parameter("model", it.trim()) }
        }.execute { response ->
            requireOpenCodeResponse(response, json)
            withContext(Dispatchers.IO) {
                try {
                    V2LimitedInputStream(response.bodyAsChannel().toInputStream(), MAX_RESPONSE_BYTES)
                        .reader(Charsets.UTF_8).use { input ->
                            val value = readV2Response(json, input, path, V2ResponseLimits(
                                maxNodes = 50_000, maxRetainedChars = 1024 * 1024,
                                maxDepth = 48, maxLiteralChars = 131_072,
                            ))
                            require(value is JsonArray && value.size <= 1024)
                            decode(value)
                        }
                } catch (e: CancellationException) { throw e }
                catch (e: V2ResponseLimitException) { throw e }
                // Serialization exceptions can contain whole server values. Never retain/log those.
                catch (_: Exception) { throw IOException("Invalid or oversized V1 diagnostics response") }
            }
        }
    }

    companion object {
        internal const val SCHEMA_PREVIEW_CHARS = 16_384
        internal const val MAX_RESPONSE_BYTES = 2L * 1024 * 1024
    }
}

// The shared Json is deliberately lenient for older APIs; diagnostics still require the V1 wire types.
private fun JsonObject.hasStrings(vararg names: String) = names.all { (get(it) as? JsonPrimitive)?.isString == true }

@Serializable
private data class ToolSchemaResponse(val id: String, val description: String, val parameters: JsonElement)
