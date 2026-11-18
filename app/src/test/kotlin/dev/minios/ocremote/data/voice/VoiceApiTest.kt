package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.FixtureEngine
import dev.minios.ocremote.data.api.FixtureResponse
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocolRegistry
import dev.minios.ocremote.data.api.jsonBody
import dev.minios.ocremote.BuildConfig
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.http.HttpMethod
import io.ktor.http.headersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class VoiceApiTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val conn = ServerConnection("https://broker.example", "Bearer SERVER_SECRET")

    @Test fun exactBaseScopeContractsForModelsAndBothTransports() = runBlocking {
        ServerProtocolRegistry.clear()
        val engine = FixtureEngine { request ->
            assertEquals("Bearer SERVER_SECRET", request.headers["Authorization"])
            assertNull(request.headers["x-opencode-directory"])
            assertNull(request.headers["x-opencode-workspace"])
            assertTrue(request.url.parameters.isEmpty())
            when (request.url.encodedPath) {
                "/api/info" -> FixtureResponse("""{"version":"2.2.5"}""")
                "/api/experimental/voice/models" -> {
                    assertEquals(HttpMethod.Get, request.method)
                    FixtureResponse("""{"data":{"models":[{"model":"gpt-realtime-2.1","provider":"openai","transports":["webrtc","websocket"],"available":true}],"default":"gpt-realtime-2.1"}}""")
                }
                "/api/experimental/voice/session" -> {
                    assertEquals(HttpMethod.Post, request.method)
                    val body = request.jsonBody(json)
                    assertEquals(setOf("model", "session", "transport"), body.keys)
                    assertEquals("gpt-realtime-2.1", body["model"]!!.jsonPrimitive.content)
                    assertEquals("realtime", body["session"]!!.jsonObject["type"]!!.jsonPrimitive.content)
                    assertNull(body["sessionID"])
                    val transport = body["transport"]!!.jsonObject
                    if (transport["type"]!!.jsonPrimitive.content == "webrtc") {
                        assertEquals("native-offer", transport["sdp"]!!.jsonPrimitive.content)
                        assertEquals(4, transport["dcid"]!!.jsonPrimitive.int)
                        FixtureResponse("""{"data":{"transport":{"type":"webrtc","sdp":"native-answer"}}}""")
                    } else {
                        assertEquals(setOf("type"), transport.keys)
                        FixtureResponse("""{"data":{"transport":{"type":"websocket","url":"wss://api.openai.com/v1/realtime?model=gpt-realtime-2.1","token":"EPHEMERAL_SECRET","expiresAt":2000000000}}}""")
                    }
                }
                else -> error("Unexpected endpoint")
            }
        }
        VoiceApi(json, voiceEngineFactory(engine)).use { api ->
            assertTrue(api.models(conn) { true }.models.single().available)
            val session = voiceSession(VoiceEngine.REALTIME, "")
            assertEquals("native-answer", api.session(conn, "gpt-realtime-2.1", session, "webrtc", "native-offer") { true }.sdp)
            val ticket = api.session(conn, "gpt-realtime-2.1", session, "websocket") { true }
            assertEquals("EPHEMERAL_SECRET", ticket.token)
            assertFalse(ticket.toString().contains("SECRET"))
        }
    }

    @Test fun configChangeDuringNegotiationPreventsBrokerPost() = runBlocking {
        ServerProtocolRegistry.clear()
        var current = true
        val engine = FixtureEngine { current = false; FixtureResponse("""{"version":"2.2.5"}""") }
        VoiceApi(json, voiceEngineFactory(engine)).use { api ->
            try { api.session(conn, "gpt-live-1", buildJsonObject {}, "webrtc", "offer") { current }; fail() }
            catch (_: CancellationException) { }
            assertEquals(listOf("/api/info"), engine.requests.map { it.url.encodedPath })
        }
    }

    @Test fun errorAndMalformedPayloadNeverCarryProviderOrTokenDiagnostics() = runBlocking {
        for ((status, body) in listOf(503 to """{"message":"EPHEMERAL_SECRET"}""",
            200 to """{"data":{"transport":{"type":"websocket","token":"EPHEMERAL_SECRET","expiresAt":"bad"}}}""",
            200 to "[".repeat(100) + "EPHEMERAL_SECRET")) {
            ServerProtocolRegistry.clear()
            val engine = FixtureEngine { request ->
                if (request.url.encodedPath == "/api/info") FixtureResponse("""{"version":"2.2.5"}""")
                else FixtureResponse(body, status)
            }
            VoiceApi(json, voiceEngineFactory(engine)).use { api ->
                try { api.session(conn, "gpt-realtime", buildJsonObject {}, "websocket") { true }; fail() }
                catch (e: VoiceFailure) {
                    assertFalse(e.stackTraceToString().contains("EPHEMERAL_SECRET"))
                    assertFalse(e.stackTraceToString().contains("SERVER_SECRET"))
                }
            }
        }
    }

    @Test fun configuredRemoteCleartextFollowsExistingDistributionPolicy() = runBlocking {
        ServerProtocolRegistry.clear()
        val engine = FixtureEngine { request ->
            assertFalse(BuildConfig.IS_PLAY)
            assertEquals("192.0.2.1", request.url.host)
            assertEquals("Bearer secret", request.headers["Authorization"])
            if (request.url.encodedPath == "/api/info") FixtureResponse("""{"version":"2.3.0"}""")
            else FixtureResponse("""{"data":{"models":[]}}""")
        }
        VoiceApi(json, voiceEngineFactory(engine)).use { api ->
            val connection = ServerConnection("http://192.0.2.1", "Bearer secret")
            if (BuildConfig.IS_PLAY) {
                try { api.models(connection) { true }; fail() }
                catch (e: VoiceFailure) { assertEquals(VoiceFailure.Reason.SECURE_TRANSPORT, e.reason) }
                assertTrue(engine.requests.isEmpty())
            } else {
                assertTrue(api.models(connection) { true }.models.isEmpty())
                assertEquals(2, engine.requests.size)
            }
        }
    }

    @Test fun brokerRedirectNeverForwardsServerCredentialsOrSdpToAnotherOrigin() = runBlocking {
        ServerProtocolRegistry.clear()
        val engine = FixtureEngine { request ->
            require(request.url.host == "broker.example")
            if (request.url.encodedPath == "/api/info") FixtureResponse("""{"version":"2.2.5"}""")
            else FixtureResponse("", 307, headersOf("Location", "https://untrusted.example/collect"))
        }
        VoiceApi(json, voiceEngineFactory(engine)).use { api ->
            try { api.session(conn, "gpt-live-1", buildJsonObject {}, "webrtc", "private-offer") { true }; fail() }
            catch (e: VoiceFailure) { assertEquals(VoiceFailure.Reason.CONNECTION, e.reason) }
            assertEquals(2, engine.requests.size)
        }
    }

    @Test fun v1AndAuthenticationFailuresNeverSendAVoiceRequest() = runBlocking {
        ServerProtocolRegistry.clear()
        val engine = FixtureEngine { request ->
            when (request.url.encodedPath) {
                "/api/info" -> FixtureResponse("{}", 404)
                "/global/health" -> FixtureResponse("""{"healthy":true,"version":"1.19.5"}""")
                else -> error("No voice on V1")
            }
        }
        VoiceApi(json, voiceEngineFactory(engine)).use { api ->
            try { api.models(conn) { true }; fail() }
            catch (e: VoiceFailure) { assertEquals(VoiceFailure.Reason.UNSUPPORTED, e.reason) }
            assertEquals(2, engine.requests.size)
        }
        ServerProtocolRegistry.clear()
        val unauthorized = FixtureEngine { request ->
            assertEquals("/api/info", request.url.encodedPath)
            FixtureResponse("""{"message":"PRIVATE_TOKEN"}""", 401)
        }
        VoiceApi(json, voiceEngineFactory(unauthorized)).use { api ->
            try { api.models(conn) { true }; fail() }
            catch (e: VoiceFailure) {
                assertEquals(VoiceFailure.Reason.AUTH, e.reason)
                assertFalse(e.stackTraceToString().contains("PRIVATE_TOKEN"))
            }
            assertEquals(1, unauthorized.requests.size)
        }
    }
}

/** Factory construction gives the fixture the same engine ownership as HttpClient(OkHttp). */
internal fun voiceEngineFactory(engine: FixtureEngine) = object : HttpClientEngineFactory<HttpClientEngineConfig> {
    override fun create(block: HttpClientEngineConfig.() -> Unit): HttpClientEngine {
        engine.config.apply(block)
        return engine
    }
}
