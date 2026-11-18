package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.data.api.GENERATION_TEXT_LIMIT
import dev.minios.ocremote.data.api.GenerationFiles
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.ui.screens.server.GenerationController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Includes monotonic revisions: equal endpoint/location values after A→B→A are not the same scope. */
internal data class SideQuestionTarget(
    val serverId: String,
    val sessionId: String,
    val configurationRevision: Long,
    val locationRevision: Long,
    val directory: String,
    val workspaceId: String?,
    // Only the server's session snapshot, never the unsent composer selection or a catalog guess.
    val providerId: String?,
    val modelId: String?,
    val variant: String?,
    val agent: String?,
    val catalogRevision: Long = 0L,
)

internal const val SIDE_QUESTION_INSTRUCTIONS =
    "The user is asking a quick side question about the conversation so far. " +
        "Answer directly and concisely in markdown from what you already know. " +
        "Do not call any tools and do not take any actions."

internal val SIDE_QUESTION_LIMIT = GENERATION_TEXT_LIMIT - SIDE_QUESTION_INSTRUCTIONS.length - 2

/** Null means ordinary text; an empty string is still a local command and must never reach promptAsync. */
internal fun sideQuestionCommand(text: String): String? {
    val input = text.trimStart()
    if (!input.startsWith("/btw", ignoreCase = true)) return null
    if (input.length > 4 && !input[4].isWhitespace()) return null
    return input.drop(4).trim()
}

/** Thin session-only facade. GenerationController owns HTTP, cancellation, text and export snapshots. */
internal class SideQuestionController(
    scope: CoroutineScope,
    api: OpenCodeApi,
    conn: ServerConnection,
    files: GenerationFiles,
    connected: () -> Boolean,
    configurationRevision: () -> Long,
    private val serverId: String,
    private val sessionId: String,
    private val currentTarget: () -> SideQuestionTarget?,
    monotonicNanos: () -> Long = System::nanoTime,
    private val drafts: SideQuestionDraftStore? = null,
) {
    private fun resolvedTarget() = currentTarget()?.takeIf { it.serverId == serverId && it.sessionId == sessionId }
    private val _target = MutableStateFlow(resolvedTarget())
    val target = _target.asStateFlow()
    val generation = GenerationController(scope, api, conn, files,
        connected = { connected() && resolvedTarget() != null },
        configurationRevision = configurationRevision,
        sessionId = sessionId,
        contextIdentity = ::resolvedTarget,
        sessionPrompt = { "$SIDE_QUESTION_INSTRUCTIONS\n\n$it" },
        monotonicNanos = monotonicNanos,
        canOpen = { true }, // Official /btw workflow, independent of additional API exposure.
    )
    val state = generation.state

    init {
        drafts?.take(serverId, sessionId)?.let { saved ->
            generation.edit { it.copy(prompt = saved.prompt, text = saved.text,
                contextRequest = saved.contextRequest, contextResult = saved.contextResult,
                contextRequestFailed = saved.contextRequestFailed,
                error = saved.error, invalidInput = saved.invalidInput, availability = saved.availability,
                errorKind = saved.errorKind, copyTooLarge = saved.copyTooLarge) }
        }
    }

    fun contextChanged() {
        val next = resolvedTarget()
        if (next != _target.value) generation.contextChanged()
        _target.value = next
    }

    fun connectionChanged(available: Boolean) {
        generation.connectionChanged(available)
        contextChanged()
    }

    /** Opening never submits. Closing abandons a pending call but retains its question and any answer. */
    fun open(question: String? = null): Boolean {
        contextChanged()
        if (question != null && (state.value.busy || question.length > SIDE_QUESTION_LIMIT)) {
            generation.open()
            return false
        }
        generation.open()
        if (question != null) setQuestion(question)
        return true
    }

    fun setQuestion(value: String) {
        if (value.length > SIDE_QUESTION_LIMIT || value == state.value.prompt) return
        generation.edit { it.copy(prompt = value, contextRequest = null, contextRequestFailed = false,
            error = false, errorKind = null) }
    }

    fun ask() {
        contextChanged()
        if (_target.value == null || state.value.prompt.isBlank() || state.value.prompt.length > SIDE_QUESTION_LIMIT) return
        generation.generate()
    }

    fun close() = generation.close()

    fun retainForNavigation() {
        generation.close()
        drafts?.save(serverId, sessionId, state.value)
    }
}
