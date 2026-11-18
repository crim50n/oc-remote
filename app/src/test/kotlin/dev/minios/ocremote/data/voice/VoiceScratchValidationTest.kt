package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.FixtureEngine
import dev.minios.ocremote.data.api.FixtureResponse
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocolRegistry
import dev.minios.ocremote.data.api.jsonBody
import dev.minios.ocremote.data.repository.ServerConnectionSnapshot
import io.ktor.http.HttpMethod
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class VoiceScratchValidationTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val connection = ServerConnection("https://fixture.invalid", null)
    private val revision = ServerConnectionSnapshot(true, true, 1, 1)
    private val requested = json.parseToJsonElement("""{"id":"chosen-model","providerID":"chosen-provider"}""").jsonObject
    private val permissions = json.parseToJsonElement("""[{"action":"*","resource":"*","effect":"deny"}]""").jsonArray
    private val original = """{"id":"ses_original","projectID":"project","location":{"directory":"/repo"},
        "model":{"id":"session-model","providerID":"session-provider","variant":"high"},"time":{"created":10}}"""

    @Test fun absentVariantReproducesUpstreamDefaultNormalizationWithoutWeakeningEquality() {
        // packages/core/src/session/info.ts:26-31 returns row.model.variant ?? "default".
        val returned = JsonObject(requested + ("variant" to JsonPrimitive("default")))
        assertNotEquals(requested, returned) // Old exact comparison rejected this documented result.
        assertEquals(returned, voiceReasoningRequestModel(requested))
        val explicit = JsonObject(requested + ("variant" to JsonPrimitive("high")))
        assertEquals(explicit, voiceReasoningRequestModel(explicit))
        assertNotEquals(explicit, returned) // Explicit variants never fall back.
    }

    @Test fun malformedExplicitVariantOrModelReferenceIsNotSilentlyNormalized() {
        for (invalid in listOf(
            JsonObject(requested + ("variant" to JsonNull)),
            JsonObject(requested + ("variant" to JsonPrimitive(1))),
            JsonObject(requested + ("variant" to JsonPrimitive(""))),
            JsonObject(requested + ("target" to buildJsonObject { put("model", "other") })),
            JsonObject(requested + ("providerID" to JsonPrimitive(1))),
        )) {
            try { voiceReasoningRequestModel(invalid); fail("Malformed reference must reject") }
            catch (e: VoiceDelegationFailure) { assertEquals(VoiceDelegationFailure.Reason.PROTOCOL, e.reason) }
        }
    }

    private inner class Harness(
        val mutate: (VoiceScratchOperation, JsonObject) -> JsonObject = { _, data -> data },
        val ack: (JsonObject) -> JsonObject = { buildJsonObject { put("data", it) } },
        val createStatus: Int = 200,
    ) {
        var stored: JsonObject? = null
        var reads = 0
        var creates = 0
        var generations = 0
        val engine = FixtureEngine { request ->
            when {
                request.url.encodedPath == "/api/info" -> FixtureResponse("""{"version":"2.3.0"}""")
                request.url.encodedPath == "/api/session/ses_original" -> FixtureResponse("""{"data":$original}""")
                request.url.encodedPath == "/api/session" -> {
                    assertEquals(HttpMethod.Post, request.method)
                    creates++
                    val body = request.jsonBody(json)
                    assertEquals(permissions, body["permissions"])
                    assertNull(body["parentID"])
                    val model = body.getValue("model").jsonObject
                    assertEquals(JsonPrimitive("default"), model["variant"])
                    // Model the upstream storage-to-wire projection independently of the request echo.
                    val canonical = buildJsonObject {
                        put("id", model.getValue("id")); put("providerID", model.getValue("providerID"))
                        put("variant", model["variant"] ?: JsonPrimitive("default"))
                    }
                    stored = buildJsonObject {
                        put("id", body.getValue("id")); put("title", "Voice reasoning")
                        put("model", canonical); put("permissions", permissions); put("projectID", "project")
                        putJsonObject("metadata") { put("ocRemoteVoiceReasoning", true) }
                        putJsonObject("location") { put("directory", "/repo") }
                        putJsonObject("time") { put("created", 20); put("updated", 20) }
                        put("cost", 0)
                        putJsonObject("tokens") {
                            put("input", 0); put("output", 0); put("reasoning", 0)
                            putJsonObject("cache") { put("read", 0); put("write", 0) }
                        }
                    }
                    FixtureResponse(ack(mutate(VoiceScratchOperation.CREATE_ACK, requireNotNull(stored))).toString(), createStatus)
                }
                request.url.encodedPath.endsWith("/generate") -> {
                    assertTrue(reads >= 2) // Created authoritative read plus generate preflight.
                    generations++
                    FixtureResponse("""{"data":{"text":"{\"type\":\"answer\",\"text\":\"Hello\"}"}}""")
                }
                request.method == HttpMethod.Delete -> FixtureResponse("", 204)
                stored?.get("id")?.jsonPrimitive?.content?.let { request.url.encodedPath.endsWith(it) } == true -> {
                    reads++
                    val operation = if (reads == 1) VoiceScratchOperation.CREATED_READ else VoiceScratchOperation.GENERATE_READ
                    FixtureResponse(buildJsonObject { put("data", mutate(operation, requireNotNull(stored))) }.toString())
                }
                else -> error("Unexpected write, provider call or fallback")
            }
        }

        fun repository(): V2VoiceDelegationRepository {
            ServerProtocolRegistry.clear()
            return V2VoiceDelegationRepository(json, { _, _ -> revision }, voiceEngineFactory(engine))
        }
    }

    @Test fun documented200FullCreateAndOneAuthoritativeReadValidateCanonicalExplicitSelection() = runBlocking {
        val h = Harness()
        h.repository().use { repository ->
            val target = repository.select("server", connection, "/repo", "ses_original")
            val scratch = repository.reasoningSession(target, requested)
            assertEquals(1, h.creates)
            assertEquals(1, h.reads)
            assertEquals(JsonPrimitive("default"), scratch.model["variant"])
            assertEquals(requested["id"], scratch.model["id"])
            assertEquals(requested["providerID"], scratch.model["providerID"])
            repository.reason(target, scratch, "Fixture only")
            repository.closeReasoning(target, scratch)
        }
        assertEquals(1, h.generations)
        assertEquals(1, h.creates)
        assertEquals(2, h.reads)
        assertEquals(1, h.engine.requests.count { it.method == HttpMethod.Delete })
        assertTrue(h.engine.requests.none { it.url.encodedPath.endsWith("/prompt") || "/provider" in it.url.encodedPath })
    }

    @Test fun authoritativeReadRejectsWrongIdParentModelProviderVariantLocationPermissionsAndMarker() = runBlocking {
        val mutations: List<(JsonObject) -> JsonObject> = listOf(
            { JsonObject(it + ("id" to JsonPrimitive("ses_other"))) },
            { JsonObject(it + ("parentID" to JsonPrimitive("ses_original"))) },
            { JsonObject(it + ("model" to JsonObject(it.getValue("model").jsonObject + ("id" to JsonPrimitive("other-model"))))) },
            { JsonObject(it + ("model" to JsonObject(it.getValue("model").jsonObject + ("providerID" to JsonPrimitive("other-provider"))))) },
            { JsonObject(it + ("model" to JsonObject(it.getValue("model").jsonObject + ("variant" to JsonPrimitive("high"))))) },
            { JsonObject(it + ("location" to buildJsonObject { put("directory", "/elsewhere") })) },
            { JsonObject(it + ("permissions" to JsonArray(emptyList()))) },
            { JsonObject(it - "metadata") },
        )
        for (mutate in mutations) {
            val h = Harness(mutate = { operation, data -> if (operation == VoiceScratchOperation.CREATED_READ) mutate(data) else data })
            h.repository().use { repository ->
                val target = repository.select("server", connection, "/repo", "ses_original")
                try { repository.reasoningSession(target, requested); fail("Authoritative mismatch must reject") }
                catch (e: VoiceDelegationFailure) {
                    assertEquals(VoiceDelegationFailure.Reason.PROTOCOL, e.reason)
                    assertEquals(VoiceScratchOperation.CREATED_READ, e.diagnostic.scratchValidation!!.operation)
                    assertFalse(e.diagnostic.scratchValidation!!.valid)
                }
            }
            assertEquals(1, h.creates)
            assertEquals(1, h.reads)
            assertEquals(0, h.generations)
            assertTrue(h.engine.requests.none { it.method == HttpMethod.Delete }) // No guessed cleanup ownership.
        }
    }

    @Test fun createAckMismatchFailsWithoutAuthoritativeFallbackOrReplayAndReportsOnlySafeEqualities() = runBlocking {
        val h = Harness(mutate = { operation, data ->
            if (operation == VoiceScratchOperation.CREATE_ACK) JsonObject(data + ("model" to JsonObject(
                data.getValue("model").jsonObject + ("variant" to JsonPrimitive("PRIVATE_WRONG_VARIANT")),
            ))) else data
        })
        h.repository().use { repository ->
            val target = repository.select("server", connection, "/repo", "ses_original")
            try { repository.reasoningSession(target, requested); fail("Wrong acknowledgement must reject") }
            catch (e: VoiceDelegationFailure) {
                val detail = requireNotNull(e.diagnostic.scratchValidation)
                assertEquals(VoiceScratchOperation.CREATE_ACK, detail.operation)
                assertTrue(detail.modelIdMatch)
                assertTrue(detail.providerMatch)
                assertFalse(detail.variantMatch)
                assertFalse(detail.modelExact)
                val log = voiceFailureLog(e, VoiceTrace(VoiceStage.CALL_SETUP),
                    "00000000-0000-0000-0000-000000000000", VoiceCredentialSource.SERVER_BROKER,
                    VoiceEngine.LIVE, "webrtc", true)
                assertTrue(log.contains("scratchCheck=CREATE_ACK"))
                assertTrue(log.contains("scratchVariantMatch=false"))
                assertFalse(log.contains("PRIVATE_WRONG_VARIANT"))
                assertFalse(log.contains("chosen-model"))
                assertFalse(log.contains("chosen-provider"))
                assertFalse(log.contains("/repo"))
                assertFalse(log.contains("ses_"))
            }
        }
        assertEquals(1, h.creates)
        assertEquals(0, h.reads)
        assertEquals(0, h.generations)
    }

    @Test fun undocumented202OrIdOnlyOrUnknownEnvelopeDoesNotBecomeAnAuthorizedLease() = runBlocking {
        val cases = listOf(
            Harness(createStatus = 202),
            Harness(ack = { buildJsonObject { put("id", it.getValue("id")) } }),
            Harness(ack = { buildJsonObject { putJsonObject("data") { put("id", it.getValue("id")) } } }),
            Harness(ack = { buildJsonObject { put("target", it) } }),
        )
        for (h in cases) {
            h.repository().use { repository ->
                val target = repository.select("server", connection, "/repo", "ses_original")
                try { repository.reasoningSession(target, requested); fail("Unknown success contract must reject") }
                catch (e: VoiceDelegationFailure) { assertEquals(VoiceDelegationFailure.Reason.PROTOCOL, e.reason) }
            }
            assertEquals(1, h.creates)
            assertEquals(0, h.reads)
            assertEquals(0, h.generations)
        }
    }

    @Test fun generationRevalidatesExactScratchIdAndMarkerBeforeSendingPrompt() = runBlocking {
        for (removeMarker in listOf(false, true)) {
            val h = Harness(mutate = { operation, data ->
                if (operation != VoiceScratchOperation.GENERATE_READ) data
                else if (removeMarker) JsonObject(data - "metadata")
                else JsonObject(data + ("id" to JsonPrimitive("ses_other")))
            })
            h.repository().use { repository ->
                val target = repository.select("server", connection, "/repo", "ses_original")
                val scratch = repository.reasoningSession(target, requested)
                try { repository.reason(target, scratch, "Must not send"); fail("Changed scratch must reject") }
                catch (e: VoiceDelegationFailure) {
                    assertEquals(VoiceDelegationFailure.Reason.TARGET_CHANGED, e.reason)
                    assertEquals(VoiceScratchOperation.GENERATE_READ, e.diagnostic.scratchValidation!!.operation)
                }
            }
            assertEquals(0, h.generations)
            assertEquals(1, h.creates)
        }
    }
}
