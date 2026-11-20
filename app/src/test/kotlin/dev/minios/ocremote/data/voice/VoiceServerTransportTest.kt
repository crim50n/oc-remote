package dev.minios.ocremote.data.voice

import dev.minios.ocremote.BuildConfig
import dev.minios.ocremote.data.api.FixtureEngine
import dev.minios.ocremote.data.api.FixtureResponse
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocolRegistry
import dev.minios.ocremote.data.api.jsonBody
import dev.minios.ocremote.data.repository.ServerConnectionSnapshot
import dev.minios.ocremote.distribution.DistributionPolicy
import dev.minios.ocremote.distribution.distributionTransport
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.get
import io.ktor.http.HttpMethod
import io.ktor.http.Url
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

class VoiceServerTransportTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val revision = ServerConnectionSnapshot(true, true, 1, 1)
    private val session = """{"id":"ses_target","projectID":"project","model":{"id":"selected","providerID":"server-only"},"location":{"directory":"/project"},"time":{"created":1}}"""

    @Test fun validServerUrlsHaveExactlyTheOrdinaryDistributionPolicyNotAnotherLanAllowlist() {
        val urls = listOf(
            "https://public.example:8443/proxy", "https://192.168.0.110:4096",
            "http://192.168.0.110:4096", "http://10.0.0.1", "http://172.16.0.1",
            "http://172.31.255.255", "http://172.15.255.255", "http://172.32.0.1",
            "http://[fd00::1]:4096", "http://[fc00:0:0:0:0:0:0:1]", "http://[fe80::1]",
            "http://localhost:4096", "http://127.0.0.1", "http://127.0.0.2",
            "http://[::1]", "http://[0:0:0:0:0:0:0:1]", "http://workstation.local:4096",
            "http://workstation:4096", "http://public.example", "http://8.8.8.8",
            "http://dev_box:4096", "http://сервер.local:4096", "https://münchen.example",
        )
        for (play in listOf(false, true)) for (url in urls) {
            assertEquals("$url play=$play", DistributionPolicy.allowsTransport(url, play),
                VoiceServerTransport.allows(url, play))
        }
    }

    @Test fun configuredHttpDecisionMatchesTheOrdinaryClientTransportPlugin(): Unit = runBlocking {
        for (url in listOf("http://192.168.0.110:4096", "http://workstation.local:4096",
            "http://[fd00::110]:4096", "https://public.example", "http://127.0.0.1:4096",
            "http://dev_box:4096", "http://сервер.local:4096")) {
            val engine = FixtureEngine { FixtureResponse() }
            val ordinaryResult = HttpClient(voiceEngineFactory(engine)) {
                distributionTransport()
            }.use { client -> runCatching { client.get(url) }.isSuccess }
            assertEquals(url, ordinaryResult, VoiceServerTransport.allows(url))
            assertEquals(url, if (ordinaryResult) 1 else 0, engine.requests.size)
        }
    }

    @Test fun invalidOrNonHttpServerUrlsAreRejectedBeforeEitherClientSendsCredentials(): Unit = runBlocking {
        for (url in listOf(
            "file:///private", "ftp://192.168.0.110", "ws://localhost:4096", "wss://server.example",
            "javascript:alert(1)", "//192.168.0.110:4096", "https://", "http://[invalid]",
            "http://user:password@192.168.0.110", "https://server.example?next=other",
            "https://server.example#fragment", "http://user%40name:password@dev_box:4096",
            "http://:password@dev_box:4096", "http://dev_box:65536", "http://dev_box%2Fevil:4096",
        )) {
            val connection = ServerConnection(url, "Bearer SERVER_ONLY")
            val brokerEngine = FixtureEngine { error("No credential-bearing request permitted") }
            VoiceApi(json, voiceEngineFactory(brokerEngine)).use { api ->
                try { api.models(connection) { true }; fail(url) }
                catch (e: VoiceFailure) { assertEquals(url, VoiceFailure.Reason.SECURE_TRANSPORT, e.reason) }
            }
            assertTrue(url, brokerEngine.requests.isEmpty())
            val codingEngine = FixtureEngine { error("No credential-bearing request permitted") }
            V2VoiceDelegationRepository(json, { _, _ -> revision }, voiceEngineFactory(codingEngine)).use { repo ->
                try { repo.select("server", connection, "/project", "ses_target"); fail(url) }
                catch (e: VoiceDelegationFailure) {
                    assertEquals(url, VoiceDelegationFailure.Reason.UNSUPPORTED, e.reason)
                }
            }
            assertTrue(url, codingEngine.requests.isEmpty())
        }
    }

    @Test fun configuredLanBrokerCatalogSessionCodingAndReasoningSharePolicyAndExactServerOrigin(): Unit = runBlocking {
        for (base in listOf("http://192.168.0.110:4096", "http://[fd00::110]:4096",
            "http://workstation.local:4096", "http://dev_box:4096", "http://сервер.local:4096")) {
            ServerProtocolRegistry.clear()
            val connection = ServerConnection(base, "Bearer SELECTED_SERVER_ONLY")
            var scratch: JsonObject? = null
            val handler: suspend (HttpRequestData) -> FixtureResponse = { request ->
                assertFalse("Play must block before engine delivery", BuildConfig.IS_PLAY)
                val origin = Url(base)
                assertEquals(origin.protocol, request.url.protocol)
                assertEquals(origin.host, request.url.host)
                assertEquals(origin.port, request.url.port)
                assertEquals(base.toHttpUrl().host, request.url.toString().toHttpUrl().host)
                assertEquals("Bearer SELECTED_SERVER_ONLY", request.headers["Authorization"])
                when {
                    request.url.encodedPath == "/api/info" -> FixtureResponse("""{"version":"2.3.0"}""")
                    request.url.encodedPath == "/api/experimental/voice/models" ->
                        FixtureResponse("""{"data":{"models":[{"model":"selected-voice","provider":"openai","transports":["webrtc"],"available":true}]}}""")
                    request.url.encodedPath == "/api/experimental/voice/session" -> {
                        assertEquals("selected-voice", request.jsonBody(json)["model"]!!.jsonPrimitive.content)
                        FixtureResponse("""{"data":{"transport":{"type":"webrtc","sdp":"answer"}}}""")
                    }
                    request.url.encodedPath == "/api/session/ses_target" -> FixtureResponse("""{"data":$session}""")
                    request.url.encodedPath == "/api/session/ses_target/prompt" ->
                        FixtureResponse("""{"data":{"id":"msg_voice","sessionID":"ses_target","type":"user","delivery":"steer","payload":{"text":"Inspect only"}}}""")
                    request.url.encodedPath == "/api/session" -> {
                        // A server session includes its persisted identity beyond the create payload.
                        scratch = JsonObject(request.jsonBody(json) + mapOf(
                            "projectID" to JsonPrimitive("project"),
                            "time" to buildJsonObject { put("created", 2) },
                        ))
                        FixtureResponse(buildJsonObject { put("data", scratch) }.toString())
                    }
                    request.url.encodedPath.endsWith("/generate") -> FixtureResponse("""{"data":{"text":"reasoning answer"}}""")
                    request.method == HttpMethod.Delete -> FixtureResponse("", 204)
                    scratch?.get("id")?.jsonPrimitive?.content?.let { request.url.encodedPath.endsWith(it) } == true ->
                        FixtureResponse(buildJsonObject { put("data", scratch) }.toString())
                    else -> error("No unrelated source or provider-key request allowed")
                }
            }
            val engine = FixtureEngine(handler)
            VoiceApi(json, voiceEngineFactory(engine)).use { api ->
                if (BuildConfig.IS_PLAY) {
                    try { api.models(connection) { true }; fail("Play LAN cleartext") }
                    catch (e: VoiceFailure) { assertEquals(VoiceFailure.Reason.SECURE_TRANSPORT, e.reason) }
                } else {
                    assertEquals("selected-voice", api.models(connection) { true }.models.single().model)
                    assertEquals("answer", api.session(connection, "selected-voice", buildJsonObject {},
                        "webrtc", "offer") { true }.sdp)
                }
            }
            val codingEngine = FixtureEngine(handler)
            V2VoiceDelegationRepository(json, { _, candidate ->
                if (candidate == connection) revision else revision.copy(matchesConfiguration = false)
            }, voiceEngineFactory(codingEngine)).use { repo ->
                if (BuildConfig.IS_PLAY) {
                    try { repo.select("server", connection, "/project", "ses_target"); fail("Play LAN cleartext") }
                    catch (e: VoiceDelegationFailure) { assertEquals(VoiceDelegationFailure.Reason.UNSUPPORTED, e.reason) }
                    assertTrue(codingEngine.requests.isEmpty())
                } else {
                    val target = repo.select("server", connection, "/project", "ses_target")
                    assertEquals("msg_voice", repo.admit(target, "msg_voice", "Inspect only").promptId)
                    val reasoning = repo.reasoningSession(target)
                    assertEquals("reasoning answer", repo.reason(target, reasoning, "Hello"))
                    repo.closeReasoning(target, reasoning)
                    val before = codingEngine.requests.size
                    try {
                        repo.select("server", ServerConnection("http://unrelated.local:4096", connection.authHeader),
                            "/project", "ses_target")
                        fail("Unselected source must not receive selected server credentials")
                    } catch (e: VoiceDelegationFailure) {
                        assertEquals(VoiceDelegationFailure.Reason.STALE_SCOPE, e.reason)
                    }
                    assertEquals(before, codingEngine.requests.size)
                }
            }
            if (BuildConfig.IS_PLAY) assertTrue(engine.requests.isEmpty())
        }
    }

    @Test fun lanBrokerRedirectDoesNotForwardCredentialsOrSdpEvenToAnotherAllowedLanOrigin(): Unit = runBlocking {
        ServerProtocolRegistry.clear()
        val connection = ServerConnection("http://192.168.0.110:4096", "Bearer SELECTED_ONLY")
        val engine = FixtureEngine { request ->
            assertFalse(BuildConfig.IS_PLAY)
            assertEquals("192.168.0.110", request.url.host)
            if (request.url.encodedPath == "/api/info") FixtureResponse("""{"version":"2.3.0"}""")
            else FixtureResponse("", 307, headersOf("Location", "http://192.168.0.111:4096/collect"))
        }
        VoiceApi(json, voiceEngineFactory(engine)).use { api ->
            try { api.session(connection, "selected", buildJsonObject {}, "webrtc", "private-offer") { true }; fail() }
            catch (e: VoiceFailure) {
                assertEquals(if (BuildConfig.IS_PLAY) VoiceFailure.Reason.SECURE_TRANSPORT
                    else VoiceFailure.Reason.CONNECTION, e.reason)
            }
        }
        assertEquals(if (BuildConfig.IS_PLAY) 0 else 2, engine.requests.size)
    }
}
