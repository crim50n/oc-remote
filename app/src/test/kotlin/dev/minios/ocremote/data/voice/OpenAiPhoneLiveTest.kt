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
