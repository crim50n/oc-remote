package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.FixtureEngine
import dev.minios.ocremote.data.api.FixtureResponse
import dev.minios.ocremote.data.api.jsonBody
import io.ktor.http.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class OpenAiPhoneLiveTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val sdp = "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n"
    private val nativeTools = VoiceEmbeddedToolLease({ true }, { _, _ -> "{}" }, context = {
        buildJsonObject {
            putJsonObject("accessScope") { put("scope", "application") }
            putJsonObject("applicationView") {
                put("screen", "session")
                putJsonArray("recentMessages") {
                    repeat(6) { add(buildJsonObject { put("role", "user"); put("text", "т".repeat(384)) }) }
                }
            }
        }
    })
    private val config = VoiceLiveResponsesConfig(nativeTools::instructions, JsonArray(VoiceAssistantProtocol.tools),
        execute = nativeTools::execute).session(voiceSession(VoiceEngine.LIVE, "Voice preferences"))
    private fun created(model: String = "gpt-live-1") = buildJsonObject {
        putJsonObject("session") { put("id", "sess_live_owned"); put("model", model) }
        putJsonObject("transport") { put("type", "webrtc"); put("sdp", sdp) }
    }.toString()

    @Test fun restrictedPhoneKeyStartsBasicAudioWithoutCatalogOrSecondModelAccess() = runBlocking {
        val catalog = phoneLiveModels()
        val model = catalog.models.first { it.model == catalog.default }
        assertEquals("gpt-live-1.1", model.model)
        assertEquals(listOf("webrtc"), model.transports)
        val basic = voiceSession(VoiceEngine.LIVE, "", VoiceOptions(standbyEnabled = false, responsesEnabled = false))
        val engine = FixtureEngine { request ->
            assertEquals("api.openai.com", request.url.host)
            assertEquals("Bearer fixture-live-1.1-only", request.headers[HttpHeaders.Authorization])
            assertEquals(HttpMethod.Post, request.method)
            when (request.url.encodedPath) {
                "/v1/live/sessions" -> {
                    val body = request.jsonBody(json)
                    val session = body.getValue("session").jsonObject
                    assertEquals(JsonPrimitive("gpt-live-1.1"), session["model"])
                    assertEquals(buildJsonObject { put("type", "client") }, session["delegation"])
                    assertEquals(setOf("instructions", "audio", "delegation", "model", "store"), session.keys)
                    assertEquals(setOf("output"), session.getValue("audio").jsonObject.keys)
                    assertEquals(buildJsonObject { put("type", "webrtc"); put("sdp", sdp) }, body["transport"])
                    FixtureResponse(created("gpt-live-1.1"), status = 201)
                }
                "/v1/live/sessions/sess_live_owned/hangup" -> FixtureResponse("", status = 204)
                else -> error("The restricted credential does not permit any other API route")
            }
        }
        OpenAiPhoneVoiceApi(json, voiceEngineFactory(engine)).use { api ->
            PhoneVoiceKey.fromUserInput("fixture-live-1.1-only".toCharArray()).use { key ->
                val peer = LivePeer()
                val handshake = VoiceRtcHandshake(peer, json, VoiceEngine.LIVE, VoiceRtcSignaling.OPENAI_LIVE,
                    model.model, basic) { true }
                lateinit var ticket: VoiceTicket
                handshake.connect { offer ->
                    api.session(key, model.model, basic, "webrtc", offer) { true }.also { ticket = it }
                }
                try {
                    val frames = ArrayDeque(listOf(
                        """{"type":"session.delegation.created","delegation":{"id":"fixture","target":"client"}}""",
                        started(model.model, "client"),
                    ))
                    handshake.configure({ frames.removeFirst() }, {})
                    VoiceRtcMediaGate(peer, { true }) { handshake.captureReady }.start(muted = false)
                    assertTrue(peer.captureEnabled)
                    assertTrue(peer.playbackEnabled)
                    assertTrue(peer.sent.isEmpty())
                    val spoken = handshake.event(outputFrame, linked = false, envelope = { _, _ -> })
                    assertEquals("Hello", spoken.transcript.single().text)
                } finally { ticket.close() }
            }
        }
        assertEquals(listOf("/v1/live/sessions", "/v1/live/sessions/sess_live_owned/hangup"),
            engine.requests.map { it.url.encodedPath })
    }

    @Test fun embeddedBackendRejectionsBeforeOrAfterReadinessDoNotEndOrReplaceLiveAudio() = runBlocking {
        val validation = """{"type":"error","error":{"type":"invalid_request_error","code":"responses_validation_failed"}}"""
        val backendDenied = """{"type":"error","error":{"type":"invalid_request_error","code":"invalid_request_error","message":"Project proj_fixture does not have access to model 'gpt-6.1-sol'."}}"""
        for ((early, late) in listOf(validation to backendDenied, null to validation, backendDenied to validation)) {
            val peer = LivePeer()
            val model = "gpt-live-1.1"
            val handshake = VoiceRtcHandshake(peer, json, VoiceEngine.LIVE, VoiceRtcSignaling.OPENAI_LIVE,
                model, config) { true }
            handshake.connect { offer -> VoiceTicket("webrtc", sdp = offer) }
            var retired = 0
            var last: JsonObject? = null
            val frames = ArrayDeque(listOfNotNull(early, started(model, "responses")))
            handshake.configure({ frames.removeFirst() }, { last = it }, linked = true,
                responsesUnavailable = { retired++ })
            assertEquals(JsonPrimitive("session.started"), last?.get("type"))
            VoiceRtcMediaGate(peer, { true }) { handshake.captureReady }.start(muted = false)
            assertEquals(if (early == null) 0 else 1, retired)
            handshake.event(late, linked = true, envelope = { _, _ -> fail("Backend rejection must not reach its writer") },
                responsesUnavailable = { retired++ })
            assertEquals(1, retired)
            val nested = """{"type":"response.event","delegation_id":"d1","event":{"type":"response.created","response":{"id":"r1"}}}"""
            handshake.event(nested, linked = true, envelope = { _, _ -> fail("Retired writer must not receive Responses events") })
            val spoken = handshake.event(outputFrame, linked = true, envelope = { _, _ -> })
            assertEquals("Hello", spoken.transcript.single().text)
            assertTrue(peer.captureEnabled && peer.playbackEnabled)
            assertTrue(peer.sent.isEmpty())
        }
    }

    @Test fun selectedLiveModelDenialAndSessionAuthFailuresStillFailClosed() = runBlocking {
        val frames = listOf(
            """{"type":"error","error":{"type":"invalid_request_error","code":"invalid_request_error","message":"Project proj_fixture does not have access to model 'gpt-live-1.1'."}}""" to VoiceFailure.Reason.MODEL_ACCESS_DENIED,
            """{"type":"error","error":{"type":"authentication_error","code":"invalid_api_key"}}""" to VoiceFailure.Reason.CONNECTION,
        )
        for ((error, reason) in frames) {
            val peer = LivePeer()
            val handshake = VoiceRtcHandshake(peer, json, VoiceEngine.LIVE, VoiceRtcSignaling.OPENAI_LIVE,
                "gpt-live-1.1", JsonObject(config - "wake_policy" - "idle_timeout_s")) { true }
            handshake.connect { offer -> VoiceTicket("webrtc", sdp = offer) }
            try {
                handshake.configure({ error }, { fail("Rejected startup must not reach the backend") },
                    linked = true, responsesUnavailable = { fail("This is not a backend-only rejection") })
                fail("Rejected startup must not enable media")
            } catch (failure: VoiceFailure) { assertEquals(reason, failure.reason) }
            assertFalse(handshake.captureReady)
        }
    }

    private fun started(model: String, delegation: String) =
        """{"type":"session.started","session":{"id":"sess_live_owned","model":"$model","delegation":{"type":"$delegation"}}}"""

    private val outputFrame = """{"type":"session.output_transcript.delta","event_id":"output1","delta":"Hello","start_ms":1,"end_ms":2}"""

    private inner class LivePeer : VoiceRtcPeer {
        var captureEnabled = false
        var playbackEnabled = false
        val sent = mutableListOf<JsonObject>()
        override fun createEvents(spec: VoiceRtcChannelSpec) = Unit
        override suspend fun offer() = sdp
        override suspend fun answer(sdp: String) = Unit
        override suspend fun connected() = Unit
        override suspend fun eventsOpen() = Unit
        override fun send(event: JsonObject) = sent.add(event)
        override fun capture(enabled: Boolean) { captureEnabled = enabled }
        override fun remoteAudio(enabled: Boolean) { playbackEnabled = enabled }
    }

    @Test fun oneLiveKeyConfiguresEmbeddedResponsesWithoutSeparateTextRequestAndClosesOnce() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals("api.openai.com", request.url.host)
            assertEquals("Bearer sk_VOICE_ONLY", request.headers[HttpHeaders.Authorization])
            assertNull(request.headers["x-opencode-directory"])
            assertTrue(request.url.parameters.isEmpty())
            when (request.url.encodedPath) {
                "/v1/live/sessions" -> {
                    val body = request.jsonBody(json)
                    val session = body.getValue("session").jsonObject
                    assertTrue("Actual native tool catalogue must fit the Live request budget",
                        session.toString().length <= 64 * 1024)
                    assertTrue(session.toString().toByteArray(Charsets.UTF_8).size <= 64 * 1024)
                    assertEquals(JsonPrimitive("gpt-live-1"), session["model"])
                    val delegation = session.getValue("delegation").jsonObject
                    assertEquals(JsonPrimitive("responses"), delegation["type"])
                    assertEquals(JsonPrimitive("gpt-6.1-sol"), delegation["responses"]!!.jsonObject["model"])
                    assertEquals(JsonPrimitive(false), session["store"])
                    assertNull(session["tools"])
                    assertEquals(JsonPrimitive("low"), delegation["responses"]!!.jsonObject["reasoning"]!!.jsonObject["effort"])
                    assertEquals(buildJsonObject { put("type", "webrtc"); put("sdp", sdp) }, body["transport"])
                    FixtureResponse(created())
                }
                "/v1/live/sessions/sess_live_owned/hangup" -> FixtureResponse("", status = 204)
                else -> error("No broker, backend, ephemeral token or other billing route")
            }
        }
        OpenAiPhoneVoiceApi(json, voiceEngineFactory(engine)).use { api ->
            PhoneVoiceKey.fromUserInput("sk_VOICE_ONLY".toCharArray()).use { key ->
                val ticket = api.session(key, "gpt-live-1", config, "webrtc", sdp) { true }
                assertEquals(sdp, ticket.sdp)
                ticket.close(); ticket.close()
            }
        }
        assertEquals(2, engine.requests.size)
    }

    @Test fun bothSupportedLiveModelsUseExactLiveSessionEndpointAndModel() = runBlocking {
        for (model in listOf("gpt-live-1", "gpt-live-1.1")) {
            val engine = FixtureEngine { request ->
                assertEquals(HttpMethod.Post, request.method)
                assertEquals("api.openai.com", request.url.host)
                assertEquals("Bearer sk_LIVE_REVISION_FIXTURE", request.headers[HttpHeaders.Authorization])
                when (request.url.encodedPath) {
                    "/v1/live/sessions" -> {
                        val body = request.jsonBody(json)
                        assertEquals(setOf("session", "transport"), body.keys)
                        val selected = body.getValue("session").jsonObject
                        assertEquals(JsonPrimitive(model), selected["model"])
                        assertEquals(JsonPrimitive("responses"), selected["delegation"]!!.jsonObject["type"])
                        assertEquals(JsonPrimitive(false), selected["store"])
                        assertEquals(buildJsonObject { put("type", "webrtc"); put("sdp", sdp) }, body["transport"])
                        FixtureResponse(created(model))
                    }
                    "/v1/live/sessions/sess_live_owned/hangup" -> FixtureResponse("", status = 204)
                    else -> error("Live revisions must not use Realtime credentials, another model or a broker")
                }
            }
            OpenAiPhoneVoiceApi(json, voiceEngineFactory(engine)).use { api ->
                PhoneVoiceKey.fromUserInput("sk_LIVE_REVISION_FIXTURE".toCharArray()).use { key ->
                    val ticket = api.session(key, model, config, "webrtc", sdp) { true }
                    assertEquals(sdp, ticket.sdp)
                    assertNull(ticket.token)
                    assertNull(ticket.url)
                    ticket.close(); ticket.close()
                }
            }
            assertEquals(2, engine.requests.size)
        }
    }

    @Test fun unknownLiveIdsAreRejectedBeforeReadingCredentialOrSending() = runBlocking {
        val engine = FixtureEngine { error("Unsupported Live IDs must not create a session") }
        val key = PhoneVoiceKey.fromUserInput("sk_CLOSED_FIXTURE".toCharArray()).also { it.close() }
        OpenAiPhoneVoiceApi(json, voiceEngineFactory(engine)).use { api ->
            for (model in listOf("gpt-live", "gpt-live-1.0", "gpt-live-1.10", "gpt-live-2",
                "gpt-live-1.1-preview", "gpt-live-1.1-2026-11-19", "GPT-LIVE-1.1", "gpt-live-1.1 ")) {
                assertFalse(supportedLivePhoneModel(model))
                assertFalse(supportedPhoneVoiceModel(model))
                try {
                    api.session(key, model, config, "webrtc", sdp) { true }
                    fail("Unsupported Live ID was accepted: $model")
                } catch (failure: VoiceFailure) {
                    assertEquals(VoiceFailure.Reason.UNSUPPORTED, failure.reason)
                }
            }
        }
        assertTrue(engine.requests.isEmpty())
    }

    @Test fun selectingLiveOnePointOneRejectsProviderDowngradeAndClosesOnlyItsSession() = runBlocking {
        val engine = FixtureEngine { request ->
            when (request.url.encodedPath) {
                "/v1/live/sessions" -> {
                    assertEquals(JsonPrimitive("gpt-live-1.1"),
                        request.jsonBody(json)["session"]!!.jsonObject["model"])
                    FixtureResponse(created("gpt-live-1"))
                }
                "/v1/live/sessions/sess_live_owned/hangup" -> FixtureResponse("", status = 204)
                else -> error("A model mismatch must not start another route")
            }
        }
        OpenAiPhoneVoiceApi(json, voiceEngineFactory(engine)).use { api ->
            PhoneVoiceKey.fromUserInput("sk_LIVE_REVISION_FIXTURE".toCharArray()).use { key ->
                try {
                    api.session(key, "gpt-live-1.1", config, "webrtc", sdp) { true }
                    fail("The provider returned a different Live revision")
                } catch (failure: VoiceFailure) {
                    assertEquals(VoiceFailure.Reason.PROTOCOL, failure.reason)
                }
            }
        }
        assertEquals(2, engine.requests.size)
        assertEquals("/v1/live/sessions/sess_live_owned/hangup", engine.requests.last().url.encodedPath)
    }

    @Test fun rejectedLiveDoesNotFallBackToRealtimeOrAnotherCredential() = runBlocking {
        val engine = FixtureEngine { FixtureResponse("{}", status = 403) }
        OpenAiPhoneVoiceApi(json, voiceEngineFactory(engine)).use { api ->
            PhoneVoiceKey.fromUserInput("sk_VOICE_ONLY".toCharArray()).use { key ->
                try { api.session(key, "gpt-live-1", config, "webrtc", sdp) { true }; fail("403") }
                catch (_: VoiceFailure) { }
            }
        }
        assertEquals(1, engine.requests.size)
    }

    @Test fun wrongReturnedModelClosesOnlyCreatedLiveSession() = runBlocking {
        val engine = FixtureEngine { request ->
            if (request.url.encodedPath.endsWith("/hangup")) FixtureResponse("", status = 204)
            else FixtureResponse(created("unexpected-model"))
        }
        OpenAiPhoneVoiceApi(json, voiceEngineFactory(engine)).use { api ->
            PhoneVoiceKey.fromUserInput("sk_VOICE_ONLY".toCharArray()).use { key ->
                try { api.session(key, "gpt-live-1", config, "webrtc", sdp) { true }; fail("Mismatch") }
                catch (e: VoiceFailure) { assertEquals(VoiceFailure.Reason.PROTOCOL, e.reason) }
            }
        }
        assertEquals(2, engine.requests.size)
        assertTrue(engine.requests.last().url.encodedPath.endsWith("sess_live_owned/hangup"))
    }

    @Test fun directLiveNegotiatesInBandWaitsForStartedAndNeverSendsRealtimeSetup() = runBlocking {
        val signaling = (voiceMediaPlan(VoiceCredentialSource.PHONE_OPENAI_KEY, "gpt-live-1", "webrtc") as VoiceMediaPlan.Rtc).signaling
        assertEquals(VoiceRtcSignaling.OPENAI_LIVE, signaling)
        var channel: VoiceRtcChannelSpec? = null
        val peer = object : VoiceRtcPeer {
            override fun createEvents(spec: VoiceRtcChannelSpec) { channel = spec }
            override suspend fun offer() = sdp
            override suspend fun answer(sdp: String) = Unit
            override suspend fun connected() = Unit
            override suspend fun eventsOpen() = Unit
            override fun send(event: JsonObject): Boolean = error("Live must not send Realtime session.update")
            override fun capture(enabled: Boolean) = Unit
            override fun remoteAudio(enabled: Boolean) = Unit
        }
        val handshake = VoiceRtcHandshake(peer, json, VoiceEngine.LIVE, signaling, "gpt-live-1", config) { true }
        handshake.connect { VoiceTicket("webrtc", sdp = it) }
        assertFalse(channel!!.negotiated)
        assertNull(channel!!.id)
        assertFalse(handshake.configured)
        handshake.configure({ """{"type":"session.started","session":{"id":"live","model":"gpt-live-1","delegation":{"type":"responses"}}}""" }, {}, linked = true)
        assertTrue(handshake.configured)
        var forwarded = false
        handshake.event(
            """{"type":"response.event","delegation_id":"d1","event":{"type":"response.created","response":{"id":"r1"}}}""",
            linked = true, envelope = { _, _ -> forwarded = true })
        assertTrue("Configured embedded Live forwards its nested Responses events", forwarded)
    }

    @Test fun acceptedHttpCreateMintsRedactedReceiptBoundToExactRequestAndSdp() = runBlocking {
        val model = "gpt-live-1.1"
        val engine = FixtureEngine { request ->
            when (request.url.encodedPath) {
                "/v1/live/sessions" -> {
                    assertEquals(voiceLiveRequestSession(model, config), request.jsonBody(json)["session"])
                    // The public HTTP response can contain only the session ID, without echoed config.
                    FixtureResponse(buildJsonObject {
                        putJsonObject("session") { put("id", "sess_live_owned") }
                        putJsonObject("transport") { put("type", "webrtc"); put("sdp", sdp) }
                    }.toString())
                }
                "/v1/live/sessions/sess_live_owned/hangup" -> FixtureResponse("", status = 204)
                else -> error("No second session or model request")
            }
        }
        OpenAiPhoneVoiceApi(json, voiceEngineFactory(engine)).use { api ->
            PhoneVoiceKey.fromUserInput("sk_RECEIPT_FIXTURE".toCharArray()).use { key ->
                val ticket = api.session(key, model, config, "webrtc", sdp) { true }
                val receipt = requireNotNull(ticket.liveReceipt)
                assertTrue(receipt.matches(model, config, sdp, sdp))
                assertFalse(receipt.matches("gpt-live-1", config, sdp, sdp))
                assertFalse(receipt.matches(model, JsonObject(config + ("instructions" to JsonPrimitive("changed"))), sdp, sdp))
                assertFalse(receipt.matches(model, config, sdp + "a=other-offer\r\n", sdp))
                assertFalse(receipt.matches(model, config, sdp, sdp + "a=other-answer\r\n"))
                assertFalse(receipt.toString().contains("sess_live_owned"))
                assertFalse(receipt.toString().contains(sdp))
                assertFalse(ticket.toString().contains("sess_live_owned"))
                ticket.close()
            }
        }
        assertEquals(2, engine.requests.size)
    }

    @Test fun rejectedOrMalformedCreateNeverReturnsAReceiptAndCleansOnlyValidOwnedId() = runBlocking {
        val model = "gpt-live-1.1"
        val base = json.parseToJsonElement(created(model)).jsonObject
        val badId = JsonObject(base + ("session" to buildJsonObject { put("id", 123) }))
        val badDelegation = JsonObject(base + ("session" to buildJsonObject {
            put("id", "sess_live_owned"); put("model", model)
            putJsonObject("delegation") { put("type", "client") }
        }))
        val badSdp = JsonObject(base + ("transport" to buildJsonObject {
            put("type", "webrtc"); put("sdp", "invalid answer")
        }))
        val cases = listOf(Triple("{}", 403, 1), Triple(badId.toString(), 200, 1),
            Triple(badDelegation.toString(), 200, 2), Triple(badSdp.toString(), 200, 2))
        for ((body, status, requests) in cases) {
            val engine = FixtureEngine { request ->
                when (request.url.encodedPath) {
                    "/v1/live/sessions" -> FixtureResponse(body, status)
                    "/v1/live/sessions/sess_live_owned/hangup" -> FixtureResponse("", status = 204)
                    else -> error("No cleanup with an unvalidated ID or replacement session")
                }
            }
            OpenAiPhoneVoiceApi(json, voiceEngineFactory(engine)).use { api ->
                PhoneVoiceKey.fromUserInput("sk_RECEIPT_FIXTURE".toCharArray()).use { key ->
                    try {
                        api.session(key, model, config, "webrtc", sdp) { true }.close()
                        fail("Rejected or malformed create must not return a receipt")
                    } catch (_: VoiceFailure) { }
                }
            }
            assertEquals(requests, engine.requests.size)
        }
    }
}
