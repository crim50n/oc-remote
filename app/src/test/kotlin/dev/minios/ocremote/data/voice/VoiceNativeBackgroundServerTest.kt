package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocolRegistry
import dev.minios.ocremote.data.repository.ServerConnectionSnapshot
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.URI
import java.util.UUID

/** Real OpenCode parent/child periods, synthetic reports and MCP; only the model is scripted. */
class VoiceNativeBackgroundServerTest {
    @Test fun selectedAssistantReceivesFinalAfterBackgroundChildNotTheFirstIdle(): Unit = runBlocking {
        assumeTrue(System.getenv("OC_CASCADE_BACKGROUND") == "1")
        val url = requireNotNull(System.getenv("OC_LIVE_V2_URL"))
        require(URI(url).host == "127.0.0.1")
        val directory = requireNotNull(System.getenv("OC_LIVE_V2_PROJECT"))
        require(File(directory, ".oc-remote-api-fixture").readText() == "disposable")
        val original = requireNotNull(System.getenv("OC_CASCADE_TARGET"))
        val evidence = requireNotNull(System.getenv("OC_CASCADE_EVIDENCE"))
        val connection = ServerConnection(url, System.getenv("OC_LIVE_V2_AUTH"))
        val json = Json { ignoreUnknownKeys = true }
        val revision = ServerConnectionSnapshot(true, true, 1, 1)
        ServerProtocolRegistry.clear()
        val client = voiceBrokerClient()
        suspend fun history(): JsonArray = json.parseToJsonElement(client.get("$url/api/session/$original/message?order=asc&limit=100") {
            header(HttpHeaders.Authorization, connection.authHeader)
            header("x-opencode-directory", directory)
        }.bodyAsText()).jsonObject.getValue("data").jsonArray
        V2VoiceDelegationRepository(json, { _, _ -> revision }).use { repository ->
            val target = repository.select("fixture", connection, directory, original)
            val native = VoiceServerAssistant(repository, target, buildJsonObject {
                put("providerID", "fixture"); put("id", "fixture-assistant")
            }, json) { true }
            val worker = VoiceAssistantWorker(native, { name, args -> repository.assistantRead(target, name, args) }) { true }
            try {
                withTimeout(90_000) {
                    val decision = worker.agent.decide(VoiceReasoningInput("CASCADE_BACKGROUND_PROBE", emptyList()))
                        as VoiceReasoningDecision.Delegate
                    assertEquals("coding_background_probe", decision.text)
                    val prompt = "msg_" + UUID.randomUUID().toString().replace("-", "")
                    repository.admit(target, prompt, decision.text)
                    var progressed: JsonArray
                    while (true) {
                        progressed = history()
                        val anchor = progressed.indexOfFirst { it.jsonObject["id"] == JsonPrimitive(prompt) }
                        val after = progressed.drop(anchor + 1)
                        if (anchor >= 0 && after.any { it.toString().contains("INTERMEDIATE_REVIEW_STARTED") } &&
                            after.lastOrNull()?.jsonObject?.get("type") == JsonPrimitive("idle")) break
                        delay(100)
                    }
                    assertSame(VoiceCodingReply.Waiting, repository.reply(target, prompt))
                    val released = client.get(evidence.replace("/evidence", "/release")).bodyAsText()
                    assertTrue(released.contains("released"))
                    val result: VoiceCodingReply.Final
                    while (true) {
                        val candidate = repository.reply(target, prompt)
                        if (candidate is VoiceCodingReply.Final) { result = candidate; break }
                        delay(100)
                    }
                    assertTrue(result.text.contains("CODING_PROBE_RESULT=947"))
                    assertFalse(result.text.contains("INTERMEDIATE_REVIEW_STARTED"))
                    val answer = requireNotNull(decision.resume).invoke(buildJsonObject {
                        put("status", "completed"); put("text", result.text)
                    }.toString()) as VoiceReasoningDecision.Answer
                    assertTrue(answer.text.contains("Selected fixture-assistant"))
                    assertTrue(answer.text.contains("947"))
                    assertEquals(1, history().count { it.jsonObject["id"] == JsonPrimitive(prompt) })
                    assertTrue(history().any { it.jsonObject["type"] == JsonPrimitive("synthetic") })
                }
            } finally { worker.close(); native.close(); client.close() }
        }
    }
}
