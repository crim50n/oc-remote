package dev.minios.ocremote.data.api

import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.*
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.io.IOException
import kotlin.coroutines.coroutineContext

internal const val GENERATION_FILE_LIMIT = 8 * 1024 * 1024
internal const val GENERATION_TOTAL_LIMIT = 16 * 1024 * 1024
internal const val GENERATION_TEXT_LIMIT = 128 * 1024

@Serializable
internal data class GenerationModelRef(val id: String, @SerialName("providerID") val providerId: String, val variant: String? = null)
@Serializable
internal data class GenerationFile(val data: String, val mime: String, val name: String? = null)
@Serializable
internal data class GenerateTextRequest(val prompt: String, val model: GenerationModelRef? = null)
@Serializable
internal data class GenerateImageRequest(
    val model: GenerationModelRef, val prompt: String, val images: List<GenerationFile>? = null,
    val n: Int? = null, val aspect: String? = null, val resolution: String? = null,
)
@Serializable
internal data class GenerationUsage(val input: Double? = null, val output: Double? = null)
@Serializable
internal data class GenerationImage(val type: String, val data: String, val mime: String, val name: String? = null)
@Serializable
internal data class GenerateImageResult(
    val images: List<GenerationImage>, val cost: Double? = null, val tokens: GenerationUsage? = null,
    val native: JsonObject? = null,
)

@Serializable
internal sealed class DecisionInput {
    @Serializable @SerialName("text") data class Text(val text: String) : DecisionInput()
    @Serializable @SerialName("json") data class JsonValue(val value: JsonElement) : DecisionInput()
    @Serializable @SerialName("file") data class File(val data: String, val mime: String, val name: String? = null) : DecisionInput()
}

// JsonPrimitive preserves the upstream union string | boolean without coercing true to "true".
@Serializable
internal data class DecisionChoice(val value: JsonPrimitive, val description: String? = null)
@Serializable
internal data class DecisionLevel(val label: String, val description: String? = null)
@Serializable
internal sealed class DecisionQuestion {
    abstract val name: String
    abstract val instructions: String
    @Serializable @SerialName("predicate") data class Predicate(override val name: String, override val instructions: String) : DecisionQuestion()
    @Serializable @SerialName("choice") data class Choice(override val name: String, override val instructions: String,
        val choices: List<DecisionChoice>) : DecisionQuestion()
    @Serializable @SerialName("score") data class Score(override val name: String, override val instructions: String,
        val levels: List<DecisionLevel>) : DecisionQuestion()
}
@Serializable
internal data class GenerateDecisionsRequest(val model: GenerationModelRef, val input: List<DecisionInput>, val questions: List<DecisionQuestion>)
@Serializable
internal data class ChoiceProbability(val value: JsonPrimitive, val probability: Double)
@Serializable
internal data class ScoreProbability(val value: Int, val label: String, val probability: Double)
@Serializable
internal sealed class DecisionAnswer {
    abstract val name: String
    @Serializable @SerialName("predicate") data class Predicate(override val name: String, val probability: Double) : DecisionAnswer()
    @Serializable @SerialName("choice") data class Choice(override val name: String, val choice: JsonPrimitive,
        val probabilities: List<ChoiceProbability>, val confidence: Double) : DecisionAnswer()
    @Serializable @SerialName("score") data class Score(override val name: String, val score: Double,
        val probabilities: List<ScoreProbability>, val confidence: Double) : DecisionAnswer()
    @Serializable @SerialName("error") data class Error(override val name: String, val reason: String, val message: String? = null) : DecisionAnswer()
}
@Serializable
internal data class GenerateDecisionsResult(
    val answers: List<DecisionAnswer>, val cost: Double? = null, val tokens: GenerationUsage? = null,
    val native: JsonObject? = null,
)

internal class GenerationApi(private val client: HttpClient, private val json: Json) {
    suspend fun text(conn: ServerConnection, request: GenerateTextRequest, current: () -> Boolean = { true }): String {
        require(request.prompt.length <= GENERATION_TEXT_LIMIT)
        return call(conn, "/api/experimental/generate/text", json.encodeToJsonElement(request), false, current)
            .getValue("text").jsonPrimitive.content
    }

    suspend fun sessionText(conn: ServerConnection, sessionId: String, prompt: String, current: () -> Boolean = { true }): String {
        require(prompt.length <= GENERATION_TEXT_LIMIT && sessionId.isNotBlank())
        return call(conn, "/api/session/${sessionId.encodeURLPathPart()}/generate",
            buildJsonObject { put("prompt", prompt) }, false, current).getValue("text").jsonPrimitive.content
    }

    suspend fun image(conn: ServerConnection, request: GenerateImageRequest, current: () -> Boolean = { true }): GenerateImageResult {
        require(request.prompt.length <= GENERATION_TEXT_LIMIT)
        require(request.n == null || request.n in 1..8)
        require(request.aspect == null || Regex("^\\d+(?:\\.\\d+)?:\\d+(?:\\.\\d+)?$").matches(request.aspect))
        require(request.resolution == null || request.resolution.length <= 128)
        validateFiles(request.images.orEmpty())
        return json.decodeFromJsonElement<GenerateImageResult>(call(conn, "/api/experimental/generate/image",
            withContext(Dispatchers.IO) { json.encodeToJsonElement(request) }, true, current)).also { result ->
            require(result.images.size <= 8 && result.images.all { it.type == "image" })
            validateFiles(result.images.map { GenerationFile(it.data, it.mime, it.name) })
        }
    }

