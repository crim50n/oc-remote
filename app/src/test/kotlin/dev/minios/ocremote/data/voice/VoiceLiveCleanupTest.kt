package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.FixtureEngine
import dev.minios.ocremote.data.api.FixtureResponse
import dev.minios.ocremote.ui.screens.server.VoicePhoneAccess
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class VoiceLiveCleanupTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val sdp = "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n"
    private val config = voiceSession(VoiceEngine.LIVE, "Fixture assistant")
    private fun key() = PhoneVoiceKey.fromUserInput("fixture-voice-key-only".toCharArray())
    private fun created() = buildJsonObject {
        putJsonObject("session") { put("id", "sess_cleanup_fixture"); put("model", "gpt-live-1") }
        putJsonObject("transport") { put("type", "webrtc"); put("sdp", sdp) }
    }.toString()
    private fun closed(key: PhoneVoiceKey) {
        try { key.authorization(); fail("Key should be erased") }
        catch (e: PhoneVoiceKeyFailure) { assertEquals(PhoneVoiceKeyFailure.Reason.CLOSED, e.reason) }
    }

    @Test fun cancelledMediaOwnsItsKeyUntilOneAuthenticatedHangupFinishes() = runBlocking {
        val reports = mutableListOf<VoiceLiveCleanupResult>()
        val access = VoicePhoneAccess(this, { PhoneVoiceKeyRead.Available(key()) }, {}, {}, {})
        access.inspect(useSaved = true); yield()
        val mediaKey = access.acquireForMedia { true }
        val engine = FixtureEngine { request ->
            assertEquals("api.openai.com", request.url.host)
            assertEquals("Bearer fixture-voice-key-only", request.headers[HttpHeaders.Authorization])
            if (request.url.encodedPath.endsWith("/hangup")) FixtureResponse("", status = 204)
            else FixtureResponse(created())
        }
        try {
            OpenAiPhoneVoiceApi(json, voiceEngineFactory(engine), reportLiveCleanup = reports::add).use { api ->
                var current = true
                val ticket = api.session(mediaKey, "gpt-live-1", config, "webrtc", sdp) { current }
                val owner = launch(start = CoroutineStart.UNDISPATCHED) {
                    try { awaitCancellation() }
                    finally { ticket.close(); mediaKey.close() }
                }
                // Same order as controller.stop/invalidate and source/settings retirement.
                current = false
                access.endCall()
                access.close()
                assertEquals("Bearer fixture-voice-key-only", mediaKey.authorization())
                owner.cancelAndJoin()
                ticket.close()
                closed(mediaKey)
            }
            assertEquals(2, engine.requests.size)
            assertEquals(VoiceLiveCleanupOutcome.HANGUP_ACCEPTED, reports.single().outcome)
        } finally { access.close(); mediaKey.close() }
    }

    @Test fun acceptedAndAlreadyAbsentHangupsDoNotClaimFinalizationOrReadResponseBodies() = runBlocking {
        for (status in listOf(204, 404)) {
            val reports = mutableListOf<VoiceLiveCleanupResult>()
            val engine = FixtureEngine { request ->
                if (request.url.encodedPath.endsWith("/hangup"))
                    FixtureResponse("private provider payload must not be needed", status)
                else FixtureResponse(created())
            }
            OpenAiPhoneVoiceApi(json, voiceEngineFactory(engine), reportLiveCleanup = reports::add).use { api ->
                key().use { key ->
                    val ticket = api.session(key, "gpt-live-1", config, "webrtc", sdp) { true }
                    ticket.close(); ticket.close()
                }
            }
            assertEquals(2, engine.requests.size)
            assertEquals(if (status == 404) VoiceLiveCleanupOutcome.ALREADY_ABSENT
                else VoiceLiveCleanupOutcome.HANGUP_ACCEPTED, reports.single().outcome)
            assertEquals(1, reports.single().attempts)
        }
    }

    @Test fun permanentHttpFailuresExposeStatusWithoutRetryOrProviderContent() = runBlocking {
        for (status in listOf(400, 401, 403, 405, 501)) {
            val reports = mutableListOf<VoiceLiveCleanupResult>()
            val engine = FixtureEngine { request ->
                if (request.url.encodedPath.endsWith("/hangup"))
                    FixtureResponse("""{"error":{"code":"invalid_api_key","message":"fixture-voice-key-only sess_cleanup_fixture https://private.example"}}""", status)
                else FixtureResponse(created())
            }
            OpenAiPhoneVoiceApi(json, voiceEngineFactory(engine), reportLiveCleanup = reports::add).use { api ->
                key().use { key ->
                    val ticket = api.session(key, "gpt-live-1", config, "webrtc", sdp) { true }
                    ticket.close(); ticket.close()
                }
            }
            assertEquals(2, engine.requests.size)
            val diagnostic = requireNotNull(reports.single().diagnostic)
            assertEquals(VoiceStage.CLEANUP, diagnostic.stage)
            assertEquals(status, diagnostic.httpStatus)
            for (secret in listOf("fixture-voice-key-only", "sess_cleanup_fixture", "private.example")) {
                assertFalse(diagnostic.fields().contains(secret))
                assertFalse(diagnostic.toString().contains(secret))
            }
        }
    }

    @Test fun prematureKeyErasureIsDiagnosedLocallyWithoutSendingAnUnauthenticatedRequest() = runBlocking {
        val reports = mutableListOf<VoiceLiveCleanupResult>()
        val engine = FixtureEngine { FixtureResponse(created()) }
        OpenAiPhoneVoiceApi(json, voiceEngineFactory(engine), reportLiveCleanup = reports::add).use { api ->
            key().use { key ->
                val ticket = api.session(key, "gpt-live-1", config, "webrtc", sdp) { true }
                key.close()
                ticket.close()
            }
        }
        assertEquals(1, engine.requests.size)
        val diagnostic = requireNotNull(reports.single().diagnostic)
        assertEquals(VoiceStage.CLEANUP, diagnostic.stage)
        assertEquals(VoiceFault.AUTH, diagnostic.fault)
        assertNull(diagnostic.httpStatus)
        assertTrue(diagnostic.types.contains(PhoneVoiceKeyFailure::class.java.name))
    }

    @Test fun networkAndTimeoutFailuresUseExistingSafeDiagnostics() = runBlocking {
        for (timeout in listOf(false, true)) {
            val reports = mutableListOf<VoiceLiveCleanupResult>()
            val engine = FixtureEngine { request ->
                if (request.url.encodedPath.endsWith("/hangup")) {
                    if (timeout) withTimeout(1) { awaitCancellation() }
                    else throw IOException("fixture-voice-key-only https://private.example")
                } else FixtureResponse(created())
            }
            OpenAiPhoneVoiceApi(json, voiceEngineFactory(engine), reportLiveCleanup = reports::add).use { api ->
                key().use { key ->
                    val ticket = api.session(key, "gpt-live-1", config, "webrtc", sdp) { true }
                    ticket.close()
                }
            }
            assertEquals(3, engine.requests.size)
            assertEquals(VoiceLiveCleanupOutcome.UNCONFIRMED, reports.single().outcome)
            assertEquals(2, reports.single().attempts)
            val diagnostic = requireNotNull(reports.single().diagnostic)
            assertEquals(VoiceStage.CLEANUP, diagnostic.stage)
            assertEquals(if (timeout) VoiceFault.TIMEOUT else VoiceFault.NETWORK, diagnostic.fault)
            assertFalse(diagnostic.fields().contains("private.example"))
            assertFalse(diagnostic.fields().contains("fixture-voice-key-only"))
        }
    }

    @Test fun cancellationAfterCreatingOwnedSessionStillClosesItWithTheCapturedKey() = runBlocking {
        val reports = mutableListOf<VoiceLiveCleanupResult>()
        var current = true
        val engine = FixtureEngine { request ->
            if (request.url.encodedPath.endsWith("/hangup")) {
                assertEquals("Bearer fixture-voice-key-only", request.headers[HttpHeaders.Authorization])
                FixtureResponse("", status = 204)
            } else {
                current = false
                FixtureResponse(created())
            }
        }
        OpenAiPhoneVoiceApi(json, voiceEngineFactory(engine), reportLiveCleanup = reports::add).use { api ->
            key().use { key ->
                try { api.session(key, "gpt-live-1", config, "webrtc", sdp) { current }; fail("Stale startup") }
                catch (_: CancellationException) { }
            }
        }
        assertEquals(2, engine.requests.size)
        assertEquals(VoiceLiveCleanupOutcome.HANGUP_ACCEPTED, reports.single().outcome)
    }

    @Test fun transientFailureRetriesOnlyTheSameOwnedHangupWithTheCapturedKey() = runBlocking {
        val reports = mutableListOf<VoiceLiveCleanupResult>()
        var hangups = 0
        val engine = FixtureEngine { request ->
            assertEquals("api.openai.com", request.url.host)
            assertEquals("Bearer fixture-voice-key-only", request.headers[HttpHeaders.Authorization])
            when (request.url.encodedPath) {
                "/v1/live/sessions" -> FixtureResponse(created())
                "/v1/live/sessions/sess_cleanup_fixture/hangup" -> {
                    hangups++
                    if (hangups == 1) FixtureResponse("""{"error":{"code":"server_error"}}""", status = 503)
                    else FixtureResponse("", status = 204)
                }
                else -> error("Cleanup must not create a replacement or query invented status")
            }
        }
        OpenAiPhoneVoiceApi(json, voiceEngineFactory(engine), reportLiveCleanup = reports::add).use { api ->
            key().use { key ->
                val ticket = api.session(key, "gpt-live-1", config, "webrtc", sdp) { true }
                ticket.close(); ticket.close()
            }
        }
        assertEquals(3, engine.requests.size)
        assertEquals(2, hangups)
        assertEquals(VoiceLiveCleanupOutcome.HANGUP_ACCEPTED, reports.single().outcome)
        assertEquals(2, reports.single().attempts)
    }

    @Test fun observedSessionClosedSkipsHttpAndIsTheOnlyFinalizationConfirmation() = runBlocking {
        val reports = mutableListOf<VoiceLiveCleanupResult>()
        val engine = FixtureEngine { request ->
            assertEquals("/v1/live/sessions", request.url.encodedPath)
            FixtureResponse(created())
        }
        OpenAiPhoneVoiceApi(json, voiceEngineFactory(engine), reportLiveCleanup = reports::add).use { api ->
            key().use { key ->
                val ticket = api.session(key, "gpt-live-1", config, "webrtc", sdp) { true }
                val handshake = VoiceRtcCloseHandshake(json, ticket::confirmProviderClosed)
                handshake.receive("""{"type":"session.closed"}""", active = false)
                handshake.transportClosed()
                ticket.close(); ticket.close()
            }
        }
        assertEquals(1, engine.requests.size)
        assertEquals(VoiceLiveCleanupOutcome.SESSION_CLOSED, reports.single().outcome)
        assertEquals(0, reports.single().attempts)
    }

    @Test fun disposingApiRetainsItsPoolUntilCapturedTicketCleanupFinishes() = runBlocking {
        val reports = mutableListOf<VoiceLiveCleanupResult>()
        val engine = FixtureEngine { request ->
            if (request.url.encodedPath.endsWith("/hangup")) FixtureResponse("", status = 204)
            else FixtureResponse(created())
        }
        val api = OpenAiPhoneVoiceApi(json, voiceEngineFactory(engine), reportLiveCleanup = reports::add)
        key().use { key ->
            val ticket = api.session(key, "gpt-live-1", config, "webrtc", sdp) { true }
            api.close()
            ticket.close()
            assertEquals(VoiceLiveCleanupOutcome.HANGUP_ACCEPTED, reports.single().outcome)
        }
        api.close()
        assertEquals(2, engine.requests.size)
    }
}
