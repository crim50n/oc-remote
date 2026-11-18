package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.V2LimitedInputStream
import dev.minios.ocremote.data.api.V2ResponseLimitException
import dev.minios.ocremote.data.api.V2ResponseLimits
import dev.minios.ocremote.data.api.readV2Response
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.io.Reader
import java.io.StringReader

/** Subscription-only HTTP/SSE. No retries, API-key fallback or server scratch/session creation. */
internal class PhoneSubscriptionReasoningApi(
    private val json: Json,
    engineFactory: HttpClientEngineFactory<*> = OkHttp,
    network: VoiceProxyRepository? = null,
) : AutoCloseable {
    private val clients = VoiceProviderClients(engineFactory, network)
    private val protocol = VoiceReasoningProtocol(json)

    internal fun request(model: String, input: VoiceReasoningInput): JsonObject {
        require(model.length in 1..256 && model.none(Char::isISOControl))
        protocol.context(input) // Validate the unchanged application utterance/reference limits.
        require(input.references.all { it.text.length <= VoiceLiveClientProtocol.MAX_UTTERANCE })
        return buildJsonObject {
            put("model", model)
            put("store", false)
            put("stream", true)
            put("instructions", protocol.policy)
            put("parallel_tool_calls", false)
            putJsonArray("input") {
                input.references.forEach { reference ->
                    add(buildJsonObject {
                        put("role", if (reference.user) "user" else "assistant")
                        put("content", reference.text)
                    })
                }
                add(buildJsonObject { put("role", "user"); put("content", input.utterance) })
            }
            putJsonArray("tools") {
                add(buildJsonObject {
                    put("type", "namespace")
                    put("name", "voice")
                    put("description", "Application coding delegation, only for an explicitly linked coding session.")
                    putJsonArray("tools") { add(protocol.tool) }
                })
            }
            put("tool_choice", "auto")
        }
    }

    suspend fun decide(access: String, model: String, input: VoiceReasoningInput,
        current: () -> Boolean): VoiceReasoningDecision {
        return decodeCompleted(response(access, request(model, input), current))
    }

    suspend fun assistantResponse(access: String, model: String, input: JsonArray,
        current: () -> Boolean): JsonObject = response(access, buildJsonObject {
        require(model.length in 1..256 && model.none(Char::isISOControl))
        put("model", model); put("store", false); put("stream", true)
        put("instructions", VoiceAssistantProtocol.POLICY); put("parallel_tool_calls", false)
        put("input", input)
        putJsonArray("tools") { add(buildJsonObject {
            put("type", "namespace"); put("name", "voice")
            put("description", "Read the linked conversation or submit an explicit coding task.")
            put("tools", JsonArray(VoiceAssistantProtocol.tools))
        }) }
        putJsonArray("include") { add("reasoning.encrypted_content") }
        put("tool_choice", "auto")
    }, current)

    private suspend fun response(access: String, body: JsonObject,
        current: () -> Boolean): JsonObject {
        currentCoroutineContext().ensureActive()
        if (!current()) throw CancellationException("Subscription call ended")
        return subscriptionAtStage(PhoneSubscriptionStage.RESPONSE_HTTP) {
            clients.current().preparePost("$SUBSCRIPTION_RESOURCE/responses") {
                header(HttpHeaders.Authorization, "Bearer $access")
                header(HttpHeaders.CacheControl, "no-store")
                header(HttpHeaders.Accept, "text/event-stream")
                contentType(ContentType.Application.Json)
                setBody(body.toString())
            }.execute { response ->
                subscriptionAtStage(PhoneSubscriptionStage.RESPONSE_HEADERS, response.status.value) {
                    if (response.status.value != 200) {
                        val error = withContext(Dispatchers.IO) {
                            response.bodyAsChannel().toInputStream(currentCoroutineContext()[Job]).use {
                                runCatching { subscriptionJson(json, it.readBytesLimited(64 * 1024).toString(Charsets.UTF_8)) }.getOrNull()
                            }
                        }
                        throw PhoneSubscriptionFailure(PhoneSubscriptionFailure.Kind.HTTP, response.status.value,
                            (error?.get("error") as? JsonObject)?.subscriptionString("code")?.safeDiagnostic(),
                            (response.headers["x-request-id"] ?: response.headers["openai-request-id"])?.safeDiagnostic(),
                            bodyShape = if (error == null) "non-object" else "object",
                            errorParam = (error?.get("error") as? JsonObject)?.subscriptionString("param")
                                ?.takeIf { it.matches(Regex("[a-zA-Z0-9_.\\[\\]-]{1,128}")) })
                    }
                    // The direct subscription route may omit Content-Type (OpenAI's Sign-in DevKit).
                    // Missing headers still require a validated, complete SSE response below.
                    if (response.headers[HttpHeaders.ContentType] != null &&
                        response.contentType()?.match(ContentType.Text.EventStream) != true)
                        throw PhoneSubscriptionFailure(PhoneSubscriptionFailure.Kind.PROTOCOL,
                            code = "unexpected_response_content_type")
                    withContext(Dispatchers.IO) {
                        subscriptionAtStage(PhoneSubscriptionStage.RESPONSE_STREAM, response.status.value) {
                            V2LimitedInputStream(response.bodyAsChannel().toInputStream(currentCoroutineContext()[Job]), 2 * 1024 * 1024L)
                                .reader(Charsets.UTF_8).use { readResponse(it, current) }
                        }
                    }
                }
            }
        }
    }

    /** Partial deltas/items cannot cause an answer/tool action; require a complete terminal response. */
    internal fun readStream(reader: Reader, current: () -> Boolean = { true }): VoiceReasoningDecision =
        decodeCompleted(readResponse(reader, current))

    internal fun readResponse(reader: Reader, current: () -> Boolean = { true }): JsonObject {
        var events = 0
        var characters = 0
        val data = StringBuilder()
        var eventType: String? = null
        var stage = PhoneSubscriptionStage.RESPONSE_STREAM
        try {
            while (true) {
                stage = PhoneSubscriptionStage.RESPONSE_STREAM
                if (!current()) throw CancellationException("Subscription call ended")
                val line = boundedLine(reader) ?: throw PhoneSubscriptionFailure(PhoneSubscriptionFailure.Kind.INTERRUPTED)
                characters += line.length + 1
                require(characters <= 2 * 1024 * 1024)
                when {
                    line.isEmpty() -> {
                        if (data.isEmpty()) { eventType = null; continue }
                        require(++events <= 4096)
                        if (data.toString().trim() == "[DONE]")
                            throw PhoneSubscriptionFailure(PhoneSubscriptionFailure.Kind.INTERRUPTED)
                        stage = PhoneSubscriptionStage.RESPONSE_EVENT
                        val event = readResponseEvent(data.toString())
                        data.setLength(0)
                        val type = event.subscriptionString("type")
                        // SSE's generic/empty event name is the default message event; the
                        // JSON type still controls completion. Named contradictions stay invalid.
                        if (!eventType.isNullOrEmpty() && eventType != "message" && eventType != type)
                            throw PhoneSubscriptionFailure(PhoneSubscriptionFailure.Kind.PROTOCOL,
                                code = "sse_event_type_mismatch")
                        eventType = null
                        when (type) {
                            "response.failed" -> throw PhoneSubscriptionFailure(PhoneSubscriptionFailure.Kind.FAILED,
                                code = ((event["response"] as? JsonObject)?.get("error") as? JsonObject)
                                    ?.subscriptionString("code")?.safeDiagnostic())
                            "response.incomplete" -> throw PhoneSubscriptionFailure(PhoneSubscriptionFailure.Kind.INCOMPLETE)
                            "error" -> throw PhoneSubscriptionFailure(PhoneSubscriptionFailure.Kind.FAILED,
                                code = event.subscriptionString("code")?.safeDiagnostic())
                            "response.completed" -> {
                                if (!current()) throw CancellationException("Subscription call ended")
                                stage = PhoneSubscriptionStage.RESPONSE_COMPLETE
                                return (event["response"] as? JsonObject
                                    ?: throw PhoneSubscriptionFailure(PhoneSubscriptionFailure.Kind.PROTOCOL)).also {
                                    require(it.subscriptionString("status") == "completed")
                                }
                            }
                        }
                    }
                    line.startsWith("data:") -> {
                        if (data.isNotEmpty()) data.append('\n')
                        data.append(line.substring(5).removePrefix(" "))
                        require(data.length <= 256 * 1024)
                    }
                    line.startsWith("event:") -> {
                        require(eventType == null)
                        eventType = line.substring(6).trim()
                    }
                    // SSE comments/IDs/retry fields carry no executable content.
                }
            }
        } catch (error: CancellationException) { throw error }
        catch (error: java.io.IOException) {
            if (error is V2ResponseLimitException) throw subscriptionFailureAtStage(error, stage)
            throw PhoneSubscriptionFailure(PhoneSubscriptionFailure.Kind.INTERRUPTED,
                stage = stage, diagnostic = subscriptionExceptionFields(error))
        } catch (error: Exception) { throw subscriptionFailureAtStage(error, stage) }
    }

    /** Response events carry opaque encrypted reasoning; authentication/JWT limits stay unchanged.
     * The worker accepts at most 128 KiB of output, so one retained literal may need that budget.
     * Event/stream bounds and strict duplicate/depth checks still reject oversized or partial data.
     */
    private fun readResponseEvent(text: String): JsonObject = try {
        readV2Response(json, StringReader(text), "phone-subscription-response",
            V2ResponseLimits(16_384, 256 * 1024, 24, 128 * 1024, rejectDuplicateKeys = true)) as? JsonObject
            ?: throw PhoneSubscriptionFailure(PhoneSubscriptionFailure.Kind.PROTOCOL,
                code = "invalid_response_event")
    } catch (error: CancellationException) { throw error }
    catch (error: PhoneSubscriptionFailure) { throw error }
    catch (error: Exception) {
        throw PhoneSubscriptionFailure(PhoneSubscriptionFailure.Kind.PROTOCOL,
            code = if (error is V2ResponseLimitException) "response_limit_exceeded" else "invalid_response_event",
            stage = PhoneSubscriptionStage.RESPONSE_EVENT, diagnostic = subscriptionExceptionFields(error))
    }

    private fun boundedLine(reader: Reader): String? {
        val line = StringBuilder()
        while (true) {
            val next = reader.read()
            if (next == -1) return null // Unterminated final event is not completion.
            if (next == '\n'.code) return line.toString().removeSuffix("\r")
            require(line.length < 256 * 1024)
            line.append(next.toChar())
        }
    }

    internal fun decodeCompleted(root: JsonObject): VoiceReasoningDecision {
        require(root.subscriptionString("status") == "completed")
        val output = root["output"] as? JsonArray ?: error("Missing output")
        require(output.size in 1..16)
        val items = output.map { it.jsonObject }.filter { it.subscriptionString("type") != "reasoning" }
        require(items.size == 1)
        val item = items.single()
        return when (item.subscriptionString("type")) {
            "function_call" -> {
                require(item.subscriptionString("status") in setOf(null, "completed"))
                require(item.subscriptionString("namespace") == "voice" && item.subscriptionString("name") == "delegate")
                require(!item.subscriptionString("call_id").isNullOrBlank())
                VoiceReasoningDecision.Delegate(protocol.arguments(requireNotNull(item.subscriptionString("arguments"))))
            }
            "message" -> {
                require(item.subscriptionString("status") == "completed")
                require(item.subscriptionString("role") == "assistant")
                val content = item["content"] as? JsonArray ?: error("Missing content")
                require(content.size == 1 && content.single().jsonObject.subscriptionString("type") == "output_text")
                val text = requireNotNull(content.single().jsonObject.subscriptionString("text"))
                require(text.isNotBlank() && text.length <= 4096)
                VoiceReasoningDecision.Answer(text)
            }
            else -> throw PhoneSubscriptionFailure(PhoneSubscriptionFailure.Kind.PROTOCOL)
        }
    }

    private fun String.safeDiagnostic() = takeIf { matches(Regex("[a-zA-Z0-9_-]{1,128}")) }
    override fun close() = clients.close()
}
