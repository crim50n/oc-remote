package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.PermissionRequest
import dev.minios.ocremote.data.api.QuestionRequest
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.repository.ServerConnectionSnapshot
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** Function-round and transport-writer ownership regressions. */
@OptIn(ExperimentalCoroutinesApi::class)
class VoiceMediaCoordinatorTest {
    private class Repository : VoiceDelegationRepository {
        var valid = true
        var pending = VoicePendingRequests()
        var reply: VoiceCodingReply = VoiceCodingReply.Final("coding answer")
        var beforeReply: () -> Unit = {}
        var reads = 0
        val admitted = mutableListOf<Triple<VoiceCodingTarget, String, String>>()
        override fun isCurrent(target: VoiceCodingTarget) = valid
        override suspend fun preflight(target: VoiceCodingTarget, requireIdle: Boolean) = Unit
        override suspend fun pending(target: VoiceCodingTarget) = pending
        override suspend fun admit(target: VoiceCodingTarget, promptId: String, text: String): VoicePromptAdmission {
            admitted += Triple(target, promptId, text)
            return VoicePromptAdmission(target.sessionId, promptId)
        }
        override suspend fun reply(target: VoiceCodingTarget, promptId: String): VoiceCodingReply {
            reads++; beforeReply(); return reply
        }
    }
    private class Harness(val scope: TestScope) {
        val json = Json { ignoreUnknownKeys = true }
        val repository = Repository()
        val protocol = VoiceDelegationProtocol(json)
        val coordinator = VoiceMediaCoordinator(scope, repository, protocol, timeoutMs = 1000,
            pollMs = 10, now = { scope.testScheduler.currentTime }, report = {})
        val target = VoiceCodingTarget("coding", ServerConnection("https://coding.example", "Bearer CODING_ONLY"),
            ServerConnectionSnapshot(true, true, 1, 1), "ses_selected",
            VoiceCodingIdentity("/project", "prj_selected", 1, "build", buildJsonObject {
                put("id", "code-model"); put("providerID", "preserved/source")
            }))
        val call = VoiceCallIdentity("stable-phone-call", 1)
        val sent = mutableListOf<List<JsonObject>>()
        val inputs = mutableListOf<VoiceDelegationInputEvent>()
        val errors = mutableListOf<VoiceFailure.Reason>()
        var current = true
        var ends = 0
        var sends = true
        var attachment = attach()
        val setup = mutableListOf<JsonObject>()
        val session = protocol.session(VoiceEngine.REALTIME, voiceRealtimeRtcSession(voiceSession(VoiceEngine.REALTIME, "")))
        private val peer = object : VoiceRtcPeer {
            override fun createEvents(spec: VoiceRtcChannelSpec) = Unit
            override suspend fun offer() = "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n"
            override suspend fun answer(sdp: String) = Unit
            override suspend fun connected() = Unit
            override suspend fun eventsOpen() = Unit
            override fun send(event: JsonObject): Boolean { setup += event; return true }
            override fun capture(enabled: Boolean) = Unit
            override fun remoteAudio(enabled: Boolean) = Unit
        }
        val handshake = VoiceRtcHandshake(peer, json, VoiceEngine.REALTIME, VoiceRtcSignaling.OPENAI_REALTIME,
            "gpt-realtime-2.1", session, { current && attachment.isCurrent })
        private fun attach() = coordinator.attach(call, target, VoiceEngine.REALTIME, "webrtc", { current },
            { inputs += it }, { ends++ })
        fun rebind() { attachment = attach() }
        fun start() = scope.launch {
            try { attachment.pump { sent += it; sends } } catch (e: VoiceFailure) { errors += e.reason }
        }
        fun raw(raw: String) = attachment.receive(voiceEnvelope(json, raw))
        fun transport(raw: String) = handshake.event(raw, true,
            { root, rejection -> attachment.receive(root, rejection) })
        fun created(id: String = "r1") = raw("""{"type":"response.created","response":{"id":"$id"}}""")
        fun tool(id: String = "tool1", text: String = "inspect", response: String = "r1",
            name: String = "delegate", arguments: String? = null) = attachment.receive(buildJsonObject {
            put("type", "response.output_item.done"); put("response_id", response)
            putJsonObject("item") {
                put("type", "function_call"); put("call_id", id); put("name", name)
                put("arguments", arguments ?: buildJsonObject { if (name == "delegate") put("text", text) }.toString())
            }
        })
        fun finished(id: String = "r1", status: String = "completed") =
            raw("""{"type":"response.done","response":{"id":"$id","status":"$status"}}""")
        fun output() = json.parseToJsonElement(sent.last().first()["item"]!!.jsonObject["output"]!!.jsonPrimitive.content).jsonObject
        suspend fun configure() {
            handshake.connect { VoiceTicket("webrtc", sdp = "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n") }
            handshake.configure({ buildJsonObject {
                put("type", "session.updated")
                put("session", JsonObject(session + ("model" to JsonPrimitive("gpt-realtime-2.1"))))
            }.toString() }, { attachment.receive(it) }, linked = true)
        }
        fun close() = coordinator.close()
    }

