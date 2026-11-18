package dev.minios.ocremote.data.voice

import kotlinx.serialization.json.*

/**
 * Bounded, untrusted facts read from one explicitly launched session. Not credentials or instructions.
 * Never persist/export this snapshot; current work must be fetched again through the coding bridge.
 */
internal class VoiceCodingContext internal constructor(
    val target: VoiceCodingTarget,
    val facts: JsonObject,
) {
    init {
        if (facts.toString().length > MAX_CONTEXT_CHARS)
            throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.CAPACITY)
    }
    override fun toString() = "VoiceCodingContext(redacted)"

    companion object {
        const val MAX_CONTEXT_CHARS = 16 * 1024
        const val HISTORY_MESSAGES = 8
    }
}

internal fun voiceCodingContext(
    target: VoiceCodingTarget,
    session: JsonObject,
    history: List<JsonObject>,
): VoiceCodingContext {
    fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    fun JsonObject.number(key: String) = (this[key] as? JsonPrimitive)?.longOrNull
    val time = session["time"] as? JsonObject
    val busy = time?.number("busy")
    val idle = time?.number("idle")
    val model = target.identity.model
    return VoiceCodingContext(target, buildJsonObject {
        put("serverID", contextExcerpt(target.serverId, 256))
        put("sessionID", target.sessionId)
        put("projectID", contextExcerpt(target.identity.projectId, 256))
        put("directory", contextExcerpt(target.directory, 4096))
        session.text("title")?.let { put("title", contextExcerpt(it, 160)) }
        put("observedStatus", if (busy != null && (idle == null || busy > idle)) "running" else "idle_or_unknown")
        putJsonObject("codingRoute") {
            target.identity.agent?.let { put("agent", contextExcerpt(it, 256)) }
            // Whitelist model-route fields, not arbitrary server metadata or account credentials.
            for (key in listOf("id", "providerID", "variant")) {
                model?.text(key)?.let { put(key, contextExcerpt(it, 256)) }
            }
        }
        put("historyIsPartialSnapshot", true)
        putJsonArray("recentMessagesNewestFirst") {
            history.take(VoiceCodingContext.HISTORY_MESSAGES).forEach { message ->
                val type = message.text("type")
                if (type !in setOf("user", "assistant", "idle")) return@forEach
                add(buildJsonObject {
                    message.text("id")?.let { put("id", contextExcerpt(it, 256)) }
                    put("type", type)
                    if (type == "user") message.text("text")?.let { put("excerpt", contextExcerpt(it, 512)) }
                    if (type == "assistant") {
                        val text = (message["content"] as? JsonArray).orEmpty().mapNotNull {
                            (it as? JsonObject)?.takeIf { part -> part.text("type") == "text" }?.text("text")
                        }.joinToString("\n")
                        put("excerpt", contextExcerpt(text, 512))
                    }
                    if (type == "idle") message.text("outcome")?.let { put("outcome", contextExcerpt(it, 64)) }
                })
            }
        }
    })
}

private fun contextExcerpt(value: String, limit: Int): String {
    var end = value.length.coerceAtMost(limit)
    if (end < value.length && end > 0 && value[end - 1].isHighSurrogate()) end--
    return value.substring(0, end)
}
