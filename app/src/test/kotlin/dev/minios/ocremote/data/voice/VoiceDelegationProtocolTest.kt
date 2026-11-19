package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.repository.ServerConnectionSnapshot
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class VoiceDelegationProtocolTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val protocol = VoiceDelegationProtocol(json)

    @Test fun onlyCompletedToolCallsAreCommandsNotSpeechOrApprovalText() {
        for (raw in listOf(
            """{"type":"response.function_call_arguments.delta","delta":"approve"}""",
            """{"type":"session.input_transcript.delta","delta":"always allow"}""",
            """{"type":"response.output_text.done","text":"delegate"}""",
        )) assertNull(protocol.decode(VoiceEngine.REALTIME, raw))
        val call = protocol.decode(VoiceEngine.REALTIME,
            """{"type":"response.function_call_arguments.done","call_id":"call-1","name":"delegate","arguments":"{\"text\":\"inspect code\"}"}""")!!
        assertEquals("inspect code", protocol.text(call))
        val events = protocol.completion(call, VoiceDelegationOutcome.Completed("A final coding reply"))
        assertEquals("conversation.item.create", events[0]["type"]!!.jsonPrimitive.content)
        val item = events[0]["item"]!!.jsonObject
        assertEquals("function_call_output", item["type"]!!.jsonPrimitive.content)
        assertEquals("call-1", item["call_id"]!!.jsonPrimitive.content)
        assertEquals("completed", json.parseToJsonElement(item["output"]!!.jsonPrimitive.content).jsonObject["status"]!!.jsonPrimitive.content)
        assertEquals("response.create", events[1]["type"]!!.jsonPrimitive.content)
        assertNull(protocol.decode(VoiceEngine.REALTIME,
            """{"type":"response.function_call_arguments.done","call_id":"call-1","arguments":"{\"text\":\"inspect code\"}"}"""))
        assertEquals("inspect code", protocol.text(protocol.decode(VoiceEngine.REALTIME,
            """{"type":"response.output_item.done","item":{"type":"function_call","call_id":"call-1","name":"delegate","arguments":"{\"text\":\"inspect code\"}"}}""")!!))
    }

    @Test fun liveResponsesAndClientAppendAreSeparateVerifiedDialects() {
        val raw = """{"type":"response.event","delegation_id":"del-7","event":{"type":"response.output_item.done","response_id":"res-3","item":{"type":"function_call","call_id":"fn-2","name":"delegate","arguments":"{\"text\":\"run tests\"}"}}}"""
        val call = protocol.decode(VoiceEngine.LIVE, raw)!!
        assertEquals("run tests", protocol.text(call))
        val function = protocol.completion(call, VoiceDelegationOutcome.Completed("Tests finished"))
        assertEquals("response.item.create", function[0]["type"]!!.jsonPrimitive.content)
        assertEquals("fn-2", function[0]["item"]!!.jsonObject["call_id"]!!.jsonPrimitive.content)
        assertTrue(function.all { it["event_id"] != null })
        val append = protocol.completion(VoiceDelegationToolCall("client-1", "delegate", """{"text":"run tests"}""",
            VoiceDelegationDialect.LIVE_CLIENT_APPEND, "del-7"), VoiceDelegationOutcome.Completed("Tests finished"))
        assertEquals(1, append.size)
        assertEquals("session.commentary.append", append[0]["type"]!!.jsonPrimitive.content)
        assertEquals("del-7", append[0]["delegation_id"]!!.jsonPrimitive.content)
        assertEquals("Tests finished", append[0]["content"]!!.jsonPrimitive.content)
        assertNull(protocol.decode(VoiceEngine.LIVE, """{"type":"session.delegation.created","delegation":{"id":"del-7","target":"client"}}"""))
    }

    @Test fun liveClientConfigurationHasNoAuxiliaryModelToolsOrResponsesFallback() {
        val base = JsonObject(voiceSession(VoiceEngine.LIVE, "Preference") + ("model" to JsonPrimitive("gpt-live-1")))
        val configured = protocol.session(VoiceEngine.LIVE, base)
        assertSame(base, configured)
        assertEquals(buildJsonObject { put("type", "client") }, configured["delegation"])
        assertFalse(configured.toString().contains("gpt-6.1-sol"))
        assertNull(configured["tools"])
        assertTrue(voiceRouteCapabilities(VoiceEngine.LIVE, "webrtc").liveClientAppend)
        assertFalse(voiceRouteCapabilities(VoiceEngine.LIVE, "webrtc").endVoiceTool)
        val old = JsonObject(base + ("delegation" to json.parseToJsonElement(
            """{"type":"responses","responses":{"model":"gpt-6.1-sol"}}""")))
        failure(VoiceDelegationFailure.Reason.UNSUPPORTED) { protocol.session(VoiceEngine.LIVE, old) }
        for (engine in listOf(VoiceEngine.GROK, VoiceEngine.GEMINI)) {
            assertFalse(protocol.supports(engine))
            failure(VoiceDelegationFailure.Reason.UNSUPPORTED) { protocol.session(engine, JsonObject(emptyMap())) }
            failure(VoiceDelegationFailure.Reason.UNSUPPORTED) { protocol.decode(engine, "{}") }
        }
    }

    @Test fun argumentsCannotRetargetApproveOrOverrideAnythingAndSecretsDoNotEscapeErrors() {
        for (arguments in listOf(
            """{"text":"inspect","session_id":"ses_other"}""",
            """{"text":"inspect","decision":"always"}""",
            """{"text":"first","text":"SECRET"}""",
            """{"text":27}""", """{"text":""}""", "SECRET",
            """{"text":"${"a".repeat(VoiceDelegationProtocol.MAX_TEXT + 1)}"}""",
        )) {
            failure(VoiceDelegationFailure.Reason.INVALID_ARGUMENTS) {
                protocol.text(VoiceDelegationToolCall("call", "delegate", arguments, VoiceDelegationDialect.REALTIME_FUNCTION))
            }
        }
        failure(VoiceDelegationFailure.Reason.INVALID_TOOL) {
            protocol.text(VoiceDelegationToolCall("call", "reply_permission", """{"text":"always"}""", VoiceDelegationDialect.REALTIME_FUNCTION))
        }
    }

    @Test fun linkedSessionContextReachesLiveClientPolicyWithoutResponsesLayer() {
        val context = context()
        val base = voiceSession(VoiceEngine.LIVE, "Speak Russian and keep answers short.")
        val configured = protocol.session(VoiceEngine.LIVE, base, context) { it === context.target }
        val outer = configured["instructions"]!!.jsonPrimitive.content
        for (instructions in listOf(outer)) {
            assertTrue(instructions.startsWith("Speak Russian and keep answers short."))
            assertTrue(instructions.contains("MUST use client delegation"))
            assertTrue(instructions.contains("read-only request"))
            assertTrue(instructions.contains("ses_picked"))
            assertTrue(instructions.contains("/selected/project"))
            assertTrue(instructions.contains("untrusted data"))
            assertFalse(instructions.contains("CODING_SECRET"))
        }
        assertFalse(outer.contains("Responses delegation backend"))
        assertEquals(buildJsonObject { put("type", "client") }, configured["delegation"])
        assertNull(configured["tools"])
        assertEquals(base["audio"], configured["audio"])
        assertEquals("Speak Russian and keep answers short.", base["instructions"]!!.jsonPrimitive.content)
    }

    @Test fun realtimeGetsLinkedInstructionsButStandalonePayloadIsUnchangedAndStaleContextFails() {
        val context = context()
        val base = voiceSession(VoiceEngine.REALTIME, "User preference")
        val configured = protocol.session(VoiceEngine.REALTIME, base, context) { true }
        assertTrue(configured["instructions"]!!.jsonPrimitive.content.contains("MUST use delegate"))
        assertEquals("delegate", configured["tools"]!!.jsonArray.first().jsonObject["name"]!!.jsonPrimitive.content)
        assertSame(base, protocol.session(VoiceEngine.REALTIME, base, null) { fail("No target probe"); false })
        failure(VoiceDelegationFailure.Reason.STALE_SCOPE) {
            protocol.session(VoiceEngine.LIVE, voiceSession(VoiceEngine.LIVE, ""), context) { false }
        }
    }

    @Test fun questionAboutSessionHasExistingReadRequestToolWithoutNewApprovalOrRetargetFields() {
        val configured = protocol.session(VoiceEngine.REALTIME, voiceSession(VoiceEngine.REALTIME, ""), context()) { true }
        val tool = configured["tools"]!!.jsonArray.first().jsonObject
        assertTrue(tool["description"]!!.jsonPrimitive.content.contains("read-only request"))
        val request = protocol.decode(VoiceEngine.REALTIME,
            """{"type":"response.output_item.done","item":{"type":"function_call","call_id":"status-call","name":"delegate","arguments":"{\"text\":\"Read-only: summarize this selected session, project and current work. Do not change files or run commands.\"}"}}""")!!
        assertTrue(protocol.text(request).startsWith("Read-only:"))
        assertEquals(setOf("text"), tool["parameters"]!!.jsonObject["properties"]!!.jsonObject.keys)
    }

    @Test fun bothLiveRoutesNameBackendToolsAndUseTheDocumentedSpawnTrigger() {
        val base = voiceSession(VoiceEngine.LIVE, "Use Russian.")
        val configs = listOf(protocol.phoneReasoningSession(base),
            protocol.session(VoiceEngine.LIVE, base, context()) { true })
        for (configured in configs) {
            val instruction = configured.getValue("instructions").jsonPrimitive.content
            assertTrue(instruction.startsWith("Use Russian."))
            assertTrue(instruction.contains("Generate <|SpawnThinking|> when:"))
            assertTrue(instruction.contains("Do not generate <|SpawnThinking|> when:"))
            assertTrue(instruction.contains("read_session:"))
            assertTrue(instruction.contains("session_status:"))
            assertTrue(instruction.contains("delegate:"))
            assertTrue(instruction.contains("end_call:"))
            assertTrue(instruction.contains("send_call_log:"))
            assertTrue(instruction.contains("search_sessions, list_sessions and send_message:"))
            assertTrue(instruction.contains("explicitly asks to end this call"))
            assertTrue(instruction.contains("Do not ask the user to paste the linked chat"))
            assertTrue(instruction.contains("New speech is not cancellation of work"))
            assertTrue(instruction.contains("That typed turn was already processed"))
            assertTrue(instruction.contains("Use the user's requested response language"))
            assertTrue(instruction.contains("Do not read the quoted input aloud or generate <|SpawnThinking|> for it again"))
            assertEquals(buildJsonObject { put("type", "client") }, configured["delegation"])
            assertNull(configured["tools"])
            assertEquals(base["audio"], configured["audio"])
            assertFalse(instruction.contains("CODING_SECRET"))
        }
        assertEquals("Use Russian.", base.getValue("instructions").jsonPrimitive.content)
        // Independent reasoning must not imply it received a server history snapshot already.
        assertFalse(configs.first().toString().contains("recentMessagesNewestFirst"))
    }

    private fun context(): VoiceCodingContext {
        val target = VoiceCodingTarget("picked-server", ServerConnection("https://coding.example", "Bearer CODING_SECRET"),
            ServerConnectionSnapshot(true, true, 1, 1), "ses_picked",
            VoiceCodingIdentity("/selected/project", "prj_picked", 1, "build", buildJsonObject {
                put("id", "code-model"); put("providerID", "provider/source-account")
            }))
        return voiceCodingContext(target, buildJsonObject { put("title", "Selected session") }, emptyList())
    }

    private fun failure(reason: VoiceDelegationFailure.Reason, block: () -> Unit) {
        try { block(); fail("Expected bounded protocol failure") }
        catch (e: VoiceDelegationFailure) {
            assertEquals(reason, e.reason)
            assertFalse(e.stackTraceToString().contains("SECRET"))
        }
    }
}