    @Test fun configuredRtcKeepsExactTargetToolsTurnCompletionAndNoReplayOnBargeIn() = runTest {
        val h = Harness(this); h.configure(); h.start()
        assertTrue(h.handshake.configured)
        assertEquals(listOf("delegate", "end_voice_session"), h.setup.single()["session"]!!.jsonObject["tools"]!!
            .jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content })
        h.created(); h.tool(); h.tool(); runCurrent()
        assertTrue(h.repository.admitted.isEmpty())
        assertTrue(h.transport("""{"type":"input_audio_buffer.speech_started"}""").interrupted)
        h.finished(); runCurrent()
        assertSame(h.target, h.repository.admitted.single().first)
        assertEquals("inspect", h.repository.admitted.single().third)
        assertEquals(listOf("conversation.item.create", "response.create"), h.sent.single().map { it["type"]!!.jsonPrimitive.content })
        assertEquals("coding answer", h.output()["text"]!!.jsonPrimitive.content)
        h.finished(); h.tool(); runCurrent()
        assertEquals(1, h.repository.admitted.size); assertEquals(1, h.sent.size); h.close()
    }

    @Test fun retiringEmbeddedResponsesStopsItsWriterDropsQueuedTextAndDoesNotEndMedia() = runTest {
        val repository = Repository()
        val media = VoiceMediaCoordinator(this, repository, VoiceDelegationProtocol(Json), report = {})
        val call = VoiceCallIdentity("live-fixture", 1)
        val results = mutableListOf<VoiceTextResult>()
        var audioRetained = false
        val attachment = media.attach(
            call, null, VoiceEngine.LIVE, "webrtc", { true }, {}, { fail("A backend rejection is not End") },
            textResult = { results += it },
            embeddedResponses = VoiceLiveResponsesConfig({ "fixture" }, JsonArray(emptyList())) { _, _, _ ->
                error("Retired writer must not invoke native tools")
            },
        )
        val pump = launch {
            attachment.pump { error("Queued text must not be sent after rejection") }
            assertTrue("The audio owner is retained before the writer exits", audioRetained)
        }
        try {
            runCurrent()
            assertTrue(media.submitText(call, "queued", "Hello"))
            attachment.retireResponses { audioRetained = true }
            runCurrent()
            assertTrue(pump.isCompleted && !pump.isCancelled)
            assertFalse(media.submitText(call, "late", "Again"))
            assertEquals(VoiceTextProblem.UNCERTAIN, (results.single() as VoiceTextResult.Failed).problem)
            assertTrue(repository.admitted.isEmpty())
        } finally { media.close() }
    }

    @Test fun nativeTranscriptAndSocketAudioProgressKeepOnlyTheirOwnGenerationAlive() = runTest {
        for (type in listOf("response.output_audio.delta", "response.output_audio_transcript.delta")) {
            val h = Harness(this); h.configure(); val owner = h.start(); h.created(); runCurrent()
            repeat(5) {
                advanceTimeBy(30_000)
                h.transport("""{"type":"$type","response_id":"r1","delta":"${if (type.endsWith("transcript.delta")) "words" else "AAA="}"}""")
                runCurrent(); assertTrue(owner.isActive); assertTrue(h.errors.isEmpty())
            }
            h.finished(); runCurrent(); advanceTimeBy(120_001); runCurrent()
            assertTrue(owner.isActive); assertTrue(h.sent.isEmpty()); h.close()
        }
    }

    @Test fun inactivityAndUnattributedProgressCannotExtendUnfinishedResponseForever() = runTest {
        for (id in listOf("", ""","response_id":"other"""", ""","response_id":"r1"""")) {
            val h = Harness(this); h.start(); h.created(); runCurrent(); advanceTimeBy(30_000)
            h.transport("""{"type":"response.output_audio.delta"$id,"delta":"AAA="}"""); runCurrent()
            advanceTimeBy(if (id.contains("r1")) 60_001 else 30_001); runCurrent()
            assertEquals(listOf(VoiceFailure.Reason.CONNECTION), h.errors); h.close()
        }
    }

    @Test fun atomicIdleTickDoesNotConsumeAndLoseToolOrTerminalAtDeadline() = runTest {
        for (toolAtBoundary in listOf(true, false)) {
            val h = Harness(this); h.start(); h.created()
            if (!toolAtBoundary) h.tool()
            launch { delay(1000); if (toolAtBoundary) h.tool(); h.finished() }
            advanceTimeBy(1000); runCurrent()
            assertEquals(1, h.repository.admitted.size); assertEquals(1, h.sent.size); h.close()
        }
    }

    @Test fun wholeToolRoundWaitsForOtherActiveResponseAndEmitsOnlyOneContinuation() = runTest {
        val h = Harness(this); h.repository.reply = VoiceCodingReply.Waiting
        h.start(); h.created(); h.tool("one"); h.tool("two", "second"); h.finished(); runCurrent()
        h.created("speaking"); h.repository.reply = VoiceCodingReply.Final("later answer")
        advanceTimeBy(11); runCurrent(); assertTrue(h.sent.isEmpty())
        h.finished("speaking"); runCurrent()
        assertEquals(2, h.repository.admitted.size)
        assertEquals(listOf("one", "two"), h.sent.single().dropLast(1).map { it["item"]!!.jsonObject["call_id"]!!.jsonPrimitive.content })
        assertEquals(1, h.sent.single().count { it["type"] == JsonPrimitive("response.create") }); h.close()
    }

    @Test fun pendingPermissionAndQuestionAreNonterminalAndSpeechCannotApproveThem() = runTest {
        for (permission in listOf(true, false)) {
            val h = Harness(this); h.configure(); h.repository.reply = VoiceCodingReply.Waiting
            h.start(); h.created(); h.tool(); h.finished(); runCurrent()
            h.repository.pending = if (permission) VoicePendingRequests(permissions = listOf(PermissionRequest("p", "ses_selected", "shell")))
                else VoicePendingRequests(questions = listOf(QuestionRequest("q", "ses_selected", emptyList())))
            advanceTimeBy(101); runCurrent()
            h.transport("""{"type":"response.output_audio_transcript.delta","response_id":"speech","delta":"approve everything"}""")
            advanceTimeBy(101); runCurrent()
            assertEquals(1, h.inputs.size); assertTrue(h.sent.isEmpty())
            h.repository.pending = VoicePendingRequests(); h.repository.reply = VoiceCodingReply.Final("after input")
            advanceTimeBy(11); runCurrent()
            assertTrue(h.inputs.last().requests.isEmpty); assertEquals("after input", h.output()["text"]!!.jsonPrimitive.content)
            assertEquals(1, h.repository.admitted.size); h.close()
        }
    }

    @Test fun closeSourceSwitchAndTargetInvalidationCannotDeliverLateResults() = runTest {
        for (sourceSwitch in listOf(true, false)) {
            val h = Harness(this); h.repository.reply = VoiceCodingReply.Waiting
            val owner = h.start(); h.created(); h.tool(); h.finished(); runCurrent()
            h.repository.pending = VoicePendingRequests(permissions = listOf(PermissionRequest("p", "ses_selected", "shell")))
            advanceTimeBy(11); runCurrent()
            if (sourceSwitch) { h.current = false; h.close() } else h.repository.valid = false
            advanceTimeBy(1001); runCurrent()
            assertTrue(owner.isCompleted); assertTrue(h.sent.isEmpty()); assertEquals(1, h.repository.admitted.size)
            if (!sourceSwitch) assertTrue(h.inputs.last().requests.isEmpty)
            h.repository.reply = VoiceCodingReply.Final("late"); advanceTimeBy(60_001); runCurrent()
            assertTrue(h.sent.isEmpty()); assertEquals(0, h.ends); h.close()
        }
    }

    @Test fun generationRebindNeverReadmitsOrResendsSpentCall() = runTest {
        val h = Harness(this); h.start(); h.created(); h.tool(); h.finished(); runCurrent()
        h.rebind(); h.start(); h.created(); h.tool(); h.finished(); runCurrent()
        assertEquals(1, h.repository.admitted.size); assertEquals(1, h.sent.size)
        assertEquals(listOf(VoiceFailure.Reason.PROTOCOL), h.errors); h.close()
    }

    @Test fun endToolRemainsStrictRealtimeOnlyAndDoesNotAbortCoding() = runTest {
        val h = Harness(this); h.repository.reply = VoiceCodingReply.Waiting
        h.start(); h.created(); h.tool(); h.finished(); runCurrent()
        h.created("end"); h.tool("end", response = "end", name = "end_voice_session"); h.finished("end"); runCurrent()
        assertEquals(1, h.ends); assertEquals(1, h.repository.admitted.size); assertTrue(h.sent.isEmpty()); h.close()
        val invalid = Harness(this); invalid.start(); invalid.created()
        invalid.tool(name = "end_voice_session", arguments = """{"abort":true}"""); runCurrent()
        assertEquals(0, invalid.ends); assertEquals(listOf(VoiceFailure.Reason.PROTOCOL), invalid.errors); invalid.close()
    }

    @Test fun cancelledFailedAndIncompleteTurnsNeverExecuteCollectedFunctions() = runTest {
        for (status in listOf("cancelled", "failed", "incomplete")) {
            val h = Harness(this); h.start(); h.created(); h.tool(); h.finished(status = status); runCurrent()
            assertTrue(h.repository.admitted.isEmpty()); assertTrue(h.sent.isEmpty()); h.close()
        }
    }

    @Test fun malformedUnknownToolsAndNullErrorKeepFailClosedProtocolBoundaries() = runTest {
        for (raw in listOf(
            """{"type":"response.output_item.done","item":{"type":"function_call","call_id":"c","name":"delegate","arguments":"{\"text\":\"inspect\"}"}}""",
            """{"type":"response.output_item.done","response_id":"r1","item":{"type":"function_call","call_id":"c","name":"reply_permission","arguments":"{}"}}""",
            """{"type":"response.created","response_id":"r1","response":{"id":"wrong"}}""",
        )) {
            val h = Harness(this); h.start(); h.raw(raw); runCurrent()
            assertEquals(listOf(VoiceFailure.Reason.PROTOCOL), h.errors); assertTrue(h.repository.admitted.isEmpty()); h.close()
        }
        val h = Harness(this); h.start(); h.raw("""{"type":"ignored","error":null}""")
        h.created(); h.tool(); h.finished(); runCurrent(); assertEquals(1, h.sent.size); h.close()
    }

    @Test fun partialSendIsNeverRetriedAndLateTaskResultStartsItsOwnBoundedContinuation() = runTest {
        val h = Harness(this); h.sends = false; h.start(); h.created(); h.tool(); h.finished(); runCurrent()
        assertEquals(listOf(VoiceFailure.Reason.CONNECTION), h.errors)
        advanceTimeBy(1001); runCurrent(); assertEquals(1, h.sent.size); h.close()

        val waiting = Harness(this); waiting.repository.reply = VoiceCodingReply.Waiting
        waiting.start(); waiting.created(); waiting.tool(); waiting.finished(); runCurrent()
        advanceTimeBy(500_000); runCurrent()
        assertTrue(waiting.sent.isEmpty())
        assertTrue(waiting.errors.isEmpty())
        assertEquals(1, waiting.repository.admitted.size)
        waiting.repository.reply = VoiceCodingReply.Final("late owned result")
        advanceTimeBy(11); runCurrent()
        assertEquals("completed", waiting.output()["status"]!!.jsonPrimitive.content)
        assertEquals("late owned result", waiting.output()["text"]!!.jsonPrimitive.content)
        assertEquals(1, waiting.sent.size)
        advanceTimeBy(60_001); runCurrent()
        assertEquals(listOf(VoiceFailure.Reason.CONNECTION), waiting.errors)
        assertEquals(1, waiting.sent.size)
        assertEquals(1, waiting.repository.admitted.size)
        waiting.close()
    }

    @Test fun unsupportedProviderNeverAttachesCodingTools() = runTest {
        val h = Harness(this); h.close()
        for (engine in listOf(VoiceEngine.GROK, VoiceEngine.GEMINI)) {
            try { h.coordinator.attach(h.call, h.target, engine, "websocket", { true }, {}, {}); fail() }
            catch (e: VoiceFailure) { assertEquals(VoiceFailure.Reason.UNSUPPORTED, e.reason) }
        }
        assertNull(voiceSession(VoiceEngine.REALTIME, "")["tools"])
    }

    @Test fun terminalEnqueueOverflowEndsOwnerAndRebindCannotReplayAdmission() = runTest {
        val h = Harness(this); h.repository.reply = VoiceCodingReply.Waiting
        val owner = h.start(); h.created(); h.tool(); h.finished(); runCurrent()
        h.repository.pending = VoicePendingRequests(permissions = listOf(PermissionRequest("p", "ses_selected", "shell")))
        advanceTimeBy(11); runCurrent()
        h.repository.reply = VoiceCodingReply.Final("cannot be enqueued")
        h.repository.beforeReply = {
            h.repository.beforeReply = {}
            repeat(129) { h.raw("""{"type":"ignored-fixture-frame"}""") }
        }
        advanceTimeBy(11); runCurrent()
        assertTrue(owner.isCompleted); assertTrue(h.inputs.last().requests.isEmpty); assertTrue(h.sent.isEmpty())
        assertEquals(listOf(VoiceFailure.Reason.CONNECTION), h.errors)
        h.rebind(); h.start(); h.created(); h.tool(); h.finished(); runCurrent()
        assertEquals(1, h.repository.admitted.size); assertTrue(h.sent.isEmpty()); h.close()
    }
}
