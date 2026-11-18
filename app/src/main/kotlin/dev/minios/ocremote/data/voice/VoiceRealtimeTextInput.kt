package dev.minios.ocremote.data.voice

import kotlinx.serialization.json.*

/** Pump-owned, at-most-once user text insertion. Never overlaps a tool continuation. */
internal class VoiceRealtimeTextInput(
    private val now: () -> Long,
    private val result: (VoiceTextResult) -> Unit,
) {
    private class Pending(val id: String, val text: String, val created: Long) {
        val itemEvent = "item_$id"
        val responseEvent = "response_$id"
        var sentAt: Long? = null
        var itemAccepted = false
        var responseStarted = false
    }
    private var pending: Pending? = null
    val waitingForResponse: Boolean get() = pending?.let { it.sentAt != null && !it.responseStarted } == true

    fun queue(id: String, text: String): Boolean {
        if (pending != null || !validVoiceText(text)) return false
        pending = Pending(id, text, now())
        return true
    }

    fun flush(canCreate: Boolean, send: (List<JsonObject>) -> Boolean) {
        val item = pending ?: return
        if (!canCreate || item.sentAt != null) return
        item.sentAt = now() // Spend before transport; a partial write is never replayed.
        val events = listOf(buildJsonObject {
            put("type", "conversation.item.create"); put("event_id", item.itemEvent)
            putJsonObject("item") {
                put("id", item.id); put("type", "message"); put("role", "user")
                putJsonArray("content") { add(buildJsonObject { put("type", "input_text"); put("text", item.text) }) }
            }
        }, buildJsonObject {
            put("type", "response.create"); put("event_id", item.responseEvent)
            putJsonObject("response") { putJsonObject("metadata") { put("ocremote_text_id", item.id) } }
        })
        try {
            if (!send(events)) throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.DELIVERY)
        } catch (e: Exception) {
            finish(VoiceTextResult.Failed(item.id, VoiceTextProblem.UNCERTAIN))
            throw e
        }
    }

    /** Only an exactly correlated rejection is consumed here; unrelated errors retain normal handling. */
    fun receive(root: JsonObject): Boolean {
        val item = pending ?: return false
        if (item.sentAt == null) return false
        when (root["type"]?.jsonPrimitive?.contentOrNull) {
            "conversation.item.created", "conversation.item.added", "conversation.item.done" -> {
                val value = root["item"] as? JsonObject
                if (value?.get("id") == JsonPrimitive(item.id) && value["role"] == JsonPrimitive("user") &&
                    value["type"] == JsonPrimitive("message")) item.itemAccepted = true
            }
            "response.created", "response.done" -> {
                val response = root["response"] as? JsonObject
                val metadata = response?.get("metadata") as? JsonObject
                if (metadata?.get("ocremote_text_id") == JsonPrimitive(item.id)) item.responseStarted = true
            }
            "error" -> {
                val error = root["error"] as? JsonObject
                val id = (error?.get("event_id") as? JsonPrimitive)?.contentOrNull
                if (id == item.itemEvent || id == item.responseEvent) {
                    finish(VoiceTextResult.Failed(item.id, VoiceTextProblem.UNCERTAIN))
                    return true
                }
            }
        }
        if (item.itemAccepted && item.responseStarted) finish(VoiceTextResult.Accepted(item.id))
        return false
    }

    fun tick() {
        val item = pending ?: return
        val sent = item.sentAt
        if (sent != null && now() - sent >= 30_000)
            finish(VoiceTextResult.Failed(item.id, VoiceTextProblem.UNCERTAIN))
        else if (sent == null && now() - item.created >= VOICE_CODING_WAIT_MS)
            finish(VoiceTextResult.Failed(item.id, VoiceTextProblem.FAILED))
    }

    private fun finish(value: VoiceTextResult) { pending = null; result(value) }
}
