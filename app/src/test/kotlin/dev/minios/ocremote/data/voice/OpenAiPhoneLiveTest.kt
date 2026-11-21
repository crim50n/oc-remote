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
}
