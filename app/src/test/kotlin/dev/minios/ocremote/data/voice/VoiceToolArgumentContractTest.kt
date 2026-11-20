package dev.minios.ocremote.data.voice

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class VoiceToolArgumentContractTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun readArgs() = buildJsonObject {
        put("server_id", "server_exact")
        put("session_id", "ses_exact")
        put("cursor", JsonNull)
        put("limit", 1)
        put("message_id", JsonNull)
        put("offset", 0)
    }

    private fun listArgs() = buildJsonObject {
        put("server_id", "server_exact")
        put("filter", JsonNull)
        put("limit", 20)
        put("cursor", JsonNull)
    }

    private fun changed(args: JsonObject, name: String, value: JsonElement) = JsonObject(args + (name to value))

    private fun rejected(name: String, args: JsonObject, reason: VoiceToolArgumentReason) {
        val failure = assertThrows(VoiceToolArgumentFailure::class.java) {
            VoiceAssistantProtocol.validate(name, args)
        }
        assertEquals(reason, failure.reason)
        assertEquals(reason.name, failure.message)
    }

    @Test fun schemasAdvertiseNumericLimitsAndExactFilterChoices() {
        val tools = VoiceAssistantProtocol.tools.associateBy { it.getValue("name").jsonPrimitive.content }
        for ((name, maximum) in listOf("read_session" to 8, "list_sessions" to 50, "search_sessions" to 50)) {
            val parameters = tools.getValue(name).getValue("parameters").jsonObject
            val fields = parameters.getValue("properties").jsonObject
            val limit = fields.getValue("limit").jsonObject
            assertEquals(JsonPrimitive("integer"), limit["type"])
            assertEquals(JsonPrimitive(1), limit["minimum"])
            assertEquals(JsonPrimitive(maximum), limit["maximum"])
            assertFalse("A bounded number must not become a generated catalogue", "enum" in limit)
            assertEquals(fields.keys, parameters.getValue("required").jsonArray.map { it.jsonPrimitive.content }.toSet())
            assertEquals(JsonPrimitive(false), parameters["additionalProperties"])
        }
        val fields = tools.getValue("list_sessions").getValue("parameters").jsonObject
            .getValue("properties").jsonObject
        assertEquals(setOf(JsonNull, JsonPrimitive("running"), JsonPrimitive("needs_input"),
            JsonPrimitive("pinned"), JsonPrimitive("unread")),
            fields.getValue("filter").jsonObject.getValue("enum").jsonArray.toSet())
        val read = tools.getValue("read_session").getValue("parameters").jsonObject
            .getValue("properties").jsonObject
        assertEquals(JsonPrimitive(0), read.getValue("offset").jsonObject["minimum"])
        assertTrue(read.getValue("cursor").jsonObject.getValue("description").jsonPrimitive.content.contains("message_id"))
        assertTrue(read.getValue("session_id").jsonObject.getValue("description").jsonPrimitive.content.contains("exact", true))
    }

    @Test fun readValidationIdentifiesTheRejectedFieldWithoutRetainingItsValue() {
        val args = readArgs()
        val cases = listOf(
            Triple("server_id", JsonPrimitive(""), VoiceToolArgumentReason.SERVER_ID),
            Triple("session_id", JsonPrimitive("private title sentinel"), VoiceToolArgumentReason.SESSION_ID),
            Triple("cursor", JsonPrimitive(""), VoiceToolArgumentReason.CURSOR),
            Triple("limit", JsonPrimitive(9), VoiceToolArgumentReason.READ_LIMIT),
            Triple("limit", JsonPrimitive("1"), VoiceToolArgumentReason.READ_LIMIT),
            Triple("message_id", JsonPrimitive("secret-message"), VoiceToolArgumentReason.MESSAGE_ID),
            Triple("offset", JsonPrimitive(-1), VoiceToolArgumentReason.OFFSET),
            Triple("offset", JsonPrimitive("0"), VoiceToolArgumentReason.OFFSET),
            Triple("offset", JsonPrimitive(1), VoiceToolArgumentReason.OFFSET_WITHOUT_MESSAGE),
        )
        for ((key, value, reason) in cases) rejected("read_session", changed(args, key, value), reason)
        rejected("read_session", changed(args, "private-sentinel-key", JsonPrimitive("private-value")),
            VoiceToolArgumentReason.ARGUMENT_KEYS)
        rejected("read_session", JsonObject(args - "limit"), VoiceToolArgumentReason.ARGUMENT_KEYS)
        val message = changed(args, "message_id", JsonPrimitive("msg_exact"))
        rejected("read_session", changed(message, "cursor", JsonPrimitive("opaque-cursor")),
            VoiceToolArgumentReason.MESSAGE_CURSOR_CONFLICT)
    }

    @Test fun sessionDiscoveryValidationGivesActionableFixedReasons() {
        rejected("list_sessions", changed(listArgs(), "filter", JsonPrimitive("private title")),
            VoiceToolArgumentReason.SESSION_FILTER)
        rejected("list_sessions", changed(listArgs(), "limit", JsonPrimitive(51)),
            VoiceToolArgumentReason.SESSION_LIMIT)
        rejected("list_sessions", changed(listArgs(), "server_id", JsonPrimitive(17)),
            VoiceToolArgumentReason.SERVER_ID)
        rejected("list_sessions", changed(listArgs(), "cursor", JsonPrimitive("")),
            VoiceToolArgumentReason.CURSOR)
        val search = JsonObject(listArgs() - "filter" + ("query" to JsonPrimitive(" ")))
        rejected("search_sessions", search, VoiceToolArgumentReason.SESSION_QUERY)
        rejected("search_sessions", changed(search, "query", JsonPrimitive("x".repeat(161))),
            VoiceToolArgumentReason.SESSION_QUERY)
    }

    @Test fun validHistoryAndFullMessageReadsPreserveExactAddresses() {
        val args = readArgs()
        VoiceAssistantProtocol.validate("read_session", args)
        val next = JsonObject(args + mapOf("message_id" to JsonPrimitive("msg_exact"), "offset" to JsonPrimitive(6000)))
        VoiceAssistantProtocol.validate("read_session", next)
        assertEquals(next, VoiceAssistantProtocol.normalizedReadOnlyArguments("read_session", next))
        val partial = buildJsonObject { put("server_id", "server_exact"); put("session_id", "ses_exact") }
        val normalized = VoiceAssistantProtocol.normalizedReadOnlyArguments("read_session", partial)
        VoiceAssistantProtocol.validate("read_session", normalized)
        assertEquals(partial["server_id"], normalized["server_id"])
        assertEquals(partial["session_id"], normalized["session_id"])
        assertEquals(JsonPrimitive(8), normalized["limit"])
        assertEquals(JsonPrimitive(0), normalized["offset"])
        val legacy = buildJsonObject { put("cursor", JsonNull) }
        VoiceAssistantProtocol.validate("read_session", legacy)
        assertEquals(legacy, VoiceAssistantProtocol.normalizedReadOnlyArguments("read_session", legacy))
    }

    @Test fun assistantCanCorrectARejectedReadWithoutDispatchingItOrChangingItsTarget() = runBlocking {
        val dispatched = mutableListOf<JsonObject>()
        VoiceAssistantWorker(VoiceAssistantBackend { _, execute ->
            val invalid = json.parseToJsonElement(execute("read_session",
                changed(readArgs(), "limit", JsonPrimitive(20)))).jsonObject
            assertEquals(JsonPrimitive("invalid_tool_arguments"), invalid["reason"])
            assertEquals(JsonPrimitive("read_limit"), invalid["argument_reason"])
            assertTrue(invalid.getValue("instruction").jsonPrimitive.content.contains("1 to 8"))
            assertTrue(dispatched.isEmpty())
            val valid = execute("read_session", readArgs())
            assertTrue(valid.contains("verified history"))
            "Read the selected session."
        }, { name, args ->
            assertEquals("read_session", name)
            dispatched += args
            """{"status":"ok","text":"verified history"}"""
        }, { true }).use { worker ->
            val answer = withTimeout(5000) { worker.agent.decide(VoiceReasoningInput("Read this session", emptyList())) }
            assertTrue(answer is VoiceReasoningDecision.Answer)
        }
        assertEquals(listOf(readArgs()), dispatched)
    }

    @Test fun invalidArgumentsAndTraceNeverExposeModelControlledValues() {
        val secret = "private-sentinel-token-and-url"
        val malicious = changed(readArgs(), secret, JsonPrimitive(secret))
        val failure = assertThrows(VoiceToolArgumentFailure::class.java) {
            VoiceAssistantProtocol.validate("read_session", malicious)
        }
        val response = VoiceAssistantProtocol.argumentError(failure.reason)
        val trace = VoiceRouteTrace.entry(VoiceRouteStage.TOOL_REJECTED, VoiceRouteOutcome.REJECTED,
            request = secret, server = secret, session = secret, tool = secret, argumentReason = failure.reason)
        assertFalse(response.contains(secret))
        assertFalse(trace.toString().contains(secret))
        assertEquals("other", trace.details["tool"])
        assertEquals("ARG_ARGUMENT_KEYS", trace.details["reason"])
        assertEquals(setOf("request", "server", "session", "tool", "reason"), trace.details.keys)
        dev.minios.ocremote.logging.AppLogger.voiceRoute(trace)
        for (tool in listOf("read_session", "list_sessions", "search_sessions")) {
            assertEquals(tool, VoiceRouteTrace.entry(VoiceRouteStage.TOOL_REJECTED, VoiceRouteOutcome.REJECTED,
                tool = tool, argumentReason = VoiceToolArgumentReason.CURSOR).details["tool"])
        }
    }

    @Test fun mutationArgumentsRemainExactAndAreNeverFilledFromReadDefaults() = runBlocking {
        var calls = 0
        val partial = buildJsonObject { put("session_id", "ses_exact"); put("text", "Do work") }
        assertEquals(partial, VoiceAssistantProtocol.normalizedReadOnlyArguments("send_message", partial))
        VoiceAssistantWorker(VoiceAssistantBackend { _, execute ->
            val rejected = json.parseToJsonElement(execute("send_message", partial)).jsonObject
            assertEquals(JsonPrimitive("invalid_tool_arguments"), rejected["reason"])
            assertEquals(JsonPrimitive("argument_keys"), rejected["argument_reason"])
            "Nothing was sent."
        }, { _, _ -> calls++; error("Invalid mutation must not be dispatched") }, { true }).use { worker ->
            assertTrue(withTimeout(5000) {
                worker.agent.decide(VoiceReasoningInput("Send a task", emptyList()))
            } is VoiceReasoningDecision.Answer)
        }
        assertEquals(0, calls)
    }

    @Test fun validArgumentsDoNotReclassifyAScopeFailureAsAnArgumentError() = runBlocking {
        VoiceAssistantWorker(VoiceAssistantBackend { _, execute ->
            val rejected = json.parseToJsonElement(execute("read_session", readArgs())).jsonObject
            assertEquals(JsonPrimitive("stale_scope"), rejected["reason"])
            assertFalse("argument_reason" in rejected)
            "The session is no longer available."
        }, { _, _ -> throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.STALE_SCOPE) }, { true }).use { worker ->
            assertTrue(withTimeout(5000) {
                worker.agent.decide(VoiceReasoningInput("Read this session", emptyList()))
            } is VoiceReasoningDecision.Answer)
        }
    }
}
