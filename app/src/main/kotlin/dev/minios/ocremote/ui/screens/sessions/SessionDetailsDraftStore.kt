package dev.minios.ocremote.ui.screens.sessions

/** Navigation recovery only. No credentials, server payloads or text are persisted to disk. */
class SessionDetailsDraftStore(private val capacity: Int = 32) {
    internal data class Drafts(
        val instruction: InstructionDraft?,
        val instructionTarget: SessionDetailsTarget?,
        val command: String,
        val commandTarget: SessionDetailsTarget?,
        val commandUncertain: Boolean,
        val statistics: DetailsStatisticsDraft?,
    )

    private data class Key(val serverId: String, val sessionId: String)
    private val entries = mutableMapOf<Key, Drafts>()

    @Synchronized internal fun read(serverId: String, sessionId: String): Drafts? = entries[Key(serverId, sessionId)]

    // Never evict another unsent draft to make room. The caller exposes a recoverable capacity error.
    @Synchronized internal fun save(serverId: String, sessionId: String, drafts: Drafts): Boolean {
        val key = Key(serverId, sessionId)
        if (drafts.instruction == null && drafts.command.isEmpty() && !drafts.commandUncertain &&
            drafts.statistics == null) {
            entries.remove(key)
            return true
        }
        if (key !in entries && entries.size >= capacity) return false
        entries[key] = drafts
        return true
    }

    companion object { val process = SessionDetailsDraftStore() }
}
