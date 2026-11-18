package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.ui.screens.server.GenerationMode
import dev.minios.ocremote.ui.screens.server.GenerationUiState

/** Process-local recovery for navigation that destroys the chat ViewModel. Never writes chat text to disk. */
internal class SideQuestionDraftStore {
    private data class Key(val serverId: String, val sessionId: String)
    private val drafts = LinkedHashMap<Key, GenerationUiState>()

    @Synchronized
    fun take(serverId: String, sessionId: String): GenerationUiState? = drafts.remove(Key(serverId, sessionId))

    @Synchronized
    fun save(serverId: String, sessionId: String, state: GenerationUiState) {
        require(state.mode == GenerationMode.CONTEXT)
        val key = Key(serverId, sessionId)
        drafts.remove(key)
        if (state.prompt.isEmpty() && state.text == null) return
        drafts[key] = state.copy(visible = false, busy = false, exporting = false, saved = false)
        // Bound inactive retention independently of the number of persistent browser tabs.
        while (drafts.size > MAX_SESSIONS || drafts.values.sumOf {
                it.prompt.length.toLong() + (it.text?.length ?: 0) +
                    (it.contextRequest?.question?.length ?: 0) + (it.contextResult?.request?.question?.length ?: 0)
            } > MAX_CHARS) {
            drafts.remove(drafts.keys.first())
        }
    }

    companion object {
        private const val MAX_SESSIONS = 32
        private const val MAX_CHARS = 8L * 1024 * 1024
        val process = SideQuestionDraftStore()
    }
}
