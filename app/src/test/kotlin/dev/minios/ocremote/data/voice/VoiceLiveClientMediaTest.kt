package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.FixtureEngine
import dev.minios.ocremote.data.api.FixtureResponse
import dev.minios.ocremote.data.api.PermissionRequest
import dev.minios.ocremote.data.api.QuestionRequest
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocolRegistry
import dev.minios.ocremote.data.api.jsonBody
import dev.minios.ocremote.data.repository.ServerConnectionSnapshot
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceLiveClientMediaTest {
    private class Repository : VoiceDelegationRepository {
        var valid = true
        var pending = VoicePendingRequests()
        var result: VoiceCodingReply = VoiceCodingReply.Waiting
        var beforeAck: suspend () -> Unit = {}
        var beforeReply: () -> Unit = {}
        val admitted = mutableListOf<Triple<VoiceCodingTarget, String, String>>()
        val replies = mutableMapOf<String, VoiceCodingReply>()
        val idle = mutableListOf<Boolean>()
        override fun isCurrent(target: VoiceCodingTarget) = valid
        override suspend fun preflight(target: VoiceCodingTarget, requireIdle: Boolean) { idle += requireIdle }
        override suspend fun pending(target: VoiceCodingTarget) = pending
        override suspend fun admit(target: VoiceCodingTarget, promptId: String, text: String): VoicePromptAdmission {
            admitted += Triple(target, promptId, text); beforeAck()
            return VoicePromptAdmission(target.sessionId, promptId)
        }
        override suspend fun reply(target: VoiceCodingTarget, promptId: String): VoiceCodingReply {
            beforeReply(); return replies[promptId] ?: result
        }
    }
    private class Harness(val scope: TestScope, val reasoner: VoiceReasoningAgent = VoiceReasoningAgent {
        // Existing bridge regressions explicitly select a deterministic task-tool fixture.
        VoiceReasoningDecision.Delegate(it.utterance)
    }, val lazyCoding: Boolean = false) {
        val json = Json { ignoreUnknownKeys = true }
        val protocol = VoiceDelegationProtocol(json)
        val repository = Repository()
        val reports = mutableListOf<String>()
        var beforeClockRead: (() -> Unit)? = null
        val media = VoiceMediaCoordinator(scope, repository, protocol, timeoutMs = 20_000,
            pollMs = 10, now = { beforeClockRead?.invoke(); scope.testScheduler.currentTime }, report = { reports += it })
        val target = VoiceCodingTarget("selected-server", ServerConnection("https://coding.example", "Bearer CODING_ONLY"),
            ServerConnectionSnapshot(true, true, 1, 1), "ses_selected",
            VoiceCodingIdentity("/project", "prj_selected", 1, "coding-agent",
                 buildJsonObject { put("id", "coding-model"); put("providerID", "coding-provider") }))
        private val originalSession = dev.minios.ocremote.domain.model.Session(
            target.sessionId, projectId = "prj_selected", directory = "/project", serverId = target.serverId,
            time = dev.minios.ocremote.domain.model.Session.Time(1, 1))
        private val launch = dev.minios.ocremote.ui.screens.server.VoiceSessionLaunch(
            target.serverId, target.sessionId, "/project", null, 1, 0,
            sessionCreatedAt = 1, sessionProjectId = "prj_selected")
        private val launchGuard = dev.minios.ocremote.ui.screens.server.VoiceSessionGuard(launch)
        private var observedSession = originalSession
        private var locationRevision = 0L
        val call = VoiceCallIdentity("live-client-call", 1)
        var current = true
        val inputs = mutableListOf<VoiceDelegationInputEvent>()
        val sent = mutableListOf<JsonObject>()
        val errors = mutableListOf<VoiceFailure.Reason>()
        var sendAccepted = true
        var targetResolutions = 0
        var attachment = attach()
        val session = protocol.session(VoiceEngine.LIVE, voiceSession(VoiceEngine.LIVE, "Be concise."),
            voiceCodingContext(target, buildJsonObject { put("title", "Chosen session") }, emptyList())) { it === target }
        var channel: VoiceRtcChannelSpec? = null
        val peer = object : VoiceRtcPeer {
            override fun createEvents(spec: VoiceRtcChannelSpec) { channel = spec }
            override suspend fun offer() = "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n"
            override suspend fun answer(sdp: String) = Unit
            override suspend fun connected() = Unit
            override suspend fun eventsOpen() = Unit
            override fun send(event: JsonObject): Boolean = error("Live must not send Realtime session.update")
            override fun capture(enabled: Boolean) = Unit
            override fun remoteAudio(enabled: Boolean) = Unit
        }
        val handshake = VoiceRtcHandshake(peer, json, VoiceEngine.LIVE, VoiceRtcSignaling.BROKER_NEGOTIATED,
            "gpt-live-1", session, { current && attachment.isCurrent })
        private fun attach() = media.attach(call, if (lazyCoding) null else target, VoiceEngine.LIVE, "webrtc", { current },
            { inputs += it }, { error("Client metadata is not an invented end-voice command") }, reasoning = reasoner,
            resolveTarget = if (!lazyCoding) null else {
                {
                    targetResolutions++
                    if (!repository.valid) throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.TARGET_CHANGED)
                    target
                }
            }, codingCurrent = { !lazyCoding || launchGuard.check(listOf(observedSession), 1, locationRevision) == null })
        fun moveOriginalAwayAndBack() {
            observedSession = originalSession.copy(directory = "/moved")
            locationRevision++
            assertEquals(dev.minios.ocremote.ui.screens.server.VoiceCodingProblem.CHANGED,
                launchGuard.check(listOf(observedSession), 1, locationRevision))
            media.retireCoding()
            observedSession = originalSession
            locationRevision++
            assertNotNull(launchGuard.check(listOf(observedSession), 1, locationRevision))
        }
        fun rebind() { attachment = attach() }
        suspend fun configure(exchange: suspend (String) -> VoiceTicket = { VoiceTicket("webrtc", sdp = it) }) {
            handshake.connect(exchange)
            handshake.configure({ """{"type":"session.started","error":null}""" }, { attachment.receive(it) }, linked = true)
        }
        fun start() = scope.launch {
            try { attachment.pump { events -> sent += events; sendAccepted } }
            catch (error: VoiceFailure) { errors += error.reason }
        }
        fun receive(root: JsonObject) = handshake.event(root.toString(), true,
            { envelope, rejection -> attachment.receive(envelope, rejection) })
        fun transcript(id: String = "input-1", text: String = "Inspect this session.", start: Long = 100,
            end: Long = 200, user: Boolean = true) = receive(buildJsonObject {
            put("type", if (user) "session.input_transcript.delta" else "session.output_transcript.delta")
            put("event_id", id); put("delta", text); put("start_ms", start); put("end_ms", end)
        })
        fun delegation(id: String = "delegation-1", offset: Long = 300) = receive(buildJsonObject {
            put("type", "session.delegation.created"); put("event_id", "event-$id"); put("offset_ms", offset)
            putJsonObject("delegation") { put("id", id); put("type", "delegation"); put("target", "client") }
        })
        fun ack(id: String, thinking: Boolean = false) = receive(buildJsonObject {
            put("type", if (thinking) "session.thinking.appended" else "session.commentary.appended")
            put("client_event_id", id)
        })
        fun reject(id: String) = receive(buildJsonObject {
            put("type", "error")
            putJsonObject("error") {
                put("type", "invalid_request_error"); put("event_id", id); put("message", "PRIVATE_PROVIDER")
            }
        })
        fun close() = media.close()
    }

    @Test fun lateBackgroundResultAndViewChangeShareExistingLiveMediaPump() = runTest {
        val h = Harness(this, VoiceReasoningAgent { VoiceReasoningDecision.Answer("Hello") })
        val pump = h.start()
        runCurrent()
        val notice = VoiceBackgroundTaskNotice("app_" + "1".repeat(32), "selected-server",
            "ses_other", "completed", "Finished the work in ses_other")
        assertTrue(h.attachment.backgroundTaskNotice(notice))
        val view = VoiceAppLocationHub().apply {
            publish(VoiceAppPage.CHAT, VoiceViewedSession("selected-server", "ses_other", "/project", "Other"))
        }
        assertTrue(h.attachment.viewedSessionChanged(view.state.value))
        runCurrent()
        assertTrue(pump.isActive)
        assertTrue(h.errors.isEmpty())
        assertEquals(2, h.sent.size)
        assertEquals(listOf("session.commentary.append", "session.thinking.append"),
            h.sent.map { it["type"]!!.jsonPrimitive.content })
        assertEquals(JsonNull, h.sent.first()["delegation_id"])
        assertTrue(h.sent.first()["content"]!!.jsonPrimitive.content.contains("ses_other"))
        assertEquals(0, h.repository.admitted.size)
        h.close()
    }

    @Test fun verifiedHistoryUsesOnlyPassiveLiveContextAndDoesNotAdmitCoding() = runTest {
        val h = Harness(this, VoiceReasoningAgent { VoiceReasoningDecision.Answer("Still connected") })
        val pump = h.start()
        runCurrent()
        val view = VoiceAppLocationHub().apply {
            publish(VoiceAppPage.CHAT, VoiceViewedSession("selected-server", "ses_other", "/project", "Other"))
        }.state.value.copy(recentHistoryLoaded = true,
            recentMessagesNewestFirst = listOf(VoiceViewedMessage("assistant", "Read-only verified answer")))
        assertTrue(h.attachment.viewedSessionChanged(view))
        runCurrent()
        assertTrue(pump.isActive)
        assertTrue(h.errors.isEmpty())
        assertEquals(2, h.sent.size)
        assertTrue(h.sent[1]["content"]!!.jsonPrimitive.content.contains("Read-only verified answer"))
        assertEquals(0, h.repository.admitted.size)
        h.close()
    }

    @Test fun retiredLazyLaunchCannotReadmitAfterLocationAbaButOrdinaryReasoningStaysLive() = runTest {
        val h = Harness(this, VoiceReasoningAgent {
            if (it.utterance == "Hello") VoiceReasoningDecision.Answer("Phone reasoning still works")
            else VoiceReasoningDecision.Delegate(it.utterance)
        }, lazyCoding = true)
        h.repository.result = VoiceCodingReply.Final("First verified result")
        h.start(); h.transcript(); h.delegation(); runCurrent(); advanceTimeBy(750); runCurrent()
        assertEquals(1, h.repository.admitted.size)
        assertEquals(1, h.targetResolutions)
        h.moveOriginalAwayAndBack()
        assertTrue(h.repository.isCurrent(h.target)) // Repository identity alone still accepts this ABA.
        h.transcript("second-input", "Inspect again", 400, 500)
        h.delegation("second-delegation", 600); runCurrent(); advanceTimeBy(750); runCurrent()
        assertEquals(1, h.repository.admitted.size)
        assertEquals(1, h.targetResolutions)
        assertTrue(h.attachment.isCurrent)
        h.transcript("conversation", "Hello", 700, 800)
        h.delegation("ordinary", 900); runCurrent(); advanceTimeBy(750); runCurrent()
        assertTrue(h.sent.any { it["content"]?.jsonPrimitive?.content?.contains("Phone reasoning still works") == true })
        assertEquals(1, h.repository.admitted.size)
        assertTrue(h.errors.isEmpty())
        h.close()
    }

    @Test fun lazyLaunchRetirementDropsLateCodingResultWithoutEndingPhoneAudioOrReasoning() = runTest {
        val h = Harness(this, lazyCoding = true)
        h.repository.result = VoiceCodingReply.Final("STALE_CODING_RESULT")
        h.repository.beforeReply = {
            h.repository.beforeReply = {}
            h.moveOriginalAwayAndBack()
        }
        h.start(); h.transcript(); h.delegation(); runCurrent(); advanceTimeBy(750); runCurrent()
        assertEquals(1, h.repository.admitted.size)
        assertTrue(h.repository.isCurrent(h.target))
        assertTrue(h.sent.none { it.toString().contains("STALE_CODING_RESULT") })
        assertTrue(h.attachment.isCurrent)
        assertTrue(h.errors.isEmpty())
        h.close()
    }

    @Test fun phoneSubscriptionAnswerDoesNotResolveOrPreflightUnavailableOpenCodeTarget() = runTest {
        val h = Harness(this, VoiceReasoningAgent { VoiceReasoningDecision.Answer("Independent answer") }, lazyCoding = true)
        h.repository.valid = false
        h.start(); h.transcript(text = "Hello"); h.delegation(); runCurrent()
        advanceTimeBy(750); runCurrent()
        assertEquals(0, h.targetResolutions)
        assertTrue(h.repository.idle.isEmpty())
        assertTrue(h.repository.admitted.isEmpty())
        assertTrue(h.attachment.isCurrent)
        assertTrue(h.sent.single()["content"]!!.jsonPrimitive.content.contains("Independent answer"))
        assertEquals("delegation-1", h.sent.single()["delegation_id"]!!.jsonPrimitive.content)
        h.close()
    }

    @Test fun completedSubscriptionToolResolvesOriginalTargetAndOnlyFinalCodingResultReturnsToLive() = runTest {
        val adapter = PhoneSubscriptionReasoningApi(Json { ignoreUnknownKeys = true })
        try {
            val h = Harness(this, VoiceReasoningAgent {
                adapter.readStream(java.io.StringReader("""data: {"type":"response.completed","response":{"status":"completed","output":[{"type":"function_call","status":"completed","namespace":"voice","name":"delegate","call_id":"native-call","arguments":"{\"text\":\"Read the linked session only; do not change files\"}"}]}}

"""))
            }, lazyCoding = true)
            assertEquals(0, h.targetResolutions)
            h.start(); h.transcript(text = "Read the linked session; do not change files"); h.delegation(); runCurrent()
            advanceTimeBy(750); runCurrent()
            assertEquals(1, h.targetResolutions)
            assertEquals(1, h.repository.admitted.size)
            assertSame(h.target, h.repository.admitted.single().first)
            assertTrue(h.repository.admitted.single().third.contains("do not change files"))
            assertTrue(h.sent.isEmpty()) // Admission ACK is not a final coding result.
            h.repository.result = VoiceCodingReply.Final("Verified linked-session context; no files changed")
            advanceTimeBy(25); runCurrent()
            val append = h.sent.single()
            assertEquals("session.commentary.append", append["type"]!!.jsonPrimitive.content)
            assertEquals("delegation-1", append["delegation_id"]!!.jsonPrimitive.content)
            assertTrue(append["content"]!!.jsonPrimitive.content.contains("Verified linked-session context"))
            assertEquals(1, h.repository.admitted.size)
            h.close()
        } finally { adapter.close() }
    }

    @Test fun ordinaryReasoningAnswerNeverAdmitsCodingAndUsesExactOriginalAppendAck() = runTest {
        val h = Harness(this, VoiceReasoningAgent { VoiceReasoningDecision.Answer("Hello from reasoning") })
        h.start(); h.transcript(text = "Hello"); h.delegation(); runCurrent()
        advanceTimeBy(750); runCurrent()
        assertTrue(h.repository.admitted.isEmpty())
        assertTrue(h.sent.single()["content"]!!.jsonPrimitive.content.contains("Hello from reasoning"))
        assertFalse(h.sent.single()["content"]!!.jsonPrimitive.content.contains("Full details remain in coding chat"))
        assertEquals("delegation-1", h.sent.single()["delegation_id"]!!.jsonPrimitive.content)
        h.ack(h.sent.single()["event_id"]!!.jsonPrimitive.content); runCurrent()
        assertEquals(mapOf(VoiceLiveClientCoordinator.Phase.ACCEPTED to 1), h.attachment.clientPhases())
        h.close()
    }

    @Test fun reasoningDoesNotBlockNewSpeechAndLateUnadmittedToolCannotExecute() = runTest {
        val complete = CompletableDeferred<Unit>()
        var cancelled = false
        val h = Harness(this, VoiceReasoningAgent {
            try { complete.await(); VoiceReasoningDecision.Delegate("stale task") }
            finally { cancelled = true }
        })
        h.start(); h.transcript(); h.delegation(); runCurrent(); advanceTimeBy(750); runCurrent()
        h.transcript("new", "Wait, do not execute.", 400, 500); runCurrent()
        complete.complete(Unit); runCurrent()
        assertTrue(h.repository.admitted.isEmpty()); assertTrue(h.sent.isEmpty())
        assertTrue(cancelled); h.close()
    }

    @Test fun closingMediaCancelsReasoningAndFailureNeverAutoAdmitsCoding() = runTest {
        var cancelled = false
        val h = Harness(this, VoiceReasoningAgent {
            try { awaitCancellation() } finally { cancelled = true }
        })
        h.start(); h.transcript(); h.delegation(); runCurrent(); advanceTimeBy(750); runCurrent()
        h.close(); runCurrent()
        assertTrue(cancelled); assertTrue(h.repository.admitted.isEmpty())
        val failed = Harness(this, VoiceReasoningAgent { error("PRIVATE_ERROR") })
        failed.start(); failed.transcript(); failed.delegation(); runCurrent(); advanceTimeBy(750); runCurrent()
        assertTrue(failed.repository.admitted.isEmpty())
        assertTrue(failed.sent.single()["content"]!!.jsonPrimitive.content.contains("Do not claim completion"))
        assertTrue(failed.reports.none { it.contains("PRIVATE_ERROR") }); failed.close()
    }

    @Test fun missingReasoningConfigurationFailsClosedWithoutAutomaticCodingFallback() = runTest {
        val h = Harness(this)
        try {
            h.media.attach(h.call, h.target, VoiceEngine.LIVE, "webrtc", { true }, {}, {})
            fail("A Live call requires an explicit reasoning route")
        } catch (e: VoiceFailure) { assertEquals(VoiceFailure.Reason.UNSUPPORTED, e.reason) }
        assertTrue(h.repository.admitted.isEmpty()); h.close()
    }

    @Test fun moreThanEightSlowRequestsPreserveExistingWorkAndRejectOverflowWithoutEndingCall() = runTest {
        var calls = 0
        var cancelled = 0
        val h = Harness(this, VoiceReasoningAgent {
            calls++
            try { awaitCancellation() } finally { cancelled++ }
        })
        h.start()
        repeat(12) { index ->
            val start = 100L + index * 400
            h.transcript("input-$index", "Question $index", start, start + 100)
            h.delegation("delegation-$index", start + 200)
            runCurrent(); advanceTimeBy(750); runCurrent()
            assertTrue(h.errors.isEmpty())
            assertTrue(h.attachment.isCurrent)
        }
        assertEquals(8, calls)
        assertEquals(0, cancelled)
        assertTrue(h.repository.admitted.isEmpty())
        assertEquals(4, h.sent.size)
        assertTrue(h.sent.all { it.toString().contains("not submitted") })
        h.close(); runCurrent()
        assertEquals(8, cancelled)
    }

    @Test fun queuedReasoningSupersededBeforeActorDispatchNeverCallsBackend() = runTest {
        var calls = 0
        val h = Harness(this, VoiceReasoningAgent { calls++; VoiceReasoningDecision.Delegate("must not execute") })
        h.start(); h.transcript(); h.delegation(); runCurrent()
        // Inject Raw while the settled tick is running, before it appends Reason to the queue.
        // This is not a pre-settle supersession: Reason is enqueued behind Raw and must be skipped.
        h.beforeClockRead = {
            if (testScheduler.currentTime >= 500) {
                h.beforeClockRead = null
                h.transcript("new", "Wait", 400, 500)
            }
        }
        advanceTimeBy(750); runCurrent()
        assertEquals(0, calls)
        assertTrue(h.repository.admitted.isEmpty()); assertTrue(h.sent.isEmpty())
        h.close()
    }

    @Test fun cancellationIgnoringLateReasonerCompletionCannotEmitAnswerOrInvokeTool() = runTest {
        for (delegate in listOf(false, true)) {
            val release = CompletableDeferred<Unit>()
            val h = Harness(this, VoiceReasoningAgent {
                withContext(NonCancellable) { release.await() }
                if (delegate) VoiceReasoningDecision.Delegate("stale task") else VoiceReasoningDecision.Answer("stale answer")
            })
            h.start(); h.transcript(); h.delegation(); runCurrent(); advanceTimeBy(750); runCurrent()
            h.media.close(); runCurrent()
            release.complete(Unit); runCurrent()
            assertTrue(h.repository.admitted.isEmpty()); assertTrue(h.sent.isEmpty())
            h.close()
        }
    }

    @Test fun newSpeechDoesNotCancelAlreadyAdmittedCodingOrReplayItsTask() = runTest {
        val h = Harness(this, VoiceReasoningAgent { VoiceReasoningDecision.Delegate("Inspect only") })
        h.start(); h.transcript(); h.delegation(); runCurrent(); advanceTimeBy(750); runCurrent()
        assertEquals(1, h.repository.admitted.size)
        h.transcript("new", "Another question", 400, 500); runCurrent()
        h.repository.result = VoiceCodingReply.Final("Verified result")
        advanceTimeBy(25); runCurrent()
        assertEquals(1, h.repository.admitted.size)
        assertEquals("session.commentary.append", h.sent.single()["type"]!!.jsonPrimitive.content)
        assertEquals("delegation-1", h.sent.single()["delegation_id"]!!.jsonPrimitive.content)
        h.close()
    }

    @Test fun brokerHandshakeReceivesClientModeAndSelectedAudioModelWithoutAuxiliaryModelOrPhoneKey() = runTest {
        ServerProtocolRegistry.clear()
        val h = Harness(this)
        val fixture = FixtureEngine { request ->
            assertEquals("broker.example", request.url.host)
            assertEquals("Bearer BROKER_ONLY", request.headers["Authorization"])
            when (request.url.encodedPath) {
                "/api/info" -> FixtureResponse("""{"version":"2.2.5"}""")
                "/api/experimental/voice/session" -> {
                    val body = request.jsonBody(h.json)
                    assertEquals(JsonPrimitive("gpt-live-1"), body["model"])
                    assertEquals(h.session, body["session"])
                    assertEquals(buildJsonObject { put("type", "client") }, body["session"]!!.jsonObject["delegation"])
                    assertEquals(JsonPrimitive(4), body["transport"]!!.jsonObject["dcid"])
                    assertFalse(body.toString().contains("gpt-6.1-sol"))
                    assertNull(body["session"]!!.jsonObject["tools"])
                    FixtureResponse("""{"data":{"transport":{"type":"webrtc","sdp":"v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n"}}}""")
                }
                else -> error("No Responses/provider/account endpoint permitted")
            }
        }
        VoiceApi(h.json, voiceEngineFactory(fixture)).use { api ->
            h.configure { api.session(ServerConnection("https://broker.example", "Bearer BROKER_ONLY"),
                "gpt-live-1", h.session, "webrtc", it) { true } }
        }
        assertTrue(h.handshake.configured)
        assertTrue(h.channel!!.negotiated); assertEquals(4, h.channel!!.id)
        assertEquals(2, fixture.requests.size); h.close()
    }

    @Test fun actualSerializedPumpSettlesMetadataAndAdmitsExactlyOnceAtExistingTarget() = runTest {
        val h = Harness(this); h.configure(); h.start(); h.transcript(); h.delegation(); runCurrent()
        advanceTimeBy(499); runCurrent(); assertTrue(h.repository.admitted.isEmpty())
        advanceTimeBy(251); runCurrent()
        assertSame(h.target, h.repository.admitted.single().first)
        assertTrue(h.repository.admitted.single().third.contains("Inspect this session."))
        assertFalse(h.repository.idle.any { it }); assertTrue(h.sent.isEmpty())
        h.delegation(); runCurrent()
        assertEquals(1, h.repository.admitted.size)
        h.repository.result = VoiceCodingReply.Final("Verified result " + "漢🙂".repeat(1000))
        advanceTimeBy(11); runCurrent()
        assertTrue(h.sent.size > 1)
        h.sent.forEach { event ->
            assertEquals("session.commentary.append", event["type"]!!.jsonPrimitive.content)
            assertEquals("delegation-1", event["delegation_id"]!!.jsonPrimitive.content)
            assertTrue(event["content"]!!.jsonPrimitive.content.toByteArray().size <= 480)
        }
        val joined = h.sent.joinToString("") { it["content"]!!.jsonPrimitive.content.substringAfter("\n").substringBeforeLast("\nFull details") }
        assertTrue(joined.contains("漢🙂".repeat(1000)))
        h.close()
    }

    @Test fun metadataOrAssistantSpeechAloneCannotAdmitWorkAndNoFinalEventIsInvented() = runTest {
        val h = Harness(this); h.start(); h.transcript(user = false); h.delegation(); runCurrent()
        advanceTimeBy(3250); runCurrent()
        assertTrue(h.repository.admitted.isEmpty())
        assertTrue(h.sent.single()["content"]!!.jsonPrimitive.content.contains("No coding request was submitted"))
        assertFalse(h.sent.any { it["type"] == JsonPrimitive("response.create") }); h.close()
    }

    @Test fun lateTranscriptDeltasReachPumpWithoutAssumingProviderFinalTurn() = runTest {
        val h = Harness(this); h.start(); h.delegation(offset = 1000); runCurrent(); advanceTimeBy(200)
        h.transcript(text = "Inspect ", start = 100, end = 400); runCurrent()
        advanceTimeBy(400); h.transcript("late", "the tests.", 400, 900); runCurrent()
        advanceTimeBy(750); runCurrent()
        assertTrue(h.repository.admitted.single().third.contains("Inspect the tests."))
        h.delegation(offset = 1000); runCurrent(); assertEquals(1, h.repository.admitted.size); h.close()
    }

    @Test fun explicitPermissionAndQuestionUiRemainNonterminalUntilExistingControlsReply() = runTest {
        for (permission in listOf(true, false)) {
            val h = Harness(this); h.start(); h.transcript(); h.delegation(); runCurrent()
            advanceTimeBy(750); runCurrent()
            h.repository.pending = if (permission) VoicePendingRequests(permissions = listOf(PermissionRequest("p", "ses_selected", "shell")))
                else VoicePendingRequests(questions = listOf(QuestionRequest("q", "ses_selected", emptyList())))
            advanceTimeBy(11); runCurrent()
            assertEquals("selected-server", h.inputs.single().serverId)
            assertFalse(h.inputs.single().requests.isEmpty); assertTrue(h.sent.isEmpty())
            assertEquals(VoiceDelegationPhase.WAITING_FOR_INPUT, h.media.state.value.requests.single().phase)
            h.repository.pending = VoicePendingRequests(); h.repository.result = VoiceCodingReply.Final("After explicit input")
            advanceTimeBy(11); runCurrent()
            assertTrue(h.inputs.last().requests.isEmpty); assertEquals(1, h.repository.admitted.size)
            assertTrue(h.sent.single()["content"]!!.jsonPrimitive.content.contains("After explicit input")); h.close()
        }
    }

    @Test fun newUserFollowupSteersSameTargetAndCompletedResultsRemainSpeakable() = runTest {
        val h = Harness(this); h.start(); h.transcript(); h.delegation(); runCurrent(); advanceTimeBy(750); runCurrent()
        h.transcript("next", "Also inspect tests.", 400, 500); h.delegation("delegation-2", 600); runCurrent()
        advanceTimeBy(750); runCurrent()
        assertEquals(2, h.repository.admitted.size); assertTrue(h.repository.admitted.all { it.first === h.target })
        h.repository.admitted.forEach { h.repository.replies[it.second] = VoiceCodingReply.Final("Verified ${it.second}") }
        advanceTimeBy(11); runCurrent()
        assertEquals(listOf("session.commentary.append", "session.commentary.append"), h.sent.map { it["type"]!!.jsonPrimitive.content })
        assertEquals(listOf("delegation-1", "delegation-2"), h.sent.map { it["delegation_id"]!!.jsonPrimitive.content })
        assertFalse(h.sent.any { it["type"] == JsonPrimitive("response.cancel") }); h.close()
    }

    @Test fun actorTicksAckDeadlineWithoutProviderEventsAndLateExactAckDoesNotResend() = runTest {
        val h = Harness(this); h.repository.result = VoiceCodingReply.Final("Verified")
        h.start(); h.transcript(); h.delegation(); runCurrent(); advanceTimeBy(750); runCurrent()
        val id = h.sent.single()["event_id"]!!.jsonPrimitive.content
        h.ack("wrong"); runCurrent()
        assertEquals(mapOf(VoiceLiveClientCoordinator.Phase.SENT to 1), h.attachment.clientPhases())
        advanceTimeBy(8500); runCurrent()
        assertEquals(mapOf(VoiceLiveClientCoordinator.Phase.UNCERTAIN to 1), h.attachment.clientPhases())
        h.ack(id); runCurrent()
        assertEquals(mapOf(VoiceLiveClientCoordinator.Phase.ACCEPTED to 1), h.attachment.clientPhases())
        assertEquals(1, h.sent.size); assertEquals(1, h.repository.admitted.size); h.close()
    }

    @Test fun correlatedAppendRejectionCannotRetireOrReplayAnotherDelegation() = runTest {
        val h = Harness(this); h.repository.result = VoiceCodingReply.Final("Verified")
        h.start(); h.transcript(); h.delegation(); runCurrent(); advanceTimeBy(750); runCurrent()
        h.reject("wrong"); runCurrent()
        assertEquals(mapOf(VoiceLiveClientCoordinator.Phase.SENT to 1), h.attachment.clientPhases())
        h.reject(h.sent.single()["event_id"]!!.jsonPrimitive.content); runCurrent()
        assertEquals(mapOf(VoiceLiveClientCoordinator.Phase.REJECTED to 1), h.attachment.clientPhases())
        h.delegation(); advanceTimeBy(8500); runCurrent()
        assertEquals(1, h.sent.size); assertEquals(1, h.repository.admitted.size)
        assertTrue(h.reports.none { it.contains("PRIVATE_PROVIDER") }); h.close()
    }

    @Test fun closeInvalidatesObservationAndPendingUiButNeverAbortsAdmittedCoding() = runTest {
        val h = Harness(this); h.start(); h.transcript(); h.delegation(); runCurrent(); advanceTimeBy(750); runCurrent()
        h.repository.pending = VoicePendingRequests(permissions = listOf(PermissionRequest("p", "ses_selected", "shell")))
        advanceTimeBy(11); runCurrent(); assertFalse(h.inputs.last().requests.isEmpty)
        h.close(); runCurrent()
        assertTrue(h.inputs.last().requests.isEmpty)
        assertTrue(h.media.state.value.requests.single().admitted)
        assertEquals(VoiceDelegationPhase.CANCELLED, h.media.state.value.requests.single().phase)
        h.repository.result = VoiceCodingReply.Final("Late result remains in chat")
        advanceTimeBy(20_001); runCurrent(); assertTrue(h.sent.isEmpty())
        assertEquals(1, h.repository.admitted.size)
    }

    @Test fun targetExpiryWithoutIncomingFramesClosesWithinClientTickAndClearsUi() = runTest {
        val h = Harness(this); val owner = h.start(); h.transcript(); h.delegation(); runCurrent()
        advanceTimeBy(750); runCurrent()
        h.repository.pending = VoicePendingRequests(permissions = listOf(PermissionRequest("p", "ses_selected", "shell")))
        advanceTimeBy(11); runCurrent(); h.repository.valid = false
        advanceTimeBy(251); runCurrent()
        assertTrue(owner.isCompleted); assertTrue(h.inputs.last().requests.isEmpty)
        assertEquals(listOf(VoiceFailure.Reason.CONNECTION), h.errors); assertTrue(h.sent.isEmpty())
    }

    @Test fun unexpectedResponsesModeFailsExplicitlyBeforeAdmissionWithNoBackendFallback() = runTest {
        val h = Harness(this); h.start()
        h.attachment.receive(buildJsonObject { put("type", "response.event"); putJsonObject("event") { put("type", "response.created") } })
        runCurrent()
        assertEquals(listOf(VoiceFailure.Reason.UNSUPPORTED), h.errors)
        assertTrue(h.repository.admitted.isEmpty()); assertTrue(h.sent.isEmpty())
        try {
            h.handshake.event("""{"type":"session.delegation.created"}""", false, { _, _ -> fail("No standalone coding target") })
            fail("Unsupported standalone delegation")
        } catch (_: CancellationException) {
            // The previous generation is already closed; the separate standalone check is below.
        } catch (error: VoiceFailure) { assertEquals(VoiceFailure.Reason.UNSUPPORTED, error.reason) }
        h.close()
        val standalone = VoiceRtcHandshake(h.peer, h.json, VoiceEngine.LIVE, VoiceRtcSignaling.BROKER_NEGOTIATED,
            "gpt-live-1", voiceSession(VoiceEngine.LIVE, ""), { true })
        try { standalone.event("""{"type":"session.delegation.created"}""", false, { _, _ -> fail() }); fail() }
        catch (error: VoiceFailure) { assertEquals(VoiceFailure.Reason.UNSUPPORTED, error.reason) }
    }

    @Test fun failedAppendSendIsSpentAndCannotBeReadmittedAfterGenerationRebind() = runTest {
        val h = Harness(this); h.repository.result = VoiceCodingReply.Final("Verified"); h.sendAccepted = false
        h.start(); h.transcript(); h.delegation(); runCurrent(); advanceTimeBy(750); runCurrent()
        assertEquals(1, h.sent.size); assertFalse(h.attachment.isCurrent)
        h.rebind(); h.sendAccepted = true; h.start(); h.transcript(); h.delegation(); runCurrent()
        advanceTimeBy(750); runCurrent()
        assertEquals(1, h.repository.admitted.size); assertEquals(1, h.sent.size); h.close()
    }

    @Test fun delayedConsumedFrontierOverlapNeverReadmitsPartialOrDuplicatedTaskThroughActor() = runTest {
        val h = Harness(this); h.start()
        h.transcript(text = "Original task.", start = 100, end = 900); h.delegation("first", 1000); runCurrent()
        advanceTimeBy(750); runCurrent(); assertEquals(1, h.repository.admitted.size)
        h.transcript("overlap", "Partial replay.", 900, 1200); h.delegation("second", 1300); runCurrent()
        advanceTimeBy(3250); runCurrent()
        assertEquals(1, h.repository.admitted.size)
        assertEquals("second", h.sent.single()["delegation_id"]!!.jsonPrimitive.content)
        assertTrue(h.sent.single()["content"]!!.jsonPrimitive.content.contains("No coding request was submitted"))
        h.close()
    }

    @Test fun longPauseCannotTurnEarlierDoNotExecuteConstraintIntoAnExecutableSuffix() = runTest {
        var interpreted = 0
        val h = Harness(this, VoiceReasoningAgent { input ->
            // The selected assistant, rather than elapsed silence, interprets the complete request.
            // This fixture's semantic decision is explicit; no echo-to-tool model is used here.
            assertEquals("Only explain; do not execute delete generated files.", input.utterance)
            assertEquals(2, input.conversation.count { it.user })
            interpreted++
            VoiceReasoningDecision.Answer("No coding request was submitted; explanation only.")
        }); h.start()
        h.transcript(text = "Only explain; do not execute ", start = 100, end = 500)
        h.transcript("suffix", "delete generated files.", 2200, 2500); h.delegation(offset = 2600); runCurrent()
        advanceTimeBy(750); runCurrent()
        assertTrue(h.repository.admitted.isEmpty())
        assertTrue(h.sent.single()["content"]!!.jsonPrimitive.content.contains("No coding request was submitted"))
        assertEquals(1, interpreted)
        h.close()
    }

    @Test fun exactConsumedFrontierEqualityAndDisjointRangesRemainFreshActorRequests() = runTest {
        for (start in listOf(1000L, 1100L)) {
            val h = Harness(this); h.start()
            h.transcript(text = "Original task.", start = 100, end = 900); h.delegation("first", 1000); runCurrent()
            advanceTimeBy(750); runCurrent()
            h.transcript("fresh", "New task.", start, 1200); h.delegation("second", 1300); runCurrent()
            advanceTimeBy(750); runCurrent()
            assertEquals(2, h.repository.admitted.size)
            assertEquals("New task.", h.repository.admitted.last().third)
            h.close()
        }
    }
}
