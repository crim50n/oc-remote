package dev.minios.ocremote.data.voice

import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.*
import java.util.UUID

internal data class VoicePlaybackItem(val response: String?, val item: String, val index: Int)
internal data class VoicePlaybackCut(val item: VoicePlaybackItem, val milliseconds: Long)
internal data class VoicePlaybackDrain(val cuts: List<VoicePlaybackCut>, val heard: VoicePlaybackCut? = null)

internal interface VoiceSocketAudio {
    fun offer(bytes: ByteArray, item: String?, index: Int, response: String?): Boolean
    fun drain(): VoicePlaybackDrain
}

/**
 * Production socket-reader pipeline: no suspend or capacity wait. On saturation, visibly interrupt
 * exactly the buffered response/item identities, rather than blocking controls/pongs or growing RAM.
 */
internal class VoiceSocketPlayback(
    private val json: Json,
    private val engine: VoiceEngine,
    private val audio: VoiceSocketAudio,
    private val current: () -> Boolean,
    private val envelope: (JsonObject) -> Unit,
    private val transcript: (VoiceTranscriptUpdate) -> Unit,
    private val saturated: () -> Unit,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    val configured = CompletableDeferred<Unit>()
    private val stopped = linkedSetOf<String>()
    private val terminals = linkedSetOf<String>()
    private val cancelRequests = linkedSetOf<String>()
    private val streaming = linkedMapOf<String, VoicePlaybackItem>()
    private val progress = linkedMapOf<String, Long>()

    fun receive(raw: String, send: (JsonObject) -> Unit) {
        if (!current()) return
        val root = voiceEnvelope(json, raw)
        // A cancel can race the server's already-completed response. Only this exact locally
        // issued cancellation event and this known code are nonfatal; all other errors fail closed.
        val error = root["error"] as? JsonObject
        if (root.string("type") == "error" && error?.string("type") == "invalid_request_error" &&
            error.string("code") == "response_cancel_not_active" && error.string("event_id") in cancelRequests) return
        val event = voiceEvent(json, engine, raw)
        val response = root.string("response_id")
        if (root.string("type") == "response.done") {
            val id = (root["response"] as? JsonObject)?.string("id")
            if (id != null) { remember(terminals, id); streaming.remove(id) }
        }
        if (event.audio.isNotEmpty() && response in stopped) return
        val type = root.string("type")
        // Coalesce audio progress; preserve every tool/terminal frame exactly once.
        val audioProgress = event.audio.isNotEmpty() && response != null &&
            (progress[response]?.let { now() - it >= 1000 } != false)
        if (audioProgress) {
            if (response !in progress && progress.size >= 128) bad()
            progress[requireNotNull(response)] = now()
        }
        if (engine != VoiceEngine.REALTIME || audioProgress || type in setOf("response.created", "response.done",
                "response.output_item.done", "response.function_call_arguments.done"))
            envelope(root)
        if (event.ready) configured.complete(Unit)
        if (event.interrupted) {
            val drain = audio.drain()
            val cuts = drain.cuts.toMutableList()
            streaming.values.forEach { item ->
                if (cuts.none { it.item == item })
                    cuts += drain.heard?.takeIf { it.item == item } ?: VoicePlaybackCut(item, 0)
            }
            truncate(cuts, send, cancel = false)
        }
        if (event.audio.isNotEmpty()) {
            if (engine == VoiceEngine.REALTIME) {
                val id = checked(response)
                if (id in stopped) return // Late canceled-response audio/transcript cannot refill playback.
                val item = VoicePlaybackItem(id, checked(event.itemId), event.contentIndex)
                if (item.index !in 0..63) bad()
                if (id !in terminals) {
                    if (id !in streaming && streaming.size >= 128) bad()
                    streaming[id] = item
                }
                for (bytes in event.audio) {
                    if (!audio.offer(bytes, item.item, item.index, id)) {
                        val drain = audio.drain()
                        val cuts = drain.cuts.toMutableList()
                        if (cuts.none { it.item == item })
                            cuts += drain.heard?.takeIf { it.item == item } ?: VoicePlaybackCut(item, 0)
                        truncate(cuts, send, cancel = true)
                        saturated()
                        return
                    }
                }
            } else {
                // No invented cancel/truncate protocol for other providers.
                for (bytes in event.audio) if (!audio.offer(bytes, event.itemId, event.contentIndex, response))
                    throw VoiceFailure(VoiceFailure.Reason.CONNECTION,
                        VoiceDiagnostic(VoiceStage.AUDIO_PLAYBACK, VoiceFault.AUDIO_PLAYBACK))
            }
        }
        if (response !in stopped) event.transcript.forEach(transcript)
    }

    private fun truncate(cuts: List<VoicePlaybackCut>, send: (JsonObject) -> Unit, cancel: Boolean) {
        if (engine != VoiceEngine.REALTIME) return
        val responses = cuts.map { checked(it.item.response) }.distinct()
        responses.forEach { remember(stopped, it); streaming.remove(it) }
        if (cancel) responses.filter { it !in terminals }.forEach { response ->
            val eventId = UUID.randomUUID().toString()
            remember(cancelRequests, eventId) // Spent before send; never retried.
            send(buildJsonObject { put("type", "response.cancel"); put("response_id", response); put("event_id", eventId) })
        }
        cuts.distinctBy { it.item }.forEach { cut ->
            send(buildJsonObject {
                put("type", "conversation.item.truncate")
                put("item_id", cut.item.item)
                put("content_index", cut.item.index)
                put("audio_end_ms", cut.milliseconds.coerceAtLeast(0))
            })
        }
    }

    private fun remember(set: MutableSet<String>, id: String) {
        checked(id)
        if (id !in set && set.size >= 128) bad()
        set += id
    }
    private fun checked(id: String?): String = id?.takeIf { it.isNotBlank() && it.length <= 256 } ?: bad()
    private fun bad(): Nothing = throw VoiceFailure(VoiceFailure.Reason.PROTOCOL)
    private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
}
