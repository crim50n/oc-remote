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
import java.util.concurrent.atomic.AtomicInteger

/** Explicit opt-in, real provider. Synthetic caller audio; original chat is strictly read-only. */
class VoiceRealProviderAcceptanceTest {
    @Test fun realLiveConversationReadsTheSelectedSessionThroughTheChosenServerModel(): Unit = runBlocking {
        assumeTrue(System.getenv("OC_VOICE_ACCEPTANCE") == "read-only")
        val serverUrl = requireNotNull(System.getenv("OC_ACCEPT_SERVER"))
        val relay = requireNotNull(System.getenv("OC_ACCEPT_RELAY"))
        require(listOf(serverUrl, relay).all { java.net.URI(it).host == "127.0.0.1" })
        val relayKey = requireNotNull(System.getenv("OC_ACCEPT_RELAY_KEY"))
        val connection = ServerConnection(serverUrl, System.getenv("OC_ACCEPT_AUTH"))
        val directory = requireNotNull(System.getenv("OC_ACCEPT_DIRECTORY"))
        val sessionId = requireNotNull(System.getenv("OC_ACCEPT_SESSION"))
        val modelId = requireNotNull(System.getenv("OC_ACCEPT_MODEL"))
        val json = Json { ignoreUnknownKeys = true }
        val client = voiceBrokerClient()
        val reads = AtomicInteger()
        val admitted = AtomicInteger()
        ServerProtocolRegistry.clear()
        suspend fun relay(path: String, body: JsonElement? = null): JsonObject {
            val response = if (body == null) client.get(relay + path) { header("X-Fixture-Key", relayKey) }
            else client.post(relay + path) {
                header("X-Fixture-Key", relayKey); contentType(ContentType.Application.Json); setBody(body.toString())
            }
            check(response.status.isSuccess()) { "Local media relay HTTP ${response.status.value}" }
            return json.parseToJsonElement(response.bodyAsText()).jsonObject
        }
        suspend fun history(): JsonArray {
            val response = client.get("$serverUrl/api/session/$sessionId/message?order=desc&limit=8") {
                connection.authHeader?.let { header(HttpHeaders.Authorization, it) }
                header("x-opencode-directory", directory)
            }
            check(response.status.isSuccess())
            return json.parseToJsonElement(response.bodyAsText()).jsonObject.getValue("data").jsonArray
        }
        V2VoiceDelegationRepository(json, { _, _ -> ServerConnectionSnapshot(true, true, 1, 1) }).use { repository ->
            val target = repository.select("acceptance", connection, directory, sessionId)
            val before = history()
            val native = VoiceServerAssistant(repository, target, buildJsonObject {
                put("providerID", "openai"); put("id", modelId)
            }, json) { true }
            val worker = VoiceAssistantWorker(native, { name, arguments ->
                repository.assistantRead(target, name, arguments).also { reads.incrementAndGet() }
            }) { true }
            val readOnly = object : VoiceDelegationRepository {
                override fun isCurrent(target: VoiceCodingTarget) = repository.isCurrent(target)
                override suspend fun preflight(target: VoiceCodingTarget, requireIdle: Boolean) = repository.preflight(target, requireIdle)
                override suspend fun pending(target: VoiceCodingTarget) = repository.pending(target)
                override suspend fun reply(target: VoiceCodingTarget, promptId: String): VoiceCodingReply = error("No coding task allowed")
                override suspend fun admit(target: VoiceCodingTarget, promptId: String, text: String): VoicePromptAdmission {
                    admitted.incrementAndGet()
                    throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.UNSUPPORTED)
                }
            }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val media = VoiceMediaCoordinator(scope, readOnly, VoiceDelegationProtocol(json))
            val attachment = media.attach(VoiceCallIdentity("real-acceptance", 1), target, VoiceEngine.LIVE, "webrtc",
                { true }, {}, {}, reasoning = worker.agent)
            val outgoing = Channel<List<JsonObject>>(32)
            val failure = CompletableDeferred<Throwable>()
            val pump = scope.launch {
                try { attachment.pump { outgoing.trySend(it).isSuccess } }
                catch (e: Exception) { failure.complete(e) }
            }
            val writer = scope.launch {
                try { for (events in outgoing) relay("/send", JsonArray(events)) }
                catch (e: Exception) { failure.complete(e) }
            }
            var lastStatus = buildJsonObject {}
            try {
                val session = VoiceDelegationProtocol(json).session(VoiceEngine.LIVE,
                    voiceSession(VoiceEngine.LIVE, "Speak English. Keep the result short. This is a read-only voice test."),
                    repository.context(target), repository::isCurrent)
                relay("/configure", session)
                withTimeout(150_000) {
                    while (true) {
                        if (failure.isCompleted) throw failure.await()
                        val batch = relay("/events")
                        batch.getValue("events").jsonArray.forEach { attachment.receive(it.jsonObject) }
                        lastStatus = batch.getValue("status").jsonObject
                        check(lastStatus["failed"] != JsonPrimitive(true)) { "Live media transport failed" }
                        if (lastStatus["spokenResult"] == JsonPrimitive(true) && reads.get() > 0) break
                        delay(100)
                    }
                }
                assertTrue("Actual session read tool must run", reads.get() > 0)
                assertEquals("Never submit a coding task in an acceptance check", 0, admitted.get())
                assertEquals("Original chat must not change", before, history())
                assertTrue(lastStatus.getValue("audioSamplesAfterResult").jsonPrimitive.long > 0)
                relay("/finish", buildJsonObject {
                    put("passed", true); put("sessionReadCalls", reads.get()); put("codingSubmissions", admitted.get())
                    put("model", modelId); put("originalChatUnchanged", true)
                })
            } finally {
                media.close(); worker.close(); pump.cancelAndJoin(); writer.cancelAndJoin(); scope.cancel()
                native.close(); client.close()
            }
        }
    }
}
