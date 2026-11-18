package dev.minios.ocremote.data.api

import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

internal enum class RequestedModelType(val value: String) {
    CHAT("chat"), IMAGE("image"), DECISION("decision"),
}

@Serializable
internal data class TypedModel(
    val id: String,
    @SerialName("modelID") val modelId: String,
    @SerialName("providerID") val providerId: String,
    val name: String,
    val type: String = "chat",
    val status: String,
    val enabled: Boolean,
    val capabilities: TypedModelCapabilities,
    val cost: List<TypedModelCost>,
    val variants: List<TypedModelVariant>,
)

@Serializable
internal data class TypedModelCapabilities(
    val input: List<String>,
    val output: List<String>,
    val tools: Boolean,
    val temperature: Boolean? = null,
)

@Serializable
internal data class TypedModelCost(
    val tier: TypedModelCostTier? = null,
    val input: Double,
    val output: Double,
    val cache: TypedModelCacheCost,
)

@Serializable
internal data class TypedModelCostTier(val type: String, val size: Long)

@Serializable
internal data class TypedModelCacheCost(val read: Double, val write: Double)

@Serializable
internal data class TypedModelVariant(val id: String)

/** Each read is authoritative; callers must request the types explicitly. */
internal class TypedModelsApi(private val client: HttpClient, private val json: Json) {
    suspend fun list(conn: ServerConnection, types: Set<RequestedModelType>, directory: String? = null): List<TypedModel> {
        require(types.isNotEmpty()) { "At least one model type is required" }
        return client.prepareGet("${conn.baseUrl}/api/model") {
            conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
            directoryHeader(directory)
            types.forEach { parameter("types", it.value) }
        }.execute { response ->
            requireOpenCodeResponse(response, json)
            withContext(Dispatchers.IO) {
                V2LimitedInputStream(response.bodyAsChannel().toInputStream(), 8L * 1024 * 1024)
                    .reader(Charsets.UTF_8).use { reader ->
                        // Dedicated streaming projection skips configuration/credential fields
                        // before retention, and keeps every cost tier rather than the chat summary.
                        val root = readV2Response(json, reader, "/typed-model-catalog").jsonObject
                        root.getValue("data").jsonArray.map { item ->
                            json.decodeFromJsonElement<TypedModel>(item)
                        }
                    }
            }
        }
    }
}