    suspend fun decisions(conn: ServerConnection, request: GenerateDecisionsRequest, current: () -> Boolean = { true }): GenerateDecisionsResult {
        require(request.questions.size in 1..32 && request.input.size <= 32)
        require(request.questions.map { it.name }.toSet().size == request.questions.size)
        request.questions.forEach { question ->
            require(question.name.length <= 256 && question.instructions.length <= GENERATION_TEXT_LIMIT)
            when (question) {
                is DecisionQuestion.Choice -> {
                    require(question.choices.size in 1..64)
                    question.choices.forEach { requireChoice(it.value) }
                    require(question.choices.map { it.value }.toSet().size == question.choices.size)
                }
                is DecisionQuestion.Score -> require(question.levels.size in 1..64)
                else -> Unit
            }
        }
        validateFiles(request.input.filterIsInstance<DecisionInput.File>().map { GenerationFile(it.data, it.mime, it.name) })
        val body = withContext(Dispatchers.IO) { json.encodeToJsonElement(request) }
        require(body.toString().length <= 24 * 1024 * 1024)
        return json.decodeFromJsonElement<GenerateDecisionsResult>(call(conn, "/api/experimental/generate/decisions", body, false, current))
            .also { result ->
                require(result.answers.map { it.name } == request.questions.map { it.name })
                result.answers.forEachIndexed { index, answer ->
                    val question = request.questions[index]
                    when (answer) {
                        is DecisionAnswer.Predicate -> { require(question is DecisionQuestion.Predicate); probability(answer.probability) }
                        is DecisionAnswer.Choice -> {
                            require(question is DecisionQuestion.Choice)
                            requireChoice(answer.choice); probability(answer.confidence)
                            require(answer.choice in question.choices.map { it.value })
                            require(answer.probabilities.size <= 64)
                            require(answer.probabilities.map { it.value }.toSet().size == answer.probabilities.size)
                            answer.probabilities.forEach {
                                requireChoice(it.value); probability(it.probability)
                                require(it.value in question.choices.map { choice -> choice.value })
                            }
                        }
                        is DecisionAnswer.Score -> {
                            require(question is DecisionQuestion.Score && answer.score.isFinite())
                            probability(answer.confidence)
                            require(answer.probabilities.size <= 64)
                            require(answer.probabilities.map { it.value }.toSet().size == answer.probabilities.size)
                            answer.probabilities.forEach { probability(it.probability); require(it.value in question.levels.indices) }
                        }
                        is DecisionAnswer.Error -> Unit
                    }
                }
            }
    }

    private suspend fun call(conn: ServerConnection, path: String, body: JsonElement, image: Boolean, current: () -> Boolean): JsonObject {
        if (ServerProtocolRegistry.resolve(client, json, conn) != ServerProtocol.V2) {
            throw UnsupportedOperationException("Generation requires V2")
        }
        coroutineContext.ensureActive()
        if (!current()) throw CancellationException("Generation scope changed before request")
        // Stateless routes provide global.config themselves. Session routes resolve location by ID.
        // Neither route accepts a project/workspace selector from this UI.
        return client.preparePost("${conn.baseUrl}$path") {
            conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
            contentType(ContentType.Application.Json)
            setBody(body)
        }.execute { response ->
            requireOpenCodeResponse(response, json)
            val cap = if (image) 24 * 1024 * 1024 else 2 * 1024 * 1024
            if ((response.headers[HttpHeaders.ContentLength]?.toLongOrNull() ?: 0) > cap) throw V2ResponseLimitException()
            withContext(Dispatchers.IO) {
                V2LimitedInputStream(response.bodyAsChannel().toInputStream(), cap.toLong()).reader(Charsets.UTF_8).use {
                    val root = readV2Response(json, it, "/generation-result", V2ResponseLimits(maxNodes = 32_768,
                        maxRetainedChars = cap, maxLiteralChars = if (image) 12 * 1024 * 1024 else 1024 * 1024,
                        maxDepth = 32)).jsonObject
                    root["data"] as? JsonObject ?: throw IOException("Invalid generation response")
                }
            }
        }
    }
}

internal fun requireChoice(value: JsonPrimitive) {
    require(value !== JsonNull && (value.isString || value.booleanOrNull != null))
    require(value.content.length <= 4096)
}
private fun probability(value: Double) { require(value.isFinite() && value in 0.0..1.0) }
internal fun validateFiles(files: List<GenerationFile>) {
    require(files.size <= 8)
    var total = 0L
    files.forEach {
        require(it.data.length <= ((GENERATION_FILE_LIMIT + 2) / 3) * 4)
        require(it.mime.length in 1..256 && (it.name?.length ?: 0) <= 256)
        total += it.data.length
    }
    require(total <= ((GENERATION_TOTAL_LIMIT.toLong() + 2) / 3) * 4)
}
