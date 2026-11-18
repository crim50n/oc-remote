package dev.minios.ocremote.data.voice

import kotlinx.serialization.json.*

/** A successful parent turn can leave child sessions or shells running. It is not yet the task's result. */
internal class VoiceReplyObservation(
    val reply: VoiceCodingReply,
    val children: Set<String> = emptySet(),
    val idleAt: Long? = null,
    val shells: Set<String> = emptySet(),
) {
    override fun toString() = "VoiceReplyObservation(redacted)"
}

/**
 * Follow only server-attributed reports of children or shells actually invoked after this prompt.
 * Text, XML-like tags and arbitrary synthetic messages never authorize continuation.
 * A background result (including failure) must be interpreted by a later completed parent turn.
 */
internal fun observeVoiceCodingReply(timeline: List<JsonObject>, promptId: String): VoiceReplyObservation {
    val anchor = timeline.indexOfFirst { it.text("id") == promptId }
    if (anchor < 0 || timeline[anchor].text("type") != "user") ambiguous()
    if (timeline.map { it.text("id") }.let { ids -> ids.any { it == null } || ids.size != ids.toSet().size }) ambiguous()
    if (timeline.getOrNull(anchor - 1)?.text("type") in setOf("user", "synthetic")) ambiguous()
    val children = linkedSetOf<String>()
    val shells = linkedSetOf<String>()
    val pending = linkedSetOf<String>()
    var last: JsonObject? = null
    var settled: VoiceReplyObservation? = null
    for (message in timeline.drop(anchor + 1)) {
        val metadata = message["metadata"] as? JsonObject
        val reported = when (metadata?.text("source")) {
            "subagent" -> metadata?.text("childID")?.takeIf { it in children }
            // The server's shell report identifies the invoked shell and its matching background job.
            "shell" -> metadata?.text("shellID")?.takeIf { it in shells && metadata?.text("jobID") == it }
            else -> null
        }
        val ownReport = message.text("type") == "synthetic" && reported != null &&
            metadata?.text("state") in setOf("completed", "error", "cancelled")
        // A later unrelated turn must not replace an already completed answer to this prompt.
        if (settled != null && !ownReport) return settled
        when (message.text("type")) {
            "assistant" -> {
                last = message
                for (value in (message["content"] as? JsonArray).orEmpty()) {
                    val tool = value as? JsonObject ?: continue
                    val name = tool.text("name")
                    if (tool.text("type") != "tool" || name !in setOf("subagent", "shell")) continue
                    val state = tool["state"] as? JsonObject ?: continue
                    // A background shell ID is returned by the completed launch tool, not its streaming preview.
                    if (name == "shell" && state.text("status") != "completed") continue
                    val meta = state["metadata"] as? JsonObject ?: continue
                    val id = if (name == "subagent") meta.text("sessionID") ?: continue
                    else meta.text("shellID") ?: if (meta.text("status") == "running") ambiguous() else continue
                    val prefix = if (name == "subagent") "ses_" else "sh_"
                    if (!id.startsWith(prefix) || id.length <= prefix.length || id.length > 256) ambiguous()
                    if (name == "subagent") children += id else shells += id
                    if (children.size + shells.size > 64) failReply(VoiceDelegationFailure.Reason.HISTORY_LIMIT)
                    when (meta.text("status")) {
                        "running" -> pending += id
                        "completed", "error", "cancelled" -> pending -= id
                        else -> ambiguous()
                    }
                }
            }
            "synthetic" -> {
                if (!ownReport) ambiguous()
                pending -= requireNotNull(reported)
                settled = null
                last = null // Never recycle the preceding progress text after a background report.
            }
            "idle" -> {
                if (message.text("outcome") != "succeeded") failReply(VoiceDelegationFailure.Reason.RUN_FAILED)
                if (pending.isNotEmpty()) {
                    last = null
                    continue
                }
                val answer = last ?: failReply(VoiceDelegationFailure.Reason.NO_FINAL_REPLY)
                if (answer["error"] !in listOf(null, JsonNull)) failReply(VoiceDelegationFailure.Reason.RUN_FAILED)
                val time = answer["time"] as? JsonObject
                if ((time?.get("completed") as? JsonPrimitive)?.longOrNull == null)
                    return VoiceReplyObservation(VoiceCodingReply.Waiting, children, shells = shells)
                val text = (answer["content"] as? JsonArray).orEmpty().mapNotNull {
                    (it as? JsonObject)?.takeIf { part -> part.text("type") == "text" }?.text("text")
                }.joinToString("\n")
                if (text.isBlank()) failReply(VoiceDelegationFailure.Reason.NO_FINAL_REPLY)
                if (text.length > VoiceDelegationProtocol.MAX_TEXT) failReply(VoiceDelegationFailure.Reason.HISTORY_LIMIT)
                settled = VoiceReplyObservation(VoiceCodingReply.Final(text), children.toSet(),
                    ((message["time"] as? JsonObject)?.get("created") as? JsonPrimitive)?.longOrNull, shells.toSet())
            }
            else -> ambiguous()
        }
    }
    return settled ?: VoiceReplyObservation(VoiceCodingReply.Waiting, children, shells = shells)
}

private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun ambiguous(): Nothing = failReply(VoiceDelegationFailure.Reason.AMBIGUOUS_REPLY)
private fun failReply(reason: VoiceDelegationFailure.Reason): Nothing = throw VoiceDelegationFailure(reason)
