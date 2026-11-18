package dev.minios.ocremote.data.voice

import kotlinx.serialization.json.*

/** Display decoder only. Raw envelopes still reach the existing tool/delegation coordinator. */
internal fun voiceTranscriptUpdates(engine: VoiceEngine, root: JsonObject): List<VoiceTranscriptUpdate> {
    fun update(role: VoiceTranscriptRole, text: String = "", change: VoiceTranscriptChange = VoiceTranscriptChange.DELTA,
        item: String? = root.id("item_id"), index: Int = root.number("content_index")?.takeIf { it in 0..63 }?.toInt() ?: 0,
    ) = VoiceTranscriptUpdate(role, text, change, item?.takeIf { it.length in 1..512 }, index, root.id("event_id"),
        root.number("start_ms"), root.number("end_ms"))
    if (engine == VoiceEngine.GEMINI) {
        val content = root["serverContent"] as? JsonObject ?: return emptyList()
        return buildList {
            (content["inputTranscription"] as? JsonObject)?.string("text")?.let {
                add(update(VoiceTranscriptRole.USER, it))
            }
            val output = content["outputTranscription"] as? JsonObject
            val text = output?.string("text") ?: ((content["modelTurn"] as? JsonObject)?.get("parts") as? JsonArray)
                .orEmpty().mapNotNull { (it as? JsonObject)?.takeUnless { part -> part["thought"] == JsonPrimitive(true) }
                    ?.string("text") }.joinToString("")
            if (text.isNotEmpty()) add(update(VoiceTranscriptRole.ASSISTANT, text))
            if (content["turnComplete"] == JsonPrimitive(true)) {
                add(update(VoiceTranscriptRole.USER, change = VoiceTranscriptChange.END))
                add(update(VoiceTranscriptRole.ASSISTANT, change = VoiceTranscriptChange.END))
            } else if (content["interrupted"] == JsonPrimitive(true)) {
                add(update(VoiceTranscriptRole.ASSISTANT, change = VoiceTranscriptChange.END))
            }
        }
    }
    val type = root.string("type")
    if (engine == VoiceEngine.LIVE) return when (type) {
        "session.input_transcript.delta" -> root.string("delta")?.let { listOf(update(VoiceTranscriptRole.USER, it)) }.orEmpty()
        "session.output_transcript.delta" -> root.string("delta")?.let { listOf(update(VoiceTranscriptRole.ASSISTANT, it)) }.orEmpty()
        else -> emptyList() // No invented Live turn-complete event and no backend thoughts in spoken transcript.
    }
    val user = VoiceTranscriptRole.USER
    val assistant = VoiceTranscriptRole.ASSISTANT
    val result = when (type) {
        "conversation.item.input_audio_transcription.delta" -> root.string("delta")?.let { update(user, it) }
        "conversation.item.input_audio_transcription.completed" -> root.string("transcript")?.let {
            update(user, it, VoiceTranscriptChange.FINAL)
        }
        "conversation.item.input_audio_transcription.updated" -> if (engine == VoiceEngine.GROK)
            root.string("transcript")?.let { update(user, it, VoiceTranscriptChange.SNAPSHOT) } else null
        "response.output_audio_transcript.delta", "response.audio_transcript.delta" -> root.string("delta")?.let {
            update(assistant, it, item = root.id("item_id") ?: root.id("response_id")?.let { id -> "response:$id" })
        }
        "response.output_audio_transcript.done", "response.audio_transcript.done" -> root.string("transcript")?.let {
            update(assistant, it, VoiceTranscriptChange.FINAL,
                root.id("item_id") ?: root.id("response_id")?.let { id -> "response:$id" })
        }
        // Reserve the input's chronological position before asynchronous recognition finishes.
        "input_audio_buffer.speech_started", "input_audio_buffer.committed" ->
            root.id("item_id")?.let { update(user, change = VoiceTranscriptChange.START, item = it) }
        "conversation.item.created", "conversation.item.added", "response.output_item.added" -> {
            val item = root["item"] as? JsonObject
            val role = when (item?.string("role")) { "user" -> user; "assistant" -> assistant; else -> null }
            if (item?.string("type") == "message" && role != null)
                item.id("id")?.let { update(role, change = VoiceTranscriptChange.START, item = it, index = 0) } else null
        }
        else -> null
    }
    return listOfNotNull(result)
}

private fun JsonObject.string(name: String) = (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.number(name: String) = (get(name) as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull

private fun JsonObject.id(name: String) = string(name)?.takeIf { it.length in 1..512 && it.isNotBlank() && it.none(Char::isISOControl) }
