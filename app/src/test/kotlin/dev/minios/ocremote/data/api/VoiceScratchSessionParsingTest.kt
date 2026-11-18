package dev.minios.ocremote.data.api

import dev.minios.ocremote.data.repository.EventReducer
import dev.minios.ocremote.data.repository.compactSessionForCache
import dev.minios.ocremote.domain.model.FavoriteSessionSnapshot
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.SseEvent
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class VoiceScratchSessionParsingTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val connection = ServerConnection("https://fixture.invalid", null)
    private val raw = """{"id":"ses_scratch","projectID":"project","title":"Voice reasoning",
        "location":{"directory":"/repo"},"time":{"created":10,"updated":10},
        "metadata":{"ocRemoteVoiceReasoning":true,"private":{"token":"DO_NOT_RETAIN"}}}"""

    @Test fun actualRestListAndDetailAdaptersRetainOnlyExplicitMarker() = runBlocking {
        val engine = FixtureEngine { request ->
            when (request.url.encodedPath) {
                "/api/session" -> FixtureResponse("""{"data":[$raw]}""")
                "/api/session/ses_scratch" -> FixtureResponse("""{"data":$raw}""")
                else -> error("Only fixture session reads are allowed")
            }
        }
        fixtureClient(engine, json).use { client ->
            val api = OpenCodeV2Api(client, json)
            val list = api.sessions(connection).single()
            val detail = api.session(connection, "ses_scratch")
            assertEquals(list, detail)
            assertTrue(list.isVoiceReasoning)
            assertFalse(json.encodeToString(list).contains("DO_NOT_RETAIN"))
            assertFalse(json.encodeToString(list).contains("private"))
        }
    }

    @Test fun markerMustBeBooleanTrueAtTheExactSessionMetadataKeyAcrossRestAndSse() {
        val malformed = listOf(
            "null", "false", "true", "1", "\"true\"", "[]",
            """{"ocRemoteVoiceReasoning":false}""",
            """{"ocRemoteVoiceReasoning":"true"}""",
            """{"ocRemoteVoiceReasoning":1}""",
            """{"ocRemoteVoiceReasoning":{"ocRemoteVoiceReasoning":true}}""",
            """{"target":{"ocRemoteVoiceReasoning":true}}""",
            """{"metadata":{"ocRemoteVoiceReasoning":true}}""",
            """[{"ocRemoteVoiceReasoning":true}]""",
        )
        for (metadata in malformed + """{"ocRemoteVoiceReasoning":true}""") {
            val expected = metadata == """{"ocRemoteVoiceReasoning":true}"""
            val value = json.parseToJsonElement(
                """{"id":"ses_scratch","sessionID":"ses_scratch","projectID":"project",
                    "title":"Voice reasoning","location":{"directory":"/repo"},
                    "ocRemoteVoiceReasoning":true,"metadata":$metadata}""",
            ).jsonObject
            val projected = readV2Response(json, """{"data":$value}""".reader(), "/api/session/ses_scratch")
                .jsonObject.getValue("data").jsonObject
            assertEquals(metadata, expected, V2Protocol.session(json, projected).isVoiceReasoning)
            assertEquals(metadata, expected, V2Protocol.session(json, value).isVoiceReasoning)
            val event = parseV2SseEvent(buildJsonObject {
                put("type", "session.created"); put("created", 10); put("data", value)
                putJsonObject("metadata") { put("ocRemoteVoiceReasoning", true) }
            }, json) as SseEvent.SessionCreated
            assertEquals(metadata, expected, event.info.isVoiceReasoning)
        }
    }

    @Test fun missingMarkerAndTopLevelOrEnvelopeFlagsDoNotClassifyByTitle() {
        val value = json.parseToJsonElement(raw).jsonObject
            .let { JsonObject(it - "metadata" + ("ocRemoteVoiceReasoning" to JsonPrimitive(true))) }
        assertFalse(V2Protocol.session(json, value).isVoiceReasoning)
        val event = parseV2SseEvent(buildJsonObject {
            put("type", "session.created"); put("created", 10)
            put("data", JsonObject(value + ("sessionID" to JsonPrimitive("ses_scratch"))))
            putJsonObject("metadata") { put("ocRemoteVoiceReasoning", true) }
        }, json) as SseEvent.SessionCreated
        assertFalse(event.info.isVoiceReasoning)
    }

    @Test fun cacheCompactionSerializationAndFavoriteSnapshotRoundTripsRetainMarker() {
        val session = V2Protocol.session(json, json.parseToJsonElement(raw).jsonObject)
        val reducer = EventReducer()
        reducer.setSessions("server", listOf(session))
        val cached = compactSessionForCache(reducer.sessions.value.single())
        assertTrue(cached.isVoiceReasoning)
        assertTrue(json.decodeFromString<Session>(json.encodeToString(cached)).isVoiceReasoning)
        val favorite = FavoriteSessionSnapshot.from(cached)
        assertTrue(json.decodeFromString<FavoriteSessionSnapshot>(json.encodeToString(favorite)).toSession().isVoiceReasoning)
        // Existing caches without metadata remain valid ordinary sessions.
        assertFalse(json.decodeFromString<Session>("""{"id":"ses_old","time":{"created":1,"updated":1}}""").isVoiceReasoning)
    }

    @Test fun cacheMetadataDecoderSafelyIgnoresMalformedOrUnrelatedAnnotations() {
        for (metadata in listOf("null", "\"true\"", """{"ocRemoteVoiceReasoning":"true"}""",
            """{"target":{"ocRemoteVoiceReasoning":true}}""")) {
            assertFalse(json.decodeFromString<Session>(
                """{"id":"ses_old","time":{"created":1,"updated":1},"metadata":$metadata}""",
            ).isVoiceReasoning)
        }
    }
}
