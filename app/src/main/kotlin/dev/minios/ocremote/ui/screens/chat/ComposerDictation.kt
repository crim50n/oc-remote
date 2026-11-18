package dev.minios.ocremote.ui.screens.chat

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class DictationPhase { IDLE, PERMISSION, PREPARING, MODEL_PREPARING, LISTENING, FINISHING }
internal enum class DictationFailure {
    UNAVAILABLE, UNSUPPORTED, LANGUAGE_UNSUPPORTED, LANGUAGE_UNAVAILABLE,
    AUDIO, PERMISSION, NO_MATCH, SERVICE, PCM_SERVICE, TIMEOUT,
}

internal data class DictationState(
    val generation: Long = 0,
    val phase: DictationPhase = DictationPhase.IDLE,
    val preview: String = "",
    val audioLevel: Float = 0f,
    val failure: DictationFailure? = null,
)

internal interface DictationBackend {
    interface Listener {
        fun preparing() = Unit
        fun waitingForModel() = Unit
        fun listening()
        fun level(value: Float) = Unit
        fun partial(text: String)
        fun finishing()
        fun final(text: String)
        fun failure(reason: DictationFailure)
    }
    fun start(listener: Listener)
    fun stop()
    fun close()
}

/**
 * Foreground UI-owned, main-thread-only one-shot recognition. Each backend gets an immutable
 * generation/session ticket; retire it BEFORE cleanup, which itself can cause callbacks.
 */
internal class ComposerDictation(
    private val sessionKey: String,
    private val available: () -> Boolean,
    private val createBackend: () -> DictationBackend,
    private val canDeliver: (String) -> Boolean,
    private val onFinal: (String) -> Unit,
    private val onException: (Exception) -> Unit,
) {
    private val _state = MutableStateFlow(DictationState())
    val state = _state.asStateFlow()
    private var backend: DictationBackend? = null

    fun requestPermission(): Long? {
        if (_state.value.phase != DictationPhase.IDLE || !canDeliver(sessionKey)) return null
        cancel()
        if (!available()) {
            _state.value = _state.value.copy(failure = DictationFailure.UNAVAILABLE)
            return null
        }
        _state.value = _state.value.copy(phase = DictationPhase.PERMISSION)
        return _state.value.generation
    }

    fun permissionResult(ticket: Long, granted: Boolean) {
        if (!accepts(ticket) || _state.value.phase != DictationPhase.PERMISSION) return
        if (!granted) {
            fail(ticket, DictationFailure.PERMISSION)
            return
        }
        _state.value = _state.value.copy(phase = DictationPhase.PREPARING)
        try {
            val created = createBackend()
            backend = created
            created.start(object : DictationBackend.Listener {
                override fun preparing() {
                    if (accepts(ticket) && _state.value.phase == DictationPhase.MODEL_PREPARING) {
                        _state.value = _state.value.copy(phase = DictationPhase.PREPARING)
                    }
                }
                override fun waitingForModel() {
                    if (accepts(ticket) && _state.value.phase == DictationPhase.PREPARING) {
                        _state.value = _state.value.copy(phase = DictationPhase.MODEL_PREPARING)
                    }
                }
                override fun listening() {
                    if (accepts(ticket) && _state.value.phase == DictationPhase.PREPARING) {
                        _state.value = _state.value.copy(phase = DictationPhase.LISTENING)
                    }
                }
                override fun level(value: Float) {
                    if (accepts(ticket) && _state.value.phase == DictationPhase.LISTENING) {
                        _state.value = _state.value.copy(audioLevel = value.takeIf(Float::isFinite)?.coerceIn(0f, 1f) ?: 0f)
                    }
                }
                override fun partial(text: String) {
                    if (accepts(ticket) && _state.value.phase == DictationPhase.LISTENING) {
                        _state.value = _state.value.copy(preview = text)
                    }
                }
                override fun finishing() {
                    if (accepts(ticket)) _state.value = _state.value.copy(phase = DictationPhase.FINISHING, audioLevel = 0f)
                }
                override fun final(text: String) {
                    if (!accepts(ticket)) return
                    val finalText = text.trim()
                    cancel()
                    if (finalText.isEmpty()) {
                        _state.value = _state.value.copy(failure = DictationFailure.NO_MATCH)
                    } else if (canDeliver(sessionKey)) {
                        onFinal(finalText)
                    }
                }
                override fun failure(reason: DictationFailure) = fail(ticket, reason)
            })
        } catch (e: Exception) {
            onException(e)
            fail(ticket, DictationFailure.SERVICE)
        }
    }

    fun stop() {
        // A released hold must not leave a support probe/permission request armed. Closing a
        // preparing backend also retires its asynchronous readiness callbacks before capture.
        if (_state.value.phase == DictationPhase.PERMISSION || _state.value.phase == DictationPhase.PREPARING ||
            _state.value.phase == DictationPhase.MODEL_PREPARING
        ) {
            cancel()
            return
        }
        if (_state.value.phase != DictationPhase.LISTENING) return
        val ticket = _state.value.generation
        _state.value = _state.value.copy(phase = DictationPhase.FINISHING, audioLevel = 0f)
        try {
            backend?.stop()
        } catch (e: Exception) {
            onException(e)
            fail(ticket, DictationFailure.SERVICE)
        }
    }

    fun fail(ticket: Long, reason: DictationFailure) {
        if (!accepts(ticket)) return
        cancel()
        _state.value = _state.value.copy(failure = reason)
    }

    fun deadline(ticket: Long, phase: DictationPhase) {
        if (!accepts(ticket) || _state.value.phase != phase) return
        if (phase == DictationPhase.LISTENING) stop()
        else fail(ticket, if (phase == DictationPhase.MODEL_PREPARING) DictationFailure.LANGUAGE_UNAVAILABLE
            else DictationFailure.TIMEOUT)
    }

    fun cancel() {
        val retired = backend
        backend = null
        _state.value = DictationState(generation = _state.value.generation + 1)
        try {
            retired?.close()
        } catch (e: Exception) {
            onException(e)
        }
    }

    private fun accepts(ticket: Long): Boolean =
        ticket == _state.value.generation && _state.value.phase != DictationPhase.IDLE && canDeliver(sessionKey)
}

/** Use the CURRENT draft and selection, not a snapshot taken before listening. No partial insertion. */
internal fun insertDictation(value: TextFieldValue, speech: String): TextFieldValue {
    val text = speech.trim()
    if (text.isEmpty()) return value
    val start = value.selection.min.coerceIn(0, value.text.length)
    val end = value.selection.max.coerceIn(start, value.text.length)
    val inserted = value.text.substring(0, start) + text + value.text.substring(end)
    return TextFieldValue(inserted, TextRange(start + text.length))
}
