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
    private val config = voiceSession(VoiceEngine.LIVE, "Use selected independent backend")
    private fun created(model: String = "gpt-live-1") = buildJsonObject {
        putJsonObject("session") { put("id", "sess_live_owned"); put("model", model) }
        putJsonObject("transport") { put("type", "webrtc"); put("sdp", sdp) }
    }.toString()

    @Test fun independentLiveKeyUsesJsonSdpWithoutRealtimeMintOrHostedTextModelAndClosesOnce() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals("api.openai.com", request.url.host)
            assertEquals("Bearer sk_VOICE_ONLY", request.headers[HttpHeaders.Authorization])
            assertNull(request.headers["x-opencode-directory"])
            assertTrue(request.url.parameters.isEmpty())
            when (request.url.encodedPath) {
                "/v1/live/sessions" -> {
                    val body = request.jsonBody(json)
                    val session = body.getValue("session").jsonObject
                    assertEquals(JsonPrimitive("gpt-live-1"), session["model"])
                    assertEquals(buildJsonObject { put("type", "client") }, session["delegation"])
                    assertEquals(JsonPrimitive(false), session["store"])
                    assertFalse(session.toString().contains("responses"))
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
        handshake.configure({ """{"type":"session.started","session":{"id":"live","model":"gpt-live-1","delegation":{"type":"client"}}}""" }, {}, linked = true)
        assertTrue(handshake.configured)
    }
}
