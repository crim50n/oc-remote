package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.FixtureEngine
import dev.minios.ocremote.data.api.FixtureResponse
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocolRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import org.junit.Assert.*
import org.junit.Test

class VoiceCredentialsTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test fun explicitPhoneRouteNeverCallsConfiguredServerAndServerRouteNeverCallsPhoneProvider() = runBlocking {
        ServerProtocolRegistry.clear()
        val serverEngine = FixtureEngine { request ->
            assertEquals("configured-opencode.example", request.url.host)
            assertEquals("Bearer SERVER_SECRET", request.headers["Authorization"])
            when (request.url.encodedPath) {
                "/api/info" -> FixtureResponse("""{"version":"2.2.5"}""")
                "/api/experimental/voice/session" -> FixtureResponse(
                    """{"data":{"transport":{"type":"webrtc","sdp":"server-answer"}}}""")
                else -> error("Unexpected server operation: account activation is never permitted")
            }
        }
        val phoneEngine = FixtureEngine { request ->
            assertEquals("api.openai.com", request.url.host)
            when (request.url.encodedPath) {
                "/v1/realtime/client_secrets" -> {
                    assertEquals("Bearer sk_PHONE_SECRET", request.headers["Authorization"])
                    FixtureResponse("""{"value":"ek_FIXTURE","expires_at":2000000060,"session":{"id":"sess_fixture","type":"realtime","model":"gpt-realtime"}}""")
                }
                "/v1/realtime/calls" -> {
                    assertEquals("Bearer ek_FIXTURE", request.headers["Authorization"])
                    FixtureResponse("v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n", 201,
                        headersOf(HttpHeaders.ContentType, "application/sdp"))
                }
                else -> error("No phone fallback")
            }
        }
        PhoneVoiceKey.fromUserInput("sk_PHONE_SECRET".toCharArray()).use { key ->
            VoiceApi(json, voiceEngineFactory(serverEngine)).use { broker ->
                OpenAiPhoneVoiceApi(json, voiceEngineFactory(phoneEngine)) { 2_000_000_000_000L }.use { phone ->
                    val api = VoiceCredentialApi(broker, phone)
                    val config = voiceSession(VoiceEngine.REALTIME, "")
                    val direct = VoiceCredentialRoute.PhoneOpenAi(key)
                    api.session(direct, "gpt-realtime", config, "webrtc",
                        "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n") { true }
                    assertTrue(serverEngine.requests.isEmpty())
                    assertEquals(2, phoneEngine.requests.size)
                    val server = VoiceCredentialRoute.ServerBroker(
                        ServerConnection("https://configured-opencode.example", "Bearer SERVER_SECRET"))
                    assertEquals("server-answer", api.session(server, "gpt-realtime", config, "webrtc", "offer") { true }.sdp)
                    assertEquals(2, serverEngine.requests.size)
                    assertEquals(2, phoneEngine.requests.size)
                    assertFalse(server.toString().contains("SERVER_SECRET"))
                    assertFalse(direct.toString().contains("PHONE_SECRET"))
                    assertFalse(direct.toString().contains("sk_"))
                }
            }
        }
    }

    @Test fun phoneAuthFailureNeverFallsBackToBroker() = runBlocking {
        val serverEngine = FixtureEngine { error("No fallback permitted") }
        val phoneEngine = FixtureEngine { FixtureResponse("""{"error":"sk_PHONE_SECRET"}""", 401) }
        PhoneVoiceKey.fromUserInput("sk_PHONE_SECRET".toCharArray()).use { key ->
            VoiceApi(json, voiceEngineFactory(serverEngine)).use { broker ->
                OpenAiPhoneVoiceApi(json, voiceEngineFactory(phoneEngine)).use { phone ->
                    try {
                        VoiceCredentialApi(broker, phone).session(VoiceCredentialRoute.PhoneOpenAi(key),
                            "gpt-realtime", voiceSession(VoiceEngine.REALTIME, ""), "webrtc",
                            "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n") { true }
                        fail()
                    } catch (error: VoiceFailure) { assertEquals(VoiceFailure.Reason.AUTH, error.reason) }
                }
            }
        }
        assertTrue(serverEngine.requests.isEmpty())
    }

    @Test fun productionPhoneCredentialRouteRejectsSocketBeforeKeyReadOrHttp() = runBlocking {
        val engine = FixtureEngine { error("No HTTP on unsupported route") }
        val key = PhoneVoiceKey.fromUserInput("sk_FIXTURE".toCharArray()).also { it.close() }
        VoiceApi(json, voiceEngineFactory(engine)).use { broker ->
            OpenAiPhoneVoiceApi(json, voiceEngineFactory(engine)).use { phone ->
                try {
                    VoiceCredentialApi(broker, phone).session(VoiceCredentialRoute.PhoneOpenAi(key),
                        "gpt-realtime", voiceSession(VoiceEngine.REALTIME, ""), "websocket") { true }
                    fail("No transport fallback")
                } catch (e: VoiceFailure) { assertEquals(VoiceFailure.Reason.UNSUPPORTED, e.reason) }
            }
        }
        assertTrue(engine.requests.isEmpty())
    }

    @Test fun manualInputIsCopiedTrimmedRedactedAndClosedWithoutModifyingCallersInput() {
        val input = " \nsk_PHONE_SECRET\t ".toCharArray()
        val key = PhoneVoiceKey.fromUserInput(input)
        input.fill('x')
        assertEquals("Bearer sk_PHONE_SECRET", key.authorization())
        assertEquals("PhoneVoiceKey(redacted)", key.toString())
        key.close()
        key.close()
        try { key.authorization(); fail() }
        catch (error: PhoneVoiceKeyFailure) {
            assertEquals(PhoneVoiceKeyFailure.Reason.CLOSED, error.reason)
            assertFalse(error.stackTraceToString().contains("PHONE_SECRET"))
        }
    }

    @Test fun invalidManualInputDoesNotEchoTheSecret() {
        for (input in listOf("", " \n ", "sk_PHONE_SECRET\nINJECT", "sk_PHONE_SECRET\u0000", "sk_💥",
            "s".repeat(PhoneVoiceKey.MAX_BYTES + 1))) {
            try { PhoneVoiceKey.fromUserInput(input.toCharArray()); fail() }
            catch (error: PhoneVoiceKeyFailure) {
                assertEquals(PhoneVoiceKeyFailure.Reason.INVALID_INPUT, error.reason)
                assertNull(error.cause)
                assertFalse(error.stackTraceToString().contains("PHONE_SECRET"))
            }
        }
    }
}
