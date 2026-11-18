package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.repository.ServerConnectionSnapshot
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import okhttp3.Request
import okhttp3.WebSocket
import okio.ByteString
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceSocketPlaybackTest {
    private val json = Json { ignoreUnknownKeys = true }
    private class Socket : WebSocket {
        val sent = mutableListOf<String>()
        override fun request() = Request.Builder().url("https://api.openai.com/v1/realtime").build()
        override fun queueSize() = 0L
        override fun send(text: String): Boolean { sent += text; return true }
        override fun send(bytes: ByteString) = false
        override fun close(code: Int, reason: String?) = true
        override fun cancel() = Unit
    }
    private class Audio : VoiceSocketAudio {
        val buffer = VoicePlaybackBuffer(maxBytes = 48_000)
        val timeline = VoicePlaybackTimeline()
        var head = 0L
        var drains = 0
        override fun offer(bytes: ByteArray, item: String?, index: Int, response: String?) =
            buffer.tryEnqueue(bytes, item, index, response) { true }
        override fun drain(): VoicePlaybackDrain {
            drains++
            val snapshot = timeline.snapshot(buffer.pendingItems(), head)
            buffer.interrupt(); timeline.clear(); head = 0
            return snapshot
        }
        suspend fun writeOne(heardFrames: Long) {
            val chunk = requireNotNull(buffer.receive())
            head = heardFrames
            timeline.written(VoicePlaybackItem(chunk.response, requireNotNull(chunk.item), chunk.index),
                chunk.bytes.size / 2, head)
            buffer.consumed(chunk, chunk.bytes.size)
        }
    }
    private class Repository : VoiceDelegationRepository {
        var admissions = 0
        override fun isCurrent(target: VoiceCodingTarget) = true
        override suspend fun preflight(target: VoiceCodingTarget, requireIdle: Boolean) = Unit
        override suspend fun pending(target: VoiceCodingTarget) = VoicePendingRequests()
        override suspend fun admit(target: VoiceCodingTarget, promptId: String, text: String): VoicePromptAdmission {
            admissions++
            return VoicePromptAdmission(target.sessionId, promptId)
        }
        override suspend fun reply(target: VoiceCodingTarget, promptId: String) = VoiceCodingReply.Final("fixture answer")
    }
    private fun audio(response: String, item: String, size: Int = 48_000) = buildJsonObject {
        put("type", "response.output_audio.delta"); put("response_id", response); put("item_id", item)
        put("content_index", 0)
        put("delta", java.util.Base64.getEncoder().encodeToString(ByteArray(size)))
    }.toString()

    @Test fun saturatedProductionReaderProcessesInterruptHeartbeatAndToolsWithoutWaitingOrReadmission() = runTest {
        val repository = Repository()
        val protocol = VoiceDelegationProtocol(json)
        val coordinator = VoiceMediaCoordinator(this, repository, protocol, pollMs = 10,
            now = { currentTime }, report = {})
        val target = VoiceCodingTarget("server", ServerConnection("https://coding.invalid", null),
            ServerConnectionSnapshot(true, true, 1, 1), "session",
            VoiceCodingIdentity("/repo", "project", 1, "build", buildJsonObject {
                put("id", "fixture-model"); put("providerID", "fixture")
            }))
        val attachment = coordinator.attach(VoiceCallIdentity("fixture", 1), target,
            VoiceEngine.REALTIME, "websocket", { true }, {}, {})
        val audio = Audio()
        var notices = 0
        var heartbeats = 0
        var callbacks = 0
        val pipeline = VoiceSocketPlayback(json, VoiceEngine.REALTIME, audio, { true },
            envelope = { attachment.receive(it) }, transcript = {}, saturated = { notices++ }, now = { currentTime })
        val socket = Socket()
        lateinit var connection: VoiceSocketConnection
        connection = VoiceSocketConnection(VoiceEngine.REALTIME, onEvent = { raw, ws ->
            callbacks++
            if (raw.contains("rate_limits.updated")) heartbeats++
            pipeline.receive(raw) { connection.send(ws, it) }
        }) { true }
        val pump = launch { attachment.pump { batch -> batch.forEach { connection.send(socket, it) }; true } }
        fun feed(raw: String) = connection.onMessage(socket, raw)
        try {
            feed("""{"type":"response.created","response":{"id":"r1"}}"""); runCurrent()
            feed(audio("r1", "item1"))
            audio.writeOne(heardFrames = 12_000) // 1s submitted, only 500ms heard.
            feed(audio("r1", "item1")) // Full bounded PCM queue.
            assertEquals(48_000, audio.buffer.pendingBytes)
            feed(audio("r1", "item1")) // Explicit cancellation/truncation, not a capacity wait.
            assertEquals(1, notices)
            assertEquals(0, audio.buffer.pendingBytes)
            val sent = socket.sent.map { json.parseToJsonElement(it).jsonObject }
            assertEquals("r1", sent.single { it["type"] == JsonPrimitive("response.cancel") }["response_id"]!!.jsonPrimitive.content)
            assertEquals(500L, sent.single { it["type"] == JsonPrimitive("conversation.item.truncate") }["audio_end_ms"]!!.jsonPrimitive.long)
            val before = callbacks
            repeat(200) { feed(audio("r1", "item1", 2)) } // Matching stale audio cannot refill the queue.
            feed("""{"type":"input_audio_buffer.speech_started"}""")
            feed("""{"type":"rate_limits.updated","rate_limits":[]}""") // Reader reaches heartbeat immediately.
            assertEquals(before + 202, callbacks)
            assertEquals(1, heartbeats)
            assertFalse(connection.failure.isCompleted)
            assertTrue(connection.events.tryReceive().isFailure)
            assertEquals(0, audio.buffer.pendingBytes)
            assertEquals(1, socket.sent.count { it.contains("response.cancel") })
            feed("""{"type":"response.done","response":{"id":"r1","status":"cancelled","output":[]}}""")
            runCurrent()
            assertEquals(0, repository.admissions)
            feed("""{"type":"response.created","response":{"id":"r2"}}""")
            feed("""{"type":"response.output_item.done","response_id":"r2","item":{"type":"function_call","call_id":"tool2","name":"delegate","arguments":"{\"text\":\"read only fixture\"}"}}""")
            feed("""{"type":"response.done","response":{"id":"r2","status":"completed","output":[]}}""")
            runCurrent()
            feed("""{"type":"response.done","response":{"id":"r2","status":"completed","output":[]}}""")
            runCurrent()
            assertEquals(1, repository.admissions)
            assertEquals(1, socket.sent.count { it.contains("\"type\":\"response.create\"") })
            assertTrue(pump.isActive)
        } finally {
            coordinator.close(); audio.buffer.close(); pump.cancelAndJoin()
        }
    }

    @Test fun completedBufferedReplyIsTruncatedButOnlyStillGeneratingResponseIsCancelled() = runTest {
        val audio = Audio()
        val sent = mutableListOf<JsonObject>()
        val pipeline = VoiceSocketPlayback(json, VoiceEngine.REALTIME, audio, { true }, {}, {}, {})
        pipeline.receive(audio("old", "old-item"), sent::add)
        audio.writeOne(12_000)
        pipeline.receive(audio("old", "old-item"), sent::add)
        pipeline.receive("""{"type":"response.done","response":{"id":"old","status":"completed","output":[]}}""", sent::add)
        pipeline.receive(audio("new", "new-item"), sent::add)
        val cancels = sent.filter { it["type"] == JsonPrimitive("response.cancel") }
        assertEquals(listOf("new"), cancels.map { it["response_id"]!!.jsonPrimitive.content })
        val truncates = sent.filter { it["type"] == JsonPrimitive("conversation.item.truncate") }
        assertEquals(mapOf("old-item" to 500L, "new-item" to 0L), truncates.associate {
            it["item_id"]!!.jsonPrimitive.content to it["audio_end_ms"]!!.jsonPrimitive.long
        })
        audio.buffer.close()
    }

    @Test fun speechStartedWithNoQueuedPcmStillSuppressesLateAudioForGeneratingResponse() = runTest {
        val audio = Audio()
        val sent = mutableListOf<JsonObject>()
        val pipeline = VoiceSocketPlayback(json, VoiceEngine.REALTIME, audio, { true }, {}, {}, {})
        pipeline.receive(audio("r1", "item1"), sent::add)
        audio.writeOne(12_000)
        pipeline.receive("""{"type":"input_audio_buffer.speech_started"}""", sent::add)
        pipeline.receive(audio("r1", "item1", 2), sent::add)
        assertEquals(0, audio.buffer.pendingBytes)
        assertEquals(500L, sent.single()["audio_end_ms"]!!.jsonPrimitive.long)
        audio.buffer.close()
    }

    @Test fun ownCancellationRaceIsNonfatalButUnrelatedProviderErrorsRemainFatal() {
        val audio = Audio()
        val sent = mutableListOf<JsonObject>()
        val pipeline = VoiceSocketPlayback(json, VoiceEngine.REALTIME, audio, { true }, {}, {}, {})
        pipeline.receive(audio("r1", "item1"), sent::add)
        pipeline.receive(audio("r1", "item1"), sent::add)
        val cancel = sent.single { it["type"] == JsonPrimitive("response.cancel") }["event_id"]!!.jsonPrimitive.content
        pipeline.receive("""{"type":"error","error":{"type":"invalid_request_error","code":"response_cancel_not_active","event_id":"$cancel"}}""", sent::add)
        try {
            pipeline.receive("""{"type":"error","error":{"type":"invalid_request_error","code":"response_cancel_not_active","event_id":"unrelated"}}""", sent::add)
            fail()
        } catch (error: VoiceFailure) { assertEquals(VoiceFailure.Reason.CONNECTION, error.reason) }
        audio.buffer.close()
    }
}
