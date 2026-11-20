package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.FixtureEngine
import dev.minios.ocremote.data.api.FixtureResponse
import dev.minios.ocremote.data.api.PromptPart
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocolRegistry
import dev.minios.ocremote.data.api.jsonBody
import dev.minios.ocremote.data.repository.ServerConnectionSnapshot
import io.ktor.http.HttpMethod
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class V2VoiceScreenshotAdmissionTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val connection = ServerConnection("https://coding.example", "Bearer CODING_ONLY")
    private val revision = ServerConnectionSnapshot(true, true, 3, 9)
    private val session = """{"id":"ses_target","projectID":"prj_target","agent":"build","model":{"id":"code-model","providerID":"source/account"},"location":{"directory":"/project"},"time":{"created":1,"busy":2,"idle":3}}"""
    private val image = PromptPart(type = "file", mime = "image/png", filename = "app.png",
        url = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAAB")

    @Test fun screenshotUsesNativeChatFileBodyAndOneExistingCodingPost() = runBlocking {
        ServerProtocolRegistry.clear()
        val engine = FixtureEngine { request ->
            assertEquals("Bearer CODING_ONLY", request.headers["Authorization"])
            when (request.url.encodedPath) {
                "/api/info" -> FixtureResponse("""{"version":"2.2.7"}""")
                "/api/session/ses_target" -> FixtureResponse("""{"data":$session}""")
                "/api/session/ses_target/prompt" -> {
                    assertEquals(HttpMethod.Post, request.method)
                    val body = request.jsonBody(json).jsonObject
                    assertEquals(setOf("id", "text", "delivery", "resume", "files", "agents"), body.keys)
                    assertEquals("msg_screen", body.getValue("id").jsonPrimitive.content)
                    assertEquals("inspect this screen", body.getValue("text").jsonPrimitive.content)
                    assertEquals("queue", body.getValue("delivery").jsonPrimitive.content)
                    assertTrue(body.getValue("resume").jsonPrimitive.boolean)
                    assertTrue(body.getValue("agents").jsonArray.isEmpty())
                    assertEquals(buildJsonArray { add(buildJsonObject {
                        put("uri", image.url); put("name", "app.png")
                    }) }, body["files"])
                    FixtureResponse(buildJsonObject {
                        putJsonObject("data") {
                            put("id", "msg_screen"); put("sessionID", "ses_target"); put("type", "user")
                            put("delivery", "queue")
                            putJsonObject("payload") { put("text", "inspect this screen"); put("files", body.getValue("files")) }
                        }
                    }.toString())
                }
                else -> error("Screenshot must use only the existing coding prompt API")
            }
        }
        V2VoiceDelegationRepository(json, { _, _ -> revision }, voiceEngineFactory(engine)).use { repository ->
            val target = repository.select("server", connection, "/project", "ses_target")
            assertEquals(VoicePromptAdmission("ses_target", "msg_screen"),
                repository.admit(target, "msg_screen", "inspect this screen", "queue", listOf(image)))
        }
        assertEquals(listOf("/api/session/ses_target/prompt"),
            engine.requests.filter { it.method != HttpMethod.Get }.map { it.url.encodedPath })
    }

    @Test fun missingOrChangedFileAcknowledgementIsUncertainWithoutRetryOrTextFallback() = runBlocking {
        for (ackFiles in listOf<JsonElement?>(null, JsonArray(emptyList()),
            buildJsonArray { add(buildJsonObject { put("uri", "data:image/png;base64,OTHER"); put("name", "app.png") }) })) {
            ServerProtocolRegistry.clear()
            val engine = FixtureEngine { request ->
                when (request.url.encodedPath) {
                    "/api/info" -> FixtureResponse("""{"version":"2.2.7"}""")
                    "/api/session/ses_target" -> FixtureResponse("""{"data":$session}""")
                    "/api/session/ses_target/prompt" -> FixtureResponse(buildJsonObject {
                        putJsonObject("data") {
                            put("id", "msg_screen"); put("sessionID", "ses_target"); put("type", "user")
                            put("delivery", "steer")
                            putJsonObject("payload") {
                                put("text", "inspect")
                                ackFiles?.let { put("files", it) }
                            }
                        }
                    }.toString())
                    else -> error("No fallback or retry is permitted")
                }
            }
            V2VoiceDelegationRepository(json, { _, _ -> revision }, voiceEngineFactory(engine)).use { repository ->
                val target = repository.select("server", connection, "/project", "ses_target")
                try {
                    repository.admit(target, "msg_screen", "inspect", "steer", listOf(image))
                    fail("An attachment must be acknowledged exactly")
                } catch (failure: VoiceDelegationFailure) {
                    assertEquals(VoiceDelegationFailure.Reason.UNCERTAIN_ADMISSION, failure.reason)
                }
            }
            assertEquals(1, engine.requests.count { it.method == HttpMethod.Post })
            assertTrue(engine.requests.single { it.method == HttpMethod.Post }.jsonBody(json).jsonObject["files"]!!.jsonArray.isNotEmpty())
        }
    }

    @Test fun arbitraryRemoteFileIsRejectedBeforeAnyPromptRequest() = runBlocking {
        ServerProtocolRegistry.clear()
        val engine = FixtureEngine { request ->
            assertEquals(HttpMethod.Get, request.method)
            when (request.url.encodedPath) {
                "/api/info" -> FixtureResponse("""{"version":"2.2.7"}""")
                "/api/session/ses_target" -> FixtureResponse("""{"data":$session}""")
                else -> error("No attachment transfer or prompt is permitted")
            }
        }
        V2VoiceDelegationRepository(json, { _, _ -> revision }, voiceEngineFactory(engine)).use { repository ->
            val target = repository.select("server", connection, "/project", "ses_target")
            try {
                repository.admit(target, "msg_screen", "inspect", "steer",
                    listOf(image.copy(url = "file:///private/key")))
                fail("Only the approved in-memory PNG is supported")
            } catch (_: IllegalArgumentException) { }
        }
        assertTrue(engine.requests.all { it.method == HttpMethod.Get })
    }
}
