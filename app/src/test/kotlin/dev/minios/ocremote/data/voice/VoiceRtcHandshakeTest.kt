package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.FixtureEngine
import dev.minios.ocremote.data.api.FixtureResponse
import dev.minios.ocremote.data.api.jsonBody
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceRtcHandshakeTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val model = "gpt-realtime-2.1"
    private val now = 2_000_000_000_000L
    private val offer = "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n"
    private val answer = offer + "a=setup:active\r\n"
    private val session = VoiceDelegationProtocol(json).session(VoiceEngine.REALTIME,
        voiceRealtimeRtcSession(voiceSession(VoiceEngine.REALTIME, "Selected session only")))

    private inner class Peer : VoiceRtcPeer {
        val order = mutableListOf<String>()
        val sent = mutableListOf<JsonObject>()
        val capture = mutableListOf<Boolean>()
        val remote = mutableListOf<Boolean>()
        var spec: VoiceRtcChannelSpec? = null
        var canSend = true
        var offerAction: suspend () -> String = { offer }
        var connectedAction: suspend () -> Unit = {}
        var openAction: suspend () -> Unit = {}
        override fun createEvents(spec: VoiceRtcChannelSpec) { this.spec = spec; order += "channel" }
        override suspend fun offer(): String { order += "offer"; return offerAction() }
        override suspend fun answer(sdp: String) { assertEquals(answer, sdp); order += "answer" }
        override suspend fun connected() { order += "connected"; connectedAction() }
        override suspend fun eventsOpen() { order += "open"; openAction() }
        override fun send(event: JsonObject): Boolean { sent += event; order += "send"; return canSend }
        override fun capture(enabled: Boolean) { capture += enabled }
        override fun remoteAudio(enabled: Boolean) { remote += enabled }
    }

    private fun handshake(peer: Peer, selected: String = model, config: JsonObject = session,
        current: () -> Boolean = { true }) =
        VoiceRtcHandshake(peer, json, VoiceEngine.REALTIME, VoiceRtcSignaling.OPENAI_REALTIME,
            selected, config, current)

    private fun updated(selected: String = model, config: JsonObject = session) = buildJsonObject {
        put("type", "session.updated")
        put("session", JsonObject(config + ("model" to JsonPrimitive(selected))))
    }.toString()

    private suspend fun failure(reason: VoiceFailure.Reason, action: suspend () -> Unit): VoiceFailure {
        try { action() }
        catch (e: VoiceFailure) { assertEquals(reason, e.reason); return e }
        throw AssertionError("Expected failure")
    }

    @Test fun directAndBrokerProduceDifferentActualNativeDataChannelInit() {
        val direct = VoiceRtcSignaling.OPENAI_REALTIME.channelSpec()
        val broker = VoiceRtcSignaling.BROKER_NEGOTIATED.channelSpec()
        assertEquals("oai-events", direct.label)
        assertNull(direct.id)
        voiceRtcChannelInit(direct).let {
            assertFalse(it.negotiated); assertEquals(-1, it.id); assertTrue(it.ordered)
        }
        voiceRtcChannelInit(broker).let {
            assertTrue(it.negotiated); assertEquals(4, it.id); assertTrue(it.ordered)
        }
    }

    @Test fun productionDispatchThroughHandshakeAndHttpBindsEverySelectedModelWithoutSocketOrBroker() = runTest {
        for (selected in OpenAiPhoneVoiceApi.REALTIME_MODELS) {
            val peer = Peer()
            var socketAllocations = 0
            val forbiddenBroker = FixtureEngine { error("Phone route must not contact broker") }
            val http = FixtureEngine { request ->
                assertEquals(HttpMethod.Post, request.method)
                assertEquals("https", request.url.protocol.name)
                assertEquals("api.openai.com", request.url.host)
                assertTrue(request.url.parameters.isEmpty())
                assertNull(request.headers["Cookie"])
                assertNull(request.headers["x-opencode-directory"])
                when (request.url.encodedPath) {
                    "/v1/realtime/client_secrets" -> {
                        assertEquals("Bearer sk_FIXTURE", request.headers[HttpHeaders.Authorization])
                        val config = request.jsonBody(json)["session"]!!.jsonObject
                        assertEquals(JsonObject(session + ("model" to JsonPrimitive(selected))), config)
                        FixtureResponse("""{"value":"ek_FIXTURE","expires_at":2000000060,
                            "session":{"id":"sess_fixture","type":"realtime","model":"$selected"}}""")
                    }
                    "/v1/realtime/calls" -> {
                        assertEquals("Bearer ek_FIXTURE", request.headers[HttpHeaders.Authorization])
                        assertEquals("application/sdp", request.body.contentType.toString())
                        assertEquals(offer, (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString())
                        FixtureResponse(answer, 201, headersOf(HttpHeaders.ContentType, "application/sdp"))
                    }
                    else -> error("No other endpoint or fallback")
                }
            }
            VoiceApi(json, voiceEngineFactory(forbiddenBroker)).use { broker ->
                OpenAiPhoneVoiceApi(json, voiceEngineFactory(http)) { now }.use { phone ->
                    PhoneVoiceKey.fromUserInput("sk_FIXTURE".toCharArray()).use { key ->
                        val credentials = VoiceCredentialApi(broker, phone)
                        voiceMediaPlan(VoiceCredentialSource.PHONE_OPENAI_KEY, selected, "webrtc").dispatch(
                            rtc = { profile ->
                                assertEquals(VoiceRtcSignaling.OPENAI_REALTIME, profile)
                                val handshake = handshake(peer, selected)
                                val gate = VoiceRtcMediaGate(peer, { true }) { handshake.configured }
                                handshake.connect { sdp ->
                                    peer.order += "exchange"
                                    credentials.session(VoiceCredentialRoute.PhoneOpenAi(key), selected, session,
                                        "webrtc", sdp) { true }
                                }
                                assertFalse(handshake.configured)
                                assertTrue(peer.capture.isEmpty())
                                handshake.configure({ updated(selected) }, {})
                                assertEquals(voiceSetup(VoiceEngine.REALTIME, selected, session), peer.sent.single())
                                assertNull(peer.sent.single()["session"]!!.jsonObject["model"])
                                gate.start(false)
                                assertEquals(listOf(true), peer.capture)
                                gate.close()
                            },
                            socket = { socketAllocations++; error("Would allocate socket/PCM") },
                        )
                        assertEquals(0, socketAllocations)
                        assertTrue(forbiddenBroker.requests.isEmpty())
                        assertEquals(2, http.requests.size)
                        assertEquals(listOf("channel", "offer", "exchange", "answer", "connected", "open", "send"), peer.order)
                    }
                }
            }
        }
    }

    @Test fun unsupportedPhoneRoutesFailBeforeAnyMediaDispatch() = runTest {
        for ((selected, transport) in listOf(model to "websocket", "gpt-live-unsupported" to "webrtc",
            "grok-voice-3.0" to "websocket", "gpt-realtime-invented" to "webrtc")) {
            failure(VoiceFailure.Reason.UNSUPPORTED) {
                voiceMediaPlan(VoiceCredentialSource.PHONE_OPENAI_KEY, selected, transport)
                    .dispatch({ error("No RTC") }, { error("No socket") })
            }
        }
    }

    @Test fun otherProviderSocketAndBrokerRtcRoutesRemainExplicit() = runTest {
        for (selected in listOf("grok-voice-3.0", "gemini-3.8-live", model)) {
            var sockets = 0
            voiceMediaPlan(VoiceCredentialSource.SERVER_BROKER, selected, "websocket")
                .dispatch({ error("No RTC fallback") }, { sockets++ })
            assertEquals(1, sockets)
        }
        assertEquals(VoiceMediaPlan.Rtc(VoiceRtcSignaling.BROKER_NEGOTIATED),
            voiceMediaPlan(VoiceCredentialSource.SERVER_BROKER, "gpt-live-1", "webrtc"))
    }

    @Test fun connectionAndChannelOpenMustBothFinishBeforeSetup() = runTest {
        val connected = CompletableDeferred<Unit>()
        val open = CompletableDeferred<Unit>()
        val peer = Peer().apply { connectedAction = { connected.await() }; openAction = { open.await() } }
        val h = handshake(peer)
        val job = launch { h.connect { VoiceTicket("webrtc", sdp = answer) }; h.configure({ updated() }, {}) }
        runCurrent()
        assertTrue(peer.sent.isEmpty())
        connected.complete(Unit); runCurrent()
        assertTrue(peer.sent.isEmpty())
        open.complete(Unit); runCurrent()
        assertTrue(h.configured); assertTrue(job.isCompleted)
    }

    @Test fun sessionCreatedDoesNotEnableMediaOrDeclareReadiness() = runTest {
        val peer = Peer()
        val h = handshake(peer)
        val frames = Channel<String>(2)
        val gate = VoiceRtcMediaGate(peer, { true }) { h.configured }
        h.connect { VoiceTicket("webrtc", sdp = answer) }
        val job = launch { h.configure({ frames.receive() }, {}); gate.start(true) }
        frames.send("""{"type":"session.created"}"""); runCurrent()
        assertFalse(h.configured); assertTrue(peer.capture.isEmpty())
        frames.send(updated()); runCurrent()
        assertTrue(h.configured); assertTrue(job.isCompleted)
        assertEquals(listOf(false), peer.capture)
        assertEquals(listOf(true), peer.remote)
    }

    @Test fun wrongModelTypeMissingOrChangedToolsCannotPassReadiness() = runTest {
        val malformed = listOf(
            updated("gpt-realtime-mini"),
            updated(config = JsonObject(session + ("type" to JsonPrimitive("transcription")))),
            updated(config = JsonObject(session - "tools")),
            updated(config = JsonObject(session + ("tools" to JsonArray(emptyList())))),
            """{"type":"session.updated"}""",
            updated(config = JsonObject(session + ("tools" to buildJsonArray {
                add(buildJsonObject { put("type", "function"); put("name", "delegate") })
                add(buildJsonObject { put("type", "function"); put("name", "delegate") })
            }))),
        )
        for (raw in malformed) {
            val peer = Peer()
            val h = handshake(peer)
            h.connect { VoiceTicket("webrtc", sdp = answer) }
            failure(VoiceFailure.Reason.PROTOCOL) { h.configure({ raw }, {}) }
            assertFalse(h.configured); assertTrue(peer.capture.isEmpty())
        }
    }

    @Test fun setupSendAndProviderErrorsFailWithoutEnablingMedia() = runTest {
        val peer = Peer().apply { canSend = false }
        val h = handshake(peer)
        failure(VoiceFailure.Reason.CONNECTION) { h.configure({ error("No receive after failed send") }, {}) }
        peer.canSend = true
        val rejected = failure(VoiceFailure.Reason.CONNECTION) {
            h.configure({ """{"type":"error","error":{"type":"authentication_error","code":"invalid_api_key"}}""" }, {})
        }
        assertEquals(VoiceFault.AUTH, rejected.diagnostic.fault)
        assertEquals("invalid_api_key", rejected.diagnostic.providerCode)
        assertEquals(VoiceStage.RTC_SETUP, rejected.diagnostic.stage)
        assertFalse(h.configured); assertTrue(peer.capture.isEmpty())
    }

    @Test fun brokerLiveKeepsNegotiatedIdAndSessionStartedWithoutRealtimeUpdate() = runTest {
        val peer = Peer()
        val h = VoiceRtcHandshake(peer, json, VoiceEngine.LIVE, VoiceRtcSignaling.BROKER_NEGOTIATED,
            "gpt-live-1", voiceSession(VoiceEngine.LIVE, ""), { true })
        h.connect { VoiceTicket("webrtc", sdp = answer) }
        h.configure({ """{"type":"session.started","error":null}""" }, {})
        assertTrue(h.configured)
        assertTrue(peer.sent.isEmpty())
        assertEquals(4, peer.spec!!.id)
        assertTrue(peer.spec!!.negotiated)
    }

    @Test fun unvalidatedDirectSessionCannotDispatchEarlyToolOrResponseIntoCoding() = runTest {
        val peer = Peer()
        val h = handshake(peer)
        failure(VoiceFailure.Reason.PROTOCOL) {
            h.configure({ """{"type":"response.created","response":{"id":"early"}}""" },
                { fail("Must not reach linked coordinator before configuration validation") })
        }
        assertFalse(h.configured)
    }

    @Test fun staleLateOfferNeverMintsCredential() = runTest {
        var current = true
        val peer = Peer().apply { offerAction = { current = false; offer } }
        try { handshake(peer, current = { current }).connect { error("No token request") }; fail("Expected stale") }
        catch (_: CancellationException) { }
        assertEquals(listOf("channel", "offer"), peer.order)
    }

    @Test fun staleLateExchangeNeverAppliesRemoteAnswer() = runTest {
        var current = true
        val peer = Peer()
        try {
            handshake(peer, current = { current }).connect { current = false; VoiceTicket("webrtc", sdp = answer) }
            fail("Expected stale")
        } catch (_: CancellationException) { }
        assertEquals(listOf("channel", "offer"), peer.order)
    }

    @Test fun cancelledNoncancellableExchangeCannotApplyLateAnswer() = runTest {
        val result = CompletableDeferred<Unit>()
        val peer = Peer()
        val job = launch {
            handshake(peer).connect {
                withContext(NonCancellable) { result.await(); VoiceTicket("webrtc", sdp = answer) }
            }
        }
        runCurrent(); job.cancel(); result.complete(Unit); job.join()
        assertEquals(listOf("channel", "offer"), peer.order)
        assertTrue(peer.capture.isEmpty())
    }

    @Test fun missingOrWrongTransportAnswerFailsWithoutFallback() = runTest {
        for (ticket in listOf(VoiceTicket("websocket", token = "ek_FIXTURE"), VoiceTicket("webrtc", sdp = ""))) {
            val peer = Peer()
            failure(VoiceFailure.Reason.PROTOCOL) { handshake(peer).connect { ticket } }
            assertEquals(listOf("channel", "offer"), peer.order)
        }
    }

    @Test fun setupTimeoutAndCancellationNeverStartMicrophone() = runTest {
        val peer = Peer()
        val h = handshake(peer)
        failure(VoiceFailure.Reason.CONNECTION) { h.configure({ awaitCancellation() }, {}) }
        assertFalse(h.configured); assertTrue(peer.capture.isEmpty())
        val job = launch { h.configure({ awaitCancellation() }, {}) }
        runCurrent(); job.cancelAndJoin()
        assertFalse(h.configured); assertTrue(peer.capture.isEmpty())
    }

    @Test fun nativeMuteCloseAndStaleCallbacksCannotReenableTrack() {
        val peer = Peer()
        var current = true
        val gate = VoiceRtcMediaGate(peer, { current }, { true })
        gate.mute(false)
        assertTrue(peer.capture.isEmpty())
        gate.start(true); gate.mute(false); gate.mute(true)
        assertEquals(listOf(false, true, false), peer.capture)
        current = false; gate.mute(false)
        assertEquals(listOf(false, true, false), peer.capture)
        gate.close(); current = true; gate.mute(false)
        assertEquals(listOf(false, true, false, false), peer.capture)
        assertEquals(listOf(true, false), peer.remote)
        try { gate.start(false); fail("Closed gate") } catch (_: CancellationException) { }
    }

    @Test fun unconfiguredGateRejectsStartAndLateRemoteRegistrationCannotEscapeClose() = runTest {
        val peer = Peer()
        val h = handshake(peer)
        val gate = VoiceRtcMediaGate(peer, { true }) { h.configured }
        val trackStates = mutableListOf<Boolean>()
        failure(VoiceFailure.Reason.PROTOCOL) { gate.start(false) }
        gate.attachRemote(false) { trackStates += it }
        assertEquals(listOf(false), trackStates)
        h.configure({ updated() }, {})
        gate.start(false)
        gate.attachRemote(false) { trackStates += it }
        assertEquals(listOf(false, true), trackStates)
        gate.close()
        gate.attachRemote(true) { fail("A late native callback must not touch a disposed track") }
    }

    @Test fun rtcSessionRemovesOnlyPcmFormatsPreservingVadVoiceToolsAndInstructions() {
        val original = VoiceDelegationProtocol(json).session(VoiceEngine.REALTIME, voiceSession(VoiceEngine.REALTIME, "Fixture"))
        val sanitized = voiceRealtimeRtcSession(original)
        val input = sanitized["audio"]!!.jsonObject["input"]!!.jsonObject
        val output = sanitized["audio"]!!.jsonObject["output"]!!.jsonObject
        assertNull(input["format"]); assertNull(output["format"])
        assertEquals(original["audio"]!!.jsonObject["input"]!!.jsonObject - "format", input)
        assertEquals(original["audio"]!!.jsonObject["output"]!!.jsonObject - "format", output)
        assertEquals(original - "audio", sanitized - "audio")
        assertNotNull(original["audio"]!!.jsonObject["input"]!!.jsonObject["format"])
    }

    @Test fun remoteTrackCallbackRacingCloseIsSerializedBeforeFinalDisable() {
        val peer = Peer()
        val gate = VoiceRtcMediaGate(peer, { true }, { true })
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val executor = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val callback = executor.submit {
                gate.attachRemote(true) { enabled ->
                    entered.countDown()
                    check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    peer.remoteAudio(enabled)
                }
            }
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val close = executor.submit { gate.close() }
            release.countDown()
            callback.get(5, java.util.concurrent.TimeUnit.SECONDS)
            close.get(5, java.util.concurrent.TimeUnit.SECONDS)
            assertEquals(listOf(true, false), peer.remote)
            gate.attachRemote(true) { fail("Closed callback touched a disposed track") }
            gate.mute(false)
            assertEquals(listOf(false), peer.capture)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test fun transcriptsBargeInAndFatalEventsUseRtcReceiveBoundaryWithoutManualTruncation() = runTest {
        val peer = Peer()
        var current = true
        val h = handshake(peer, current = { current })
        val envelopes = mutableListOf<JsonObject>()
        val transcript = h.event("""{"type":"response.output_audio_transcript.delta","response_id":"r1","delta":"hello"}""",
            true, { root, _ -> envelopes += root })
        assertEquals("hello", transcript.transcript.single().text)
        assertTrue(transcript.audio.isEmpty())
        assertTrue(h.event("""{"type":"input_audio_buffer.speech_started"}""",
            true, { root, _ -> envelopes += root }).interrupted)
        assertEquals(2, envelopes.size)
        assertTrue(peer.sent.isEmpty()) // Provider WebRTC owns interruption/truncation of native playout.
        val rejected = failure(VoiceFailure.Reason.CONNECTION) {
            h.event("""{"type":"error","error":{"type":"authentication_error","code":"invalid_api_key"}}""", true, { _, _ -> })
        }
        assertEquals(VoiceFault.AUTH, rejected.diagnostic.fault)
        assertEquals("invalid_api_key", rejected.diagnostic.providerCode)
        assertEquals(VoiceStage.RTC_RECEIVE, rejected.diagnostic.stage)
        current = false
        try { h.event("""{"type":"response.done"}""", true, { _, _ -> fail("Stale frame") }); fail("Stale call") }
        catch (_: CancellationException) { }
    }
}
