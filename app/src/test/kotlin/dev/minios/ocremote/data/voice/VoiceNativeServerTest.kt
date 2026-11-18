package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocolRegistry
import dev.minios.ocremote.data.repository.ServerConnectionSnapshot
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Opt-in: actual OpenCode native loop/MCP transport, deterministic local provider, no paid inference. */
class VoiceNativeServerTest {
    @Test fun nativeAssistantReadsExistingSessionWithSelectedProviderAndCompletesToolLoop(): Unit = runBlocking {
        val url = System.getenv("OC_LIVE_V2_URL")
        assumeTrue("Run the disposable cascade native fixture", url != null && System.getenv("OC_CASCADE_TARGET") != null)
        require(java.net.URI(url!!).host == "127.0.0.1")
        val directory = requireNotNull(System.getenv("OC_LIVE_V2_PROJECT"))
        require(File(directory, ".oc-remote-api-fixture").readText() == "disposable")
        val original = requireNotNull(System.getenv("OC_CASCADE_TARGET"))
        val connection = ServerConnection(url, System.getenv("OC_LIVE_V2_AUTH"))
        val json = Json { ignoreUnknownKeys = true }
        ServerProtocolRegistry.clear()
        val revision = ServerConnectionSnapshot(true, true, 1, 1)
        val client = voiceBrokerClient()
        suspend fun read(path: String): JsonObject = json.parseToJsonElement(client.get(url + path) {
            header(HttpHeaders.Authorization, connection.authHeader)
            header("x-opencode-directory", directory)
        }.bodyAsText()).jsonObject
        V2VoiceDelegationRepository(json, { _, _ -> revision }).use { repository ->
            val target = repository.select("fixture", connection, directory, original)
            val before = read("/api/session/$original/message?order=desc&limit=20")
            val model = target.identity.model
            val native = VoiceServerAssistant(repository, target, buildJsonObject {
                put("providerID", "fixture"); put("id", "fixture-assistant")
            }, json) { true }
            var reads = 0
            val worker = VoiceAssistantWorker(native, { name, args ->
                reads++; repository.assistantRead(target, name, args)
            }) { true }
            try {
                val answer = withTimeout(60_000) {
                    worker.agent.decide(VoiceReasoningInput("Analyze the verified test count in this session; read-only.", emptyList()))
                }
                assertTrue(answer is VoiceReasoningDecision.Answer)
                assertTrue((answer as VoiceReasoningDecision.Answer).text.contains("731"))
                assertTrue(answer.text.contains("fixture-assistant"))
                assertEquals(1, reads)
                assertEquals(before, read("/api/session/$original/message?order=desc&limit=20"))
                assertEquals(model, read("/api/session/$original")["data"]!!.jsonObject["model"])
                val evidence = json.parseToJsonElement(client.get(requireNotNull(System.getenv("OC_CASCADE_EVIDENCE"))).bodyAsText()).jsonObject
                val calls = evidence["requests"]!!.jsonArray.filter { it.jsonObject["model"] == JsonPrimitive("fixture-assistant") }
                assertTrue(calls.size >= 2)
                assertTrue(calls.last().jsonObject["has_history_fact"]!!.jsonPrimitive.boolean)
                assertTrue(calls.first().jsonObject["tool_names"]!!.jsonArray.all {
                    it.jsonPrimitive.content.startsWith("voice_")
                })
                // Drive the actual Live actor + native backend + coding bridge + backend continuation.
                // Only provider audio and language generation are scripted; OpenCode and MCP are real.
                val mediaScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val media = VoiceMediaCoordinator(mediaScope, repository, VoiceDelegationProtocol(json), pollMs = 100)
                val attachment = media.attach(VoiceCallIdentity("native-integration", 1), target,
                    VoiceEngine.LIVE, "webrtc", { true }, {}, {}, reasoning = worker.agent)
                val sent = Channel<JsonObject>(Channel.UNLIMITED)
                val pump = mediaScope.launch { attachment.pump { events -> events.all { sent.trySend(it).isSuccess } } }
                try {
                    // Actual coordinator/native MCP round after a greeting and a voice reply.
                    // The old coordinator rejected this everyday exchange before calling any model.
                    fun fragment(id: String, text: String, start: Long, end: Long, user: Boolean = true) = buildJsonObject {
                        put("type", if (user) "session.input_transcript.delta" else "session.output_transcript.delta")
                        put("event_id", id); put("delta", text); put("start_ms", start); put("end_ms", end)
                    }
                    attachment.receive(fragment("greeting", "Hello!", 0, 800))
                    attachment.receive(fragment("voice-greeting", "How can I help?", 900, 2100, false))
                    attachment.receive(fragment("read-question", "Analyze this session and its test count, read only.", 5000, 8000))
                    attachment.receive(buildJsonObject {
                        put("type", "session.delegation.created"); put("event_id", "read-event"); put("offset_ms", 9000)
                        putJsonObject("delegation") { put("id", "native_read"); put("type", "delegation"); put("target", "client") }
                    })
                    withTimeout(60_000) {
                        val answer = StringBuilder()
                        while (!answer.contains("731 tests passed")) {
                            val event = sent.receive()
                            assertEquals(JsonPrimitive("native_read"), event["delegation_id"])
                            answer.append(event.getValue("content").jsonPrimitive.content)
                            attachment.receive(buildJsonObject {
                                put("type", "session.commentary.appended"); put("client_event_id", event.getValue("event_id"))
                            })
                        }
                    }
                    assertEquals(2, reads)
                    assertEquals(before, read("/api/session/$original/message?order=desc&limit=20"))
                    attachment.receive(fragment("action-preface", "Please, ", 9100, 9300))
                    attachment.receive(fragment("action-backchannel", "Go ahead.", 9400, 9600, false))
                    attachment.receive(buildJsonObject {
                        put("type", "session.input_transcript.delta"); put("event_id", "input_probe")
                        put("delta", "CASCADE_CODING_PROBE"); put("start_ms", 10000); put("end_ms", 11000)
                    })
                    attachment.receive(buildJsonObject {
                        put("type", "session.delegation.created"); put("event_id", "event_probe"); put("offset_ms", 12000)
                        putJsonObject("delegation") { put("id", "native_probe"); put("type", "delegation"); put("target", "client") }
                    })
                    val returned = withTimeout(60_000) {
                        val text = StringBuilder()
                        while (!text.contains("no files changed")) {
                            val event = sent.receive()
                            assertEquals(JsonPrimitive("session.commentary.append"), event["type"])
                            assertEquals(JsonPrimitive("native_probe"), event["delegation_id"])
                            text.append(event.getValue("content").jsonPrimitive.content)
                            attachment.receive(buildJsonObject {
                                put("type", "session.commentary.appended"); put("client_event_id", event.getValue("event_id"))
                            })
                        }
                        text.toString()
                    }
                    assertTrue(returned.contains("Selected fixture-assistant reviewed CODING_PROBE_RESULT=947"))
                    val after = read("/api/session/$original/message?order=desc&limit=20")["data"]!!.jsonArray
                    assertEquals(before["data"]!!.jsonArray.count { it.jsonObject["type"] == JsonPrimitive("user") } + 1,
                        after.count { it.jsonObject["type"] == JsonPrimitive("user") })
                    assertEquals(model, read("/api/session/$original")["data"]!!.jsonObject["model"])
                    val finalEvidence = json.parseToJsonElement(client.get(requireNotNull(System.getenv("OC_CASCADE_EVIDENCE"))).bodyAsText()).jsonObject
                    val allCalls = finalEvidence.getValue("requests").jsonArray
                    assertEquals(2, allCalls.count { it.jsonObject["model"] == JsonPrimitive("fixture-main") })
                    assertEquals(JsonPrimitive(true), allCalls.last().jsonObject["has_coding_fact"])
                    assertEquals(JsonPrimitive("fixture-assistant"), allCalls.last().jsonObject["model"])
                } finally { media.close(); pump.cancelAndJoin(); mediaScope.cancel(); sent.close() }

            } finally { worker.close(); native.close(); client.close() }
        }
    }
}
