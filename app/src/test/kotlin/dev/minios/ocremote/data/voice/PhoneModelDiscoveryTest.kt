package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.FixtureEngine
import dev.minios.ocremote.data.api.FixtureResponse
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class PhoneModelDiscoveryTest {
    private val json = Json { ignoreUnknownKeys = true }
    private fun key() = PhoneVoiceKey.fromUserInput("fixture-model-key".toCharArray())

    @Test fun listReadsOnlyTheExactSelectedApiWithOwnedKeyAndNoWrites() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals(HttpMethod.Get, request.method)
            assertEquals("api.openai.com", request.url.host)
            assertEquals("/v1/models", request.url.encodedPath)
            assertEquals("Bearer fixture-model-key", request.headers[HttpHeaders.Authorization])
            assertEquals("no-store", request.headers[HttpHeaders.CacheControl])
            FixtureResponse("""{"object":"list","data":[
                {"id":"model-z","object":"model","owned_by":"group"},
                {"id":"model-a","object":"model","name":"Friendly A","type":"chat"},
                {"id":"embed-x","object":"model","type":"embedding"}]}""")
        }
        PhoneModelDiscovery(json, voiceEngineFactory(engine)).use { discovery ->
            key().use { credential ->
                val models = discovery.list(credential) { true }
                assertEquals(listOf("embed-x", "model-a", "model-z"), models.map { it.id })
                assertEquals("Friendly A", models[1].name)
                assertEquals("chat", models[1].type)
            }
        }
        assertEquals(1, engine.requests.size)
    }

    @Test fun customEndpointIsExplicitAndDoesNotFallbackToOpenAiOrCodingServer() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals("models.example", request.url.host)
            assertEquals("/openai/v1/models", request.url.encodedPath)
            assertEquals("Bearer fixture-model-key", request.headers[HttpHeaders.Authorization])
            FixtureResponse("""{"data":[{"id":"custom-llm","name":"Custom LLM","type":"chat"}]}""")
        }
        PhoneModelDiscovery(json, voiceEngineFactory(engine)).use { discovery ->
            key().use { assertEquals("custom-llm",
                discovery.list(it, "https://models.example/openai/v1") { true }.single().id) }
        }
    }

    @Test fun malformedAndUnauthorizedListsNeverBecomeInventedChoices() = runBlocking {
        for (body in listOf(
            """{"data":[]}{"data":[]}""",
            """{"error":"secret should never be retained"}""",
            """{"data":[{"id":"bad\nmodel"}]}""",
            """{"data":[{"id":"dup"},{"id":"dup"}]}""",
        )) {
            val engine = FixtureEngine { FixtureResponse(body) }
            PhoneModelDiscovery(json, voiceEngineFactory(engine)).use { discovery ->
                key().use { k ->
                    val failure = runCatching { discovery.list(k) { true } }.exceptionOrNull()
                    assertTrue("Invalid provider response must fail", failure is IOException)
                    assertEquals("Model catalog unavailable", failure?.message)
                    assertFalse(failure.toString().contains("secret"))
                }
            }
        }
        val engine = FixtureEngine { FixtureResponse("""{"error":"API key invalid"}""", status = 401) }
        PhoneModelDiscovery(json, voiceEngineFactory(engine)).use { discovery ->
            key().use { assertTrue(runCatching { discovery.list(it) { true } }.exceptionOrNull() is IOException) }
        }
    }

    @Test fun onlyDynamicallyReturnedVoiceFamiliesCanBeOfferedAsPhoneRoutes() {
        val available = parsePhoneModelCatalogue(json.parseToJsonElement("""
            {"data":[{"id":"gpt-realtime-future-edition"},{"id":"gpt-4.1"},
                     {"id":"gpt-live-1"},{"id":"gpt-live-1.1"},{"id":"gpt-live-1.1-preview"},
                     {"id":"image-generation-model"}]}
        """))
        val offered = available.filter { supportedPhoneVoiceModel(it.id) }
        assertEquals(setOf("gpt-realtime-future-edition", "gpt-live-1", "gpt-live-1.1"),
            offered.map { it.id }.toSet())
        assertTrue(supportedRealtimePhoneModel("gpt-realtime-future-edition"))
        assertFalse(supportedPhoneVoiceModel("gpt-4.1"))
        // A name matching the family is not sufficient for display; absent IDs are not invented.
        val absent = parsePhoneModelCatalogue(json.parseToJsonElement("""{"data":[]}"""))
        assertTrue(absent.filter { supportedPhoneVoiceModel(it.id) }.isEmpty())
    }

    @Test fun liveOnePointOneIsOfferedOnlyWhilePresentInTheDynamicCatalogue() = runBlocking {
        var body = """{"data":[{"id":"gpt-live-1.1","name":"GPT-Live 1.1"},
            {"id":"gpt-live-1"},{"id":"gpt-live-1.10"},{"id":"gpt-live-2"}]}"""
        val engine = FixtureEngine { request ->
            assertEquals(HttpMethod.Get, request.method)
            assertEquals("api.openai.com", request.url.host)
            assertEquals("/v1/models", request.url.encodedPath)
            assertEquals("Bearer fixture-model-key", request.headers[HttpHeaders.Authorization])
            assertEquals("no-store", request.headers[HttpHeaders.CacheControl])
            FixtureResponse(body)
        }
        PhoneModelDiscovery(json, voiceEngineFactory(engine)).use { discovery ->
            key().use { credential ->
                val available = discovery.list(credential) { true }
                val offered = available.filter { supportedPhoneVoiceModel(it.id) }
                assertEquals(setOf("gpt-live-1", "gpt-live-1.1"), offered.map { it.id }.toSet())
                assertEquals("GPT-Live 1.1", offered.single { it.id == "gpt-live-1.1" }.name)
                assertTrue(available.any { it.id == "gpt-live-1.10" })
                assertFalse(supportedLivePhoneModel("gpt-live-1.10"))
                assertFalse(supportedLivePhoneModel("gpt-live-2"))
                body = """{"data":[{"id":"gpt-live-1"}]}"""
                assertEquals(listOf("gpt-live-1"),
                    discovery.list(credential) { true }.filter { supportedPhoneVoiceModel(it.id) }.map { it.id })
            }
        }
        assertEquals(2, engine.requests.size)
    }

    @Test fun cancelledCredentialRevisionRejectsCatalogAndDoesNotLeakContent() = runBlocking {
        val engine = FixtureEngine { FixtureResponse("""{"data":[{"id":"only-real-model"}]}""") }
        PhoneModelDiscovery(json, voiceEngineFactory(engine)).use { discovery ->
            key().use { k ->
                assertEquals("only-real-model", discovery.list(k) { true }.single().id)
                assertThrows(CancellationException::class.java) {
                    runBlocking { discovery.list(k) { false } }
                }
            }
        }
        Unit
    }
}
