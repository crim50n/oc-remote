package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.FixtureEngine
import dev.minios.ocremote.data.api.FixtureResponse
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocolRegistry
import dev.minios.ocremote.data.repository.ServerConnectionSnapshot
import io.ktor.http.HttpMethod
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class VoiceScratchAuthoritativeTargetTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val connection = ServerConnection("https://fixture.invalid", null)
    private val revision = ServerConnectionSnapshot(true, true, 1, 1)
    private fun session(metadata: String = "{}") =
        """{"id":"ses_original","projectID":"project","title":"Voice reasoning",
            "model":{"id":"model","providerID":"provider"},"location":{"directory":"/repo"},
            "time":{"created":10},"metadata":$metadata}"""

    private suspend fun rejected(block: suspend () -> Unit) {
        try {
            block()
            fail("An internal session must not be authorized as the coding target")
        } catch (e: VoiceDelegationFailure) {
            assertEquals(VoiceDelegationFailure.Reason.UNSUPPORTED, e.reason)
        }
    }

    @Test fun authoritativeSelectionRejectsMarkedTargetBeforeAnyWrite() = runBlocking {
        ServerProtocolRegistry.clear()
        val engine = FixtureEngine { request ->
            when (request.url.encodedPath) {
                "/api/info" -> FixtureResponse("""{"version":"2.3.0"}""")
                "/api/session/ses_original" ->
                    FixtureResponse("""{"data":${session("""{"ocRemoteVoiceReasoning":true}""")}}""")
                else -> error("Marked target must never reach media, scratch creation or coding")
            }
        }
        V2VoiceDelegationRepository(json, { _, _ -> revision }, voiceEngineFactory(engine)).use { repository ->
            rejected { repository.select("server", connection, "/repo", "ses_original") }
        }
        assertTrue(engine.requests.all { it.method == HttpMethod.Get })
    }

    @Test fun preflightRejectsNewAuthoritativeMarkerEvenWhenCachedSelectionWasOrdinary() = runBlocking {
        ServerProtocolRegistry.clear()
        var reads = 0
        val engine = FixtureEngine { request ->
            when (request.url.encodedPath) {
                "/api/info" -> FixtureResponse("""{"version":"2.3.0"}""")
                "/api/session/ses_original" -> FixtureResponse("""{"data":${session(
                    if (++reads == 1) "{}" else """{"ocRemoteVoiceReasoning":true}""",
                )}}""")
                else -> error("Preflight must reject before any write")
            }
        }
        V2VoiceDelegationRepository(json, { _, _ -> revision }, voiceEngineFactory(engine)).use { repository ->
            val target = repository.select("server", connection, "/repo", "ses_original")
            rejected { repository.preflight(target, requireIdle = false) }
        }
        assertEquals(2, reads)
        assertTrue(engine.requests.all { it.method == HttpMethod.Get })
    }

    @Test fun contextAndReasoningModelBearingReadsCannotBypassMarkerBetweenOrdinaryPreflights() = runBlocking {
        for (reasoning in listOf(false, true)) {
            ServerProtocolRegistry.clear()
            var reads = 0
            val engine = FixtureEngine { request ->
                when (request.url.encodedPath) {
                    "/api/info" -> FixtureResponse("""{"version":"2.3.0"}""")
                    "/api/session/ses_original" -> FixtureResponse("""{"data":${session(
                        if (++reads == 3) """{"ocRemoteVoiceReasoning":true}""" else "{}",
                    )}}""")
                    else -> error("A/B/A marker change must reject before history, scratch creation or coding")
                }
            }
            V2VoiceDelegationRepository(json, { _, _ -> revision }, voiceEngineFactory(engine)).use { repository ->
                val target = repository.select("server", connection, "/repo", "ses_original")
                rejected {
                    if (reasoning) repository.reasoningSession(target) else repository.context(target)
                }
            }
            assertEquals(3, reads)
            assertTrue(engine.requests.all { it.method == HttpMethod.Get })
        }
    }

    @Test fun identicalTitleMissingFalseMalformedAndNestedFlagsRemainValidOrdinaryTargets() = runBlocking {
        for (metadata in listOf("{}", "null", "\"true\"", """{"ocRemoteVoiceReasoning":false}""",
            """{"ocRemoteVoiceReasoning":"true"}""", """{"ocRemoteVoiceReasoning":1}""",
            """{"target":{"ocRemoteVoiceReasoning":true}}""")) {
            ServerProtocolRegistry.clear()
            val engine = FixtureEngine { request ->
                when (request.url.encodedPath) {
                    "/api/info" -> FixtureResponse("""{"version":"2.3.0"}""")
                    "/api/session/ses_original" -> FixtureResponse("""{"data":${session(metadata)}}""")
                    else -> error("Only ordinary target selection/preflight reads are allowed")
                }
            }
            V2VoiceDelegationRepository(json, { _, _ -> revision }, voiceEngineFactory(engine)).use { repository ->
                val target = repository.select("server", connection, "/repo", "ses_original")
                repository.preflight(target, requireIdle = false)
            }
            assertTrue(engine.requests.all { it.method == HttpMethod.Get })
        }
    }
}
