package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.V2LimitedInputStream
import dev.minios.ocremote.data.api.V2ResponseLimits
import dev.minios.ocremote.data.api.readV2Response
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.*
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

/** Separate, explicitly supplied API key only. Never accepts a server subscription credential. */
internal class OpenAiPhoneReasoningApi(
    private val json: Json,
    engineFactory: HttpClientEngineFactory<*> = OkHttp,
    network: VoiceProxyRepository? = null,
) : AutoCloseable {
    private val clients = VoiceProviderClients(engineFactory, network)
    private val protocol = VoiceReasoningProtocol(json)

    suspend fun decide(key: PhoneVoiceKey, model: String, input: VoiceReasoningInput,
        current: () -> Boolean): VoiceReasoningDecision {
        require(model.matches(Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,255}")))
        checkCurrent(current)
        val request = buildJsonObject {
            put("model", model)
            put("store", false)
            put("stream", false)
            put("parallel_tool_calls", false)
            put("max_output_tokens", 2048)
            put("instructions", protocol.policy)
            put("input", protocol.context(input))
            putJsonArray("tools") { add(protocol.tool) }
            put("tool_choice", "auto")
        }
        return decode(response(key, request, current))
    }

    /** Full assistant requests carry native tools and the previous calls/results, never voice credentials. */
    suspend fun assistantResponse(key: PhoneVoiceKey, model: String, input: JsonArray,
        current: () -> Boolean, endpoint: String = OPENAI_TEXT_ENDPOINT): JsonObject = response(key, buildJsonObject {
        require(model.matches(Regex("[A-Za-z0-9][A-Za-z0-9._:/-]{0,255}")))
        put("model", model); put("store", false); put("stream", false)
        put("instructions", VoiceAssistantProtocol.POLICY)
        put("parallel_tool_calls", false); put("max_output_tokens", 4096)
        put("input", input); put("tools", JsonArray(VoiceAssistantProtocol.tools)); put("tool_choice", "auto")
        putJsonArray("include") { add("reasoning.encrypted_content") }
    }, current, normalizedVoiceTextEndpoint(endpoint) + "/responses")

    suspend fun assistantChatResponse(key: PhoneVoiceKey, model: String, endpoint: String, messages: JsonArray,
        current: () -> Boolean): JsonObject = response(key, buildJsonObject {
        require(model.isNotBlank() && model.length <= 256 && model.none(Char::isISOControl))
        put("model", model); put("stream", false)
        put("messages", JsonArray(listOf(buildJsonObject { put("role", "system"); put("content", VoiceAssistantProtocol.POLICY) }) + messages))
        putJsonArray("tools") { VoiceAssistantProtocol.tools.forEach { tool -> add(buildJsonObject {
            put("type", "function"); put("function", JsonObject(tool - "type" - "strict"))
        }) } }
        put("tool_choice", "auto"); put("parallel_tool_calls", false)
    }, current, normalizedVoiceTextEndpoint(endpoint) + "/chat/completions")

    private suspend fun response(key: PhoneVoiceKey, request: JsonObject,
        current: () -> Boolean, url: String = "$OPENAI_TEXT_ENDPOINT/responses"): JsonObject {
        checkCurrent(current)
        try {
            val root = clients.current().preparePost(url) {
                header(HttpHeaders.Authorization, key.authorization())
                header(HttpHeaders.CacheControl, "no-store")
                contentType(ContentType.Application.Json)
                setBody(request.toString())
            }.execute { response ->
                if (!response.status.isSuccess())
                    throw VoiceDelegationFailure(if (response.status.value in setOf(401, 403))
                        VoiceDelegationFailure.Reason.AUTH else VoiceDelegationFailure.Reason.REJECTED)
                require(response.contentType()?.match(ContentType.Application.Json) == true)
                withContext(Dispatchers.IO) {
                    V2LimitedInputStream(response.bodyAsChannel().toInputStream(currentCoroutineContext()[Job]), 128 * 1024L)
                        .reader(Charsets.UTF_8).use {
                            readV2Response(json, it, "voice-reasoning",
                                V2ResponseLimits(4096, 128 * 1024, 24, 32 * 1024, rejectDuplicateKeys = true)).jsonObject
                        }
                }
            }
            checkCurrent(current)
            return root
        } catch (e: CancellationException) { throw e }
        catch (e: VoiceDelegationFailure) { throw e }
        catch (_: java.io.IOException) { throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.NETWORK) }
        catch (_: Exception) { throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.PROTOCOL) }
    }

    internal fun decode(root: JsonObject): VoiceReasoningDecision {
        require(root["status"] == JsonPrimitive("completed"))
        val items = root["output"] as? JsonArray ?: error("Missing output")
        require(items.size in 1..8)
        val actionable = items.map { it.jsonObject }.filter { it["type"] != JsonPrimitive("reasoning") }
        // No mixed prose/tool round, multiple tools, partial calls or guessed function names.
        require(actionable.size == 1)
        val item = actionable.single()
        return when (item["type"]) {
            JsonPrimitive("function_call") -> {
                require(item["name"] == JsonPrimitive("delegate") && item["status"] == JsonPrimitive("completed"))
                val args = item["arguments"]!!.jsonPrimitive
                require(args.isString && args.content.length <= VoiceReasoningProtocol.MAX_OUTPUT)
                VoiceReasoningDecision.Delegate(protocol.arguments(args.content))
            }
            JsonPrimitive("message") -> {
                require(item["role"] == JsonPrimitive("assistant") && item["status"] == JsonPrimitive("completed"))
                val content = item["content"]!!.jsonArray
                require(content.size == 1 && content.single().jsonObject["type"] == JsonPrimitive("output_text"))
                val text = content.single().jsonObject["text"]!!.jsonPrimitive
                require(text.isString && text.content.isNotBlank() && text.content.length <= 4096)
                VoiceReasoningDecision.Answer(text.content)
            }
            else -> error("Unsupported output")
        }
    }

    private suspend fun checkCurrent(current: () -> Boolean) {
        currentCoroutineContext().ensureActive()
        if (!current()) throw CancellationException("Reasoning scope changed")
    }

    override fun close() = clients.close()
}
