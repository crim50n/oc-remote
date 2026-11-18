package dev.minios.ocremote.data.voice

import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Explicit API dialect, independently scoped from media and ChatGPT subscription credentials. */
enum class VoiceTextProtocol { RESPONSES, CHAT_COMPLETIONS }

internal const val OPENAI_TEXT_ENDPOINT = "https://api.openai.com/v1"

internal fun normalizedVoiceTextEndpoint(value: String): String {
    require(value.length in 1..2048 && value.none(Char::isISOControl))
    val url = value.toHttpUrlOrNull() ?: throw IllegalArgumentException("Invalid assistant endpoint")
    require(url.isHttps && url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null)
    require(url.host.isNotBlank())
    return url.toString().trimEnd('/')
}

internal fun VoiceReasoningSelection.defaultPhoneRoute() =
    phoneEndpoint == OPENAI_TEXT_ENDPOINT && phoneProtocol == VoiceTextProtocol.RESPONSES

/** Translate only the published Chat Completions tool contract, not arbitrary provider-specific APIs. */
internal class VoiceChatAssistant(
    json: Json,
    private val request: suspend (JsonArray) -> JsonObject,
) : VoiceAssistantBackend {
    private val loop = VoiceResponsesAssistant(json, { input ->
        toResponses(request(toChat(input)))
    })
    override suspend fun run(input: VoiceReasoningInput, execute: suspend (String, JsonObject) -> String) = loop.run(input, execute)

    internal fun toChat(input: JsonArray): JsonArray {
        val messages = mutableListOf<JsonElement>()
        var assistant: JsonObject? = null
        val calls = mutableListOf<JsonElement>()
        fun flush() {
            val content = assistant
            if (content != null || calls.isNotEmpty()) {
                messages += buildJsonObject {
                    put("role", "assistant")
                    put("content", content?.get("text") ?: JsonNull)
                    content?.get("reasoning_content")?.let { put("reasoning_content", it) }
                    if (calls.isNotEmpty()) put("tool_calls", JsonArray(calls.toList()))
                }
            }
            assistant = null; calls.clear()
        }
        input.forEach { raw ->
            val item = raw.jsonObject
            when (item["type"]) {
                JsonPrimitive("message") -> {
                    flush()
                    val text = item.getValue("content").jsonArray.joinToString("\n") { part ->
                        part.jsonObject["text"]?.jsonPrimitive?.content ?: part.jsonObject["refusal"]?.jsonPrimitive?.content.orEmpty()
                    }
                    assistant = buildJsonObject {
                        put("text", text)
                        item["reasoning_content"]?.let { put("reasoning_content", it) }
                    }
                }
                JsonPrimitive("function_call") -> calls += buildJsonObject {
                    put("id", item.getValue("call_id")); put("type", "function")
                    putJsonObject("function") { put("name", item.getValue("name")); put("arguments", item.getValue("arguments")) }
                }
                JsonPrimitive("function_call_output") -> {
                    flush()
                    messages += buildJsonObject {
                        put("role", "tool"); put("tool_call_id", item.getValue("call_id")); put("content", item.getValue("output"))
                    }
                }
                JsonPrimitive("reasoning") -> Unit
                null -> { flush(); messages += item }
                else -> error("Unsupported chat context")
            }
        }
        flush()
        return JsonArray(messages)
    }

    internal fun toResponses(root: JsonObject): JsonObject {
        val choice = root.getValue("choices").jsonArray.single().jsonObject
        require(choice["finish_reason"] in listOf(JsonPrimitive("stop"), JsonPrimitive("tool_calls")))
        val message = choice.getValue("message").jsonObject
        require(message["role"] == JsonPrimitive("assistant"))
        val content = message["content"]
        require(content == null || content == JsonNull || content is JsonPrimitive && content.isString)
        val calls = message["tool_calls"] as? JsonArray ?: JsonArray(emptyList())
        require(calls.size <= 8)
        return buildJsonObject {
            put("status", "completed")
            putJsonArray("output") {
                // Keep provider continuation metadata private, never add it to the spoken text.
                if (content != null && content != JsonNull || message["reasoning_content"] !in listOf(null, JsonNull)) add(buildJsonObject {
                    put("type", "message"); put("role", "assistant"); put("status", "completed")
                    message["reasoning_content"]?.let { put("reasoning_content", it) }
                    putJsonArray("content") { add(buildJsonObject { put("type", "output_text"); put("text", content?.takeUnless { it == JsonNull } ?: JsonPrimitive("")) }) }
                })
                calls.forEach { raw ->
                    val call = raw.jsonObject
                    require(call["type"] == JsonPrimitive("function"))
                    val function = call.getValue("function").jsonObject
                    add(buildJsonObject {
                        put("type", "function_call"); put("status", "completed")
                        put("call_id", call.getValue("id")); put("name", function.getValue("name"))
                        put("arguments", function.getValue("arguments"))
                    })
                }
            }
        }
    }
}
