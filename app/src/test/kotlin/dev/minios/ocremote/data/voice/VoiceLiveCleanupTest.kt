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
        val reports = mutableListOf<VoiceDiagnostic?>()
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
            assertEquals(listOf<VoiceDiagnostic?>(null), reports)
        } finally { access.close(); mediaKey.close() }
    }

    @Test fun successfulAndAlreadyAbsentSessionsAreClosedOnceWithoutReadingResponseBodies() = runBlocking {
        for (status in listOf(204, 404)) {
            val reports = mutableListOf<VoiceDiagnostic?>()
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
            assertEquals(listOf<VoiceDiagnostic?>(null), reports)
        }
    }

    @Test fun httpFailuresExposeStatusAndSafeClassificationWithoutRetryOrProviderContent() = runBlocking {
        for (status in listOf(401, 403, 429, 503)) {
            val reports = mutableListOf<VoiceDiagnostic?>()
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
            val diagnostic = requireNotNull(reports.single())
            assertEquals(VoiceStage.CLEANUP, diagnostic.stage)
            assertEquals(status, diagnostic.httpStatus)
            for (secret in listOf("fixture-voice-key-only", "sess_cleanup_fixture", "private.example")) {
                assertFalse(diagnostic.fields().contains(secret))
                assertFalse(diagnostic.toString().contains(secret))
            }
        }
    }

    @Test fun prematureKeyErasureIsDiagnosedLocallyWithoutSendingAnUnauthenticatedRequest() = runBlocking {
        val reports = mutableListOf<VoiceDiagnostic?>()
        val engine = FixtureEngine { FixtureResponse(created()) }
        OpenAiPhoneVoiceApi(json, voiceEngineFactory(engine), reportLiveCleanup = reports::add).use { api ->
            key().use { key ->
                val ticket = api.session(key, "gpt-live-1", config, "webrtc", sdp) { true }
                key.close()
                ticket.close()
            }
        }
        assertEquals(1, engine.requests.size)
        val diagnostic = requireNotNull(reports.single())
        assertEquals(VoiceStage.CLEANUP, diagnostic.stage)
        assertEquals(VoiceFault.AUTH, diagnostic.fault)
        assertNull(diagnostic.httpStatus)
        assertTrue(diagnostic.types.contains(PhoneVoiceKeyFailure::class.java.name))
    }

    @Test fun networkAndTimeoutFailuresUseExistingSafeDiagnostics() = runBlocking {
        for (timeout in listOf(false, true)) {
            val reports = mutableListOf<VoiceDiagnostic?>()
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
            assertEquals(2, engine.requests.size)
            val diagnostic = requireNotNull(reports.single())
            assertEquals(VoiceStage.CLEANUP, diagnostic.stage)
            assertEquals(if (timeout) VoiceFault.TIMEOUT else VoiceFault.NETWORK, diagnostic.fault)
            assertFalse(diagnostic.fields().contains("private.example"))
            assertFalse(diagnostic.fields().contains("fixture-voice-key-only"))
        }
    }

    @Test fun cancellationAfterCreatingOwnedSessionStillClosesItWithTheCapturedKey() = runBlocking {
        val reports = mutableListOf<VoiceDiagnostic?>()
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
        assertEquals(listOf<VoiceDiagnostic?>(null), reports)
    }
}
