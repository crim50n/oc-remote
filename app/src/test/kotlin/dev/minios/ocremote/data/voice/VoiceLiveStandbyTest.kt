package dev.minios.ocremote.data.voice

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceLiveStandbyTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val config = buildJsonObject {
        putJsonObject("wake_policy") { put("type", "speech") }
        put("idle_timeout_s", 30)
        putJsonObject("delegation") { put("type", "responses") }
    }

    private class Peer : VoiceRtcPeer {
        val capture = mutableListOf<Boolean>()
        val playback = mutableListOf<Boolean>()
        val sent = mutableListOf<JsonObject>()
        var answers = 0
        var open: suspend () -> Unit = {}
        override fun createEvents(spec: VoiceRtcChannelSpec) = Unit
        override suspend fun offer() = "offer"
        override suspend fun answer(sdp: String) { assertEquals("answer", sdp); answers++ }
        override suspend fun connected() = Unit
        override suspend fun eventsOpen() = open()
        override fun send(event: JsonObject): Boolean { sent += event; return true }
        override fun capture(enabled: Boolean) { capture += enabled }
        override fun remoteAudio(enabled: Boolean) { playback += enabled }
    }

    private fun handshake(peer: Peer, session: JsonObject = config, model: String = "gpt-live-1.1",
        current: () -> Boolean = { true }) =
        VoiceRtcHandshake(peer, json, VoiceEngine.LIVE, VoiceRtcSignaling.OPENAI_LIVE, model, session, current)

    private suspend fun VoiceRtcHandshake.connect() = connect { VoiceTicket("webrtc", sdp = "answer") }

    private fun receipt(model: String = "gpt-live-1.1", session: JsonObject = config,
        offer: String = "offer", answer: String = "answer") =
        VoiceLiveSessionReceipt.accepted("live_fixture", model, voiceLiveRequestSession(model, session), offer, answer)

    private fun started(model: String = "gpt-live-1.1", mode: String = "responses",
        id: String = "live_fixture") = buildJsonObject {
        put("type", "session.started")
        putJsonObject("session") {
            put("id", id); put("model", model)
            putJsonObject("delegation") { put("type", mode) }
        }
    }.toString()

    private fun event(type: String) = buildJsonObject { put("type", type) }.toString()

    private suspend fun failure(reason: VoiceFailure.Reason, block: suspend () -> Unit): VoiceFailure {
        try { block() }
        catch (e: VoiceFailure) { assertEquals(reason, e.reason); return e }
        throw AssertionError("Expected VoiceFailure")
    }

    @Test fun speechCaptureRequiresHttpAndOpenRtcForBothPublishedModels() = runTest {
        for (model in listOf("gpt-live-1", "gpt-live-1.1")) {
            val open = CompletableDeferred<Unit>()
            val peer = Peer().apply { this.open = { open.await() } }
            val h = handshake(peer, model = model)
            val gate = VoiceRtcMediaGate(peer, { true }) { h.captureReady }
            val connecting = launch { h.connect() }
            runCurrent()
            assertFalse(h.captureReady)
            failure(VoiceFailure.Reason.PROTOCOL) { gate.start(false) }
            assertTrue(peer.capture.isEmpty())
            open.complete(Unit); connecting.join()
            assertTrue(h.captureReady); assertFalse(h.configured)
            assertEquals(VoiceLiveInferenceState(true, false), h.inferenceState)
            gate.start(false)
            assertEquals(listOf(true), peer.capture)
            assertTrue(peer.sent.isEmpty()) // No synthetic session.start/pause/resume.
            gate.close()
        }
    }

    @Test fun initialSilenceDoesNotTimeoutOrReplaceThePendingReceive() = runTest {
        val peer = Peer(); val h = handshake(peer); h.connect()
        val gate = VoiceRtcMediaGate(peer, { true }) { h.captureReady }
        val frames = Channel<String>()
        var receives = 0
        val job = launch {
            gate.start(false)
            try { h.configure({ receives++; frames.receive() }, {}, linked = true) }
            finally { gate.close() }
        }
        runCurrent()
        advanceTimeBy(150_000); runCurrent()
        assertTrue(job.isActive); assertFalse(h.configured)
        assertEquals(1, receives); assertEquals(listOf(true), peer.capture)
        assertTrue(peer.sent.isEmpty())
        job.cancelAndJoin()
        assertEquals(listOf(true, false), peer.capture)
        assertEquals(listOf(true, false), peer.playback)
    }

    @Test fun firstResumeCanPrecedeStartedWithoutAdmittingCommandsAndKeepsFirstTranscript() = runTest {
        val peer = Peer(); val h = handshake(peer); h.connect()
        val frames = Channel<String>(4)
        val states = mutableListOf<VoiceLiveInferenceState>()
        val roots = mutableListOf<JsonObject>()
        val transcripts = mutableListOf<VoiceTranscriptUpdate>()
        val job = launch {
            h.configure({ frames.receive() }, { roots += it }, linked = true,
                inferenceState = { states += it }, transcript = { transcripts += it })
        }
        frames.send(event("session.resumed")); runCurrent()
        assertFalse(h.configured)
        assertEquals(listOf(VoiceLiveInferenceState(false, false)), states)
        frames.send("""{"type":"session.input_transcript.delta","event_id":"first_asr",
            "delta":"List saved servers","start_ms":100,"end_ms":200}""")
        runCurrent()
        assertEquals("List saved servers", transcripts.single().text)
        assertEquals(JsonPrimitive("first_asr"), roots.single()["event_id"])
        frames.send(started()); job.join()
        assertTrue(h.configured)
        assertEquals(VoiceLiveInferenceState(false, true), states.last())
        assertEquals(JsonPrimitive("session.started"), roots.last()["type"])
        assertTrue(peer.sent.isEmpty())
    }

    @Test fun startedBeforeFirstResumeEnablesCommandsWhileInferenceStillSleeps() = runTest {
        val peer = Peer(); val h = handshake(peer); h.connect()
        val gate = VoiceRtcMediaGate(peer, { true }) { h.captureReady }
        gate.start(false)
        val states = mutableListOf<VoiceLiveInferenceState>()
        h.configure({ started() }, {}, linked = true, inferenceState = { states += it })
        assertTrue(h.configured)
        assertEquals(listOf(VoiceLiveInferenceState(true, true)), states)
        for (type in listOf("session.resumed", "session.paused", "session.paused", "session.resumed"))
            h.event(event(type), true, { _, _ -> }, inferenceState = { states += it })
        assertEquals(listOf(
            VoiceLiveInferenceState(true, true), VoiceLiveInferenceState(false, true),
            VoiceLiveInferenceState(true, true), VoiceLiveInferenceState(false, true),
        ), states)
        assertEquals(listOf(true), peer.capture)
        assertEquals(listOf(true), peer.playback)
        assertTrue(peer.sent.isEmpty())
        gate.close()
    }

    @Test fun wakeDoesNotOverrideUserMuteAndEndPreventsLateCapture() = runTest {
        var current = true
        val peer = Peer(); val h = handshake(peer, current = { current }); h.connect()
        val gate = VoiceRtcMediaGate(peer, { current }) { h.captureReady }
        gate.start(true)
        h.configure({ started() }, {}, linked = true)
        h.event(event("session.resumed"), true, { _, _ -> })
        h.event(event("session.paused"), true, { _, _ -> })
        assertEquals(listOf(false), peer.capture)
        gate.mute(false); assertEquals(listOf(false, true), peer.capture)
        current = false
        try {
            h.event(event("session.resumed"), true, { _, _ -> fail("Stale event") },
                inferenceState = { fail("Stale inference state") })
            fail("Expected cancellation")
        } catch (_: CancellationException) { }
        gate.mute(false); gate.close(); current = true; gate.mute(false)
        assertEquals(listOf(false, true, false), peer.capture)
    }

    @Test fun staleInitialStandbyCancelsEvenWithNoProviderEvent() = runTest {
        var current = true
        val peer = Peer(); val h = handshake(peer, current = { current }); h.connect()
        val gate = VoiceRtcMediaGate(peer, { current }) { h.captureReady }
        val job = launch {
            gate.start(false)
            try { h.configure({ awaitCancellation() }, {}, linked = true) }
            finally { gate.close() }
        }
        runCurrent(); current = false
        advanceTimeBy(1_000); runCurrent(); job.join()
        assertTrue(job.isCancelled); assertFalse(h.configured)
        assertEquals(listOf(true, false), peer.capture)
    }

    @Test fun providerErrorClosedAndEarlyDelegationStillFailDuringInitialStandby() = runTest {
        val cases = listOf(
            """{"type":"error","error":{"type":"authentication_error","code":"invalid_api_key"}}""" to
                VoiceFailure.Reason.CONNECTION,
            event("session.closed") to VoiceFailure.Reason.CONNECTION,
            """{"type":"session.delegation.created","delegation":{"id":"early","target":"responses"}}""" to
                VoiceFailure.Reason.PROTOCOL,
            """{"type":"response.event","event":{"type":"response.created","response":{"id":"early"}}}""" to
                VoiceFailure.Reason.PROTOCOL,
        )
        for ((raw, reason) in cases) {
            val peer = Peer(); val h = handshake(peer); h.connect()
            failure(reason) { h.configure({ raw }, { fail("Unvalidated command") }, linked = true) }
            assertFalse(h.configured); assertTrue(peer.sent.isEmpty())
        }
    }

    @Test fun wakingDoesNotBypassModelOrDelegationValidation() = runTest {
        for (invalid in listOf(started(model = "gpt-live-1"), started(mode = "client"),
            """{"type":"session.started","session":{"id":""}}""")) {
            val peer = Peer(); val h = handshake(peer); h.connect()
            val frames = ArrayDeque(listOf(event("session.resumed"), invalid))
            failure(VoiceFailure.Reason.PROTOCOL) {
                h.configure({ frames.removeFirst() }, { fail("Invalid session") }, linked = true)
            }
            assertFalse(h.configured)
            assertEquals(VoiceLiveInferenceState(false, false), h.inferenceState)
        }
    }

    @Test fun ordinaryLiveStillNeedsStartedAndKeepsItsSetupDeadline() = runTest {
        val session = JsonObject(config - "wake_policy" - "idle_timeout_s")
        val peer = Peer(); val h = handshake(peer, session)
        h.connect { VoiceTicket("webrtc", sdp = "answer", liveReceipt = receipt(session = session)) }
        val gate = VoiceRtcMediaGate(peer, { true }) { h.captureReady }
        assertFalse(h.waitsForSpeech); assertFalse(h.captureReady)
        failure(VoiceFailure.Reason.PROTOCOL) { gate.start(false) }
        var resumed = false
        val failed = failure(VoiceFailure.Reason.CONNECTION) {
            h.configure({
                if (!resumed) { resumed = true; event("session.resumed") } else awaitCancellation()
            }, {}, linked = true)
        }
        assertEquals(VoiceFault.TIMEOUT, failed.diagnostic.fault)
        assertFalse(h.configured); assertTrue(peer.capture.isEmpty())
    }

    @Test fun textFirstWithSavedStandbyCanReachCommandReadinessWithoutCaptureOrSpeechWake() = runTest {
        val options = VoiceOptions(standbyEnabled = true).forCallStart(sendDraft = true)
        val session = VoiceLiveResponsesConfig({ "Fixture" }, JsonArray(emptyList())) { _, _, _ -> "ok" }
            .session(voiceSession(VoiceEngine.LIVE, "", options))
        val peer = Peer()
        val h = handshake(peer, session)
        h.connect { VoiceTicket("webrtc", sdp = "answer", liveReceipt = receipt(session = session)) }
        val gate = VoiceRtcMediaGate(peer, { true }) { h.captureReady }
        assertFalse(h.waitsForSpeech)
        assertFalse(h.captureReady)
        assertTrue(peer.capture.isEmpty())
        h.configure({ started() }, {}, linked = true) // No session.resumed, ASR, or microphone input.
        assertEquals(VoiceLiveInferenceState(standby = false, commandsReady = true), h.inferenceState)
        gate.start(muted = true)
        assertEquals(listOf(false), peer.capture)
        assertEquals(listOf(true), peer.playback)
        assertTrue(peer.sent.isEmpty())
        gate.close()
    }

    @Test fun pausedMediaKeepsNativeOwnershipDeliversResultAndAllowsTypedBackendInput() = runTest {
        val repository = object : VoiceDelegationRepository {
            override fun isCurrent(target: VoiceCodingTarget) = error("No fixed target")
            override suspend fun preflight(target: VoiceCodingTarget, requireIdle: Boolean) = error("No coding preflight")
            override suspend fun pending(target: VoiceCodingTarget): VoicePendingRequests = error("No coding reads")
            override suspend fun admit(target: VoiceCodingTarget, promptId: String, text: String): VoicePromptAdmission =
                error("No implicit coding admission")
            override suspend fun reply(target: VoiceCodingTarget, promptId: String): VoiceCodingReply = error("No coding backend")
        }
        val finish = CompletableDeferred<Unit>()
        var executions = 0
        var toolInput: VoiceReasoningInput? = null
        val responses = VoiceLiveResponsesConfig({ "Assist across the app" }, JsonArray(emptyList())) { name, _, input ->
            assertEquals("list_servers", name)
            assertEquals("d1", input.requestId); assertEquals("List saved servers", input.utterance)
            executions++; toolInput = input
            finish.await()
            """{"servers":[]}"""
        }
        val sent = mutableListOf<List<JsonObject>>()
        val answers = mutableListOf<VoiceBackendAnswer>()
        val media = VoiceMediaCoordinator(this, repository, VoiceDelegationProtocol(json),
            now = { testScheduler.currentTime }, report = {})
        val call = VoiceCallIdentity("standby_fixture", 1)
        val attachment = media.attach(call, null, VoiceEngine.LIVE, "webrtc", { true }, {}, {},
            embeddedResponses = responses, backendAnswer = { answers += it })
        val peer = Peer(); val h = handshake(peer, responses.session(config)); h.connect()
        val gate = VoiceRtcMediaGate(peer, { true }) { h.captureReady }
        gate.start(false)
        h.configure({ started() }, { attachment.receive(it) }, linked = true)
        val pump = launch(start = CoroutineStart.UNDISPATCHED) { attachment.pump { sent += it; true } }
        fun receive(raw: String) = h.event(raw, true, { root, rejection -> attachment.receive(root, rejection) })
        fun response(type: String, id: String, item: JsonObject? = null,
            delegation: String = "d1", clientEvent: String? = null) = buildJsonObject {
            put("type", "response.event"); put("delegation_id", delegation)
            clientEvent?.let { put("client_event_id", it) }
            putJsonObject("event") {
                put("type", type)
                if (item != null) { put("response_id", id); put("item", item) }
                else putJsonObject("response") { put("id", id) }
            }
        }.toString()
        val tool = buildJsonObject {
            put("type", "function_call"); put("call_id", "f1")
            put("name", "list_servers"); put("arguments", "{}")
        }
        receive("""{"type":"session.input_transcript.delta","event_id":"input",
            "delta":"List saved servers","start_ms":100,"end_ms":200}""")
        receive("""{"type":"session.delegation.created","offset_ms":300,
            "delegation":{"id":"d1","type":"delegation","target":"responses","response_id":"r1"}}""")
        receive(response("response.output_item.done", "r1", tool))
        receive(response("response.completed", "r1")); runCurrent()
        assertEquals(1, executions); assertTrue(attachment.working.value)
        receive(event("session.paused")); runCurrent()
        assertEquals(VoiceLiveInferenceState(true, true), h.inferenceState)
        assertTrue(attachment.isCurrent); assertTrue(requireNotNull(toolInput).admissionCurrent())
        assertEquals(listOf(true), peer.capture)
        finish.complete(Unit); runCurrent()
        assertEquals(listOf("response.item.create", "response.create"),
            sent.single().map { it["type"]!!.jsonPrimitive.content })
        assertEquals(JsonPrimitive("f1"), sent.single().first()["item"]!!.jsonObject["call_id"])
        receive(response("response.output_item.done", "r1", tool))
        receive(response("response.completed", "r1")); runCurrent()
        assertEquals(1, executions); assertEquals(1, sent.size)
        val answer = buildJsonObject {
            put("type", "message"); put("id", "m1"); put("role", "assistant")
            putJsonArray("content") {
                add(buildJsonObject { put("type", "output_text"); put("text", "No saved servers") })
            }
        }
        receive(response("response.output_item.done", "r2", answer))
        receive(response("response.completed", "r2")); runCurrent()
        assertEquals("No saved servers", answers.single().text)
        assertEquals("d1", answers.single().requestId)
        assertEquals(VoiceLiveInferenceState(true, true), h.inferenceState)
        assertTrue(media.submitText(call, "typed_during_standby", "Thanks")); runCurrent()
        assertEquals(2, sent.size)
        assertEquals(listOf("response.item.create", "response.create"),
            sent.last().map { it["type"]!!.jsonPrimitive.content })
        assertEquals(listOf(true), peer.capture)
        val typedResponseEvent = sent.last().last()["event_id"]!!.jsonPrimitive.content
        receive(response("response.created", "typed_r1", delegation = "d2", clientEvent = typedResponseEvent))
        val typedAnswer = buildJsonObject {
            put("type", "message"); put("id", "typed_m1"); put("role", "assistant")
            putJsonArray("content") {
                add(buildJsonObject { put("type", "output_text"); put("text", "You're welcome.") })
            }
        }
        receive(response("response.output_item.done", "typed_r1", typedAnswer, delegation = "d2"))
        receive(response("response.completed", "typed_r1", delegation = "d2")); runCurrent()
        assertEquals("typed_during_standby", answers.last().typedItemId)
        assertEquals("You're welcome.", answers.last().text)
        assertEquals(VoiceLiveInferenceState(true, true), h.inferenceState)
        receive(event("session.resumed")); runCurrent()
        receive(response("response.completed", "typed_r1", delegation = "d2")); runCurrent()
        assertEquals(VoiceLiveInferenceState(false, true), h.inferenceState)
        assertEquals(2, sent.size)
        assertEquals(2, answers.size)
        assertEquals(listOf(true), peer.capture)
        media.close(); pump.join(); gate.close()
        assertEquals(listOf(true, false), peer.capture)
    }

    @Test fun trustedFirstResumeMakesCommandsReadyWithoutStartedAndRetainsGracefulClose() = runTest {
        val peer = Peer(); val h = handshake(peer)
        h.connect { VoiceTicket("webrtc", sdp = "answer", liveReceipt = receipt()) }
        val gate = VoiceRtcMediaGate(peer, { true }) { h.captureReady }
        gate.start(false)
        var confirmed = 0
        val close = VoiceRtcCloseHandshake(json) { confirmed++ }
        val resumed = event("session.resumed")
        assertEquals(VoiceRtcCloseHandshake.Message.FORWARD, close.receive(resumed, active = true))
        val states = mutableListOf<VoiceLiveInferenceState>()
        h.configure({ resumed }, {}, linked = true, inferenceState = { states += it })
        close.sessionReady()
        assertTrue(h.configured)
        assertEquals(listOf(VoiceLiveInferenceState(false, true)), states)
        var forwarded = 0
        h.event("""{"type":"response.event","event":{"type":"response.created","response":{"id":"r1"}}}""",
            true, { _, _ -> forwarded++ })
        assertEquals(1, forwarded)
        assertTrue(peer.sent.isEmpty())
        gate.close()
        var closeSends = 0
        close.close(liveEngine = true, channelOpen = true) {
            closeSends++
            close.receive(event("session.closed"), active = false)
            true
        }
        assertEquals(1, closeSends); assertEquals(1, confirmed)
        assertEquals(listOf(true, false), peer.capture)
    }

    @Test fun mismatchingReceiptCannotBindAnotherModelConfigOfferOrAnswer() = runTest {
        val altered = JsonObject(config + ("instructions" to JsonPrimitive("Different accepted request")))
        for (receipt in listOf(receipt(model = "gpt-live-1"), receipt(session = altered),
            receipt(offer = "another-offer"), receipt(answer = "another-answer"))) {
            val peer = Peer(); val h = handshake(peer)
            failure(VoiceFailure.Reason.PROTOCOL) {
                h.connect { VoiceTicket("webrtc", sdp = "answer", liveReceipt = receipt) }
            }
            assertFalse(h.configured); assertFalse(h.captureReady)
            assertEquals(0, peer.answers); assertTrue(peer.capture.isEmpty())
        }
    }

    @Test fun lateStartedMustStillMatchTheReceiptAfterResumedOnlyReadiness() = runTest {
        for (invalid in listOf(started(id = "another_session"), started(model = "gpt-live-1"),
            started(mode = "client"))) {
            val peer = Peer(); val h = handshake(peer)
            h.connect { VoiceTicket("webrtc", sdp = "answer", liveReceipt = receipt()) }
            h.configure({ event("session.resumed") }, {}, linked = true)
            h.event(started(), true, { _, _ -> })
            val failed = failure(VoiceFailure.Reason.PROTOCOL) {
                h.event(invalid, true, { _, _ -> fail("Wrong late session must not reach the native pump") })
            }
            assertEquals(VoiceStage.RTC_RECEIVE, failed.diagnostic.stage)
            assertTrue(peer.sent.isEmpty())
        }
    }
}
