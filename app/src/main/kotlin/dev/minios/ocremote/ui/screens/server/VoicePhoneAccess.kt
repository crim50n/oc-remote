package dev.minios.ocremote.ui.screens.server

import dev.minios.ocremote.data.voice.PhoneVoiceKey
import dev.minios.ocremote.data.voice.PhoneVoiceKeyFailure
import dev.minios.ocremote.data.voice.PhoneVoiceKeyRead
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import dev.minios.ocremote.logging.AppLogger as Log

enum class VoiceSavedKeyStatus { UNKNOWN, MISSING, AVAILABLE, CORRUPT }
enum class VoiceKeyProblem { INVALID, STORAGE, MISSING, CORRUPT }
data class VoicePhoneAccessState(
    val saved: VoiceSavedKeyStatus = VoiceSavedKeyStatus.UNKNOWN,
    val useSaved: Boolean = false,
    val oneCallReady: Boolean = false,
    val busy: Boolean = false,
    val problem: VoiceKeyProblem? = null,
) {
    val ready get() = !busy && (oneCallReady || useSaved && saved == VoiceSavedKeyStatus.AVAILABLE)
}

/** Main-owned secrets, never part of StateFlow/SavedState/navigation. Read results and call keys are owned. */
internal class VoicePhoneAccess(
    private val scope: CoroutineScope,
    private val read: suspend () -> PhoneVoiceKeyRead,
    private val save: suspend (PhoneVoiceKey) -> Unit,
    private val delete: suspend () -> Unit,
    private val invalidate: () -> Unit,
) : AutoCloseable {
    private val _state = MutableStateFlow(VoicePhoneAccessState())
    val state = _state.asStateFlow()
    private var memory: PhoneVoiceKey? = null
    private var active: PhoneVoiceKey? = null
    private var job: Job? = null
    private var generation = 0L

    /** Source opt-in may reuse its saved key; inspection alone never selects a credential source. */
    fun inspect(useSaved: Boolean = false) = operation {
        val result = read()
        val status = when (result) {
            is PhoneVoiceKeyRead.Available -> try { VoiceSavedKeyStatus.AVAILABLE } finally { result.key.close() }
            PhoneVoiceKeyRead.Missing -> VoiceSavedKeyStatus.MISSING
            PhoneVoiceKeyRead.Corrupt -> VoiceSavedKeyStatus.CORRUPT
        }
        currentCoroutineContext().ensureActive()
        _state.value = _state.value.copy(saved = status,
            useSaved = status == VoiceSavedKeyStatus.AVAILABLE &&
                (_state.value.useSaved || useSaved && !_state.value.oneCallReady && active == null))
    }

    /** Takes ownership of input even if invalid. The editor must immediately clear its own Editable. */
    fun submit(input: CharArray, persist: Boolean) {
        val key = try { PhoneVoiceKey.fromUserInput(input) }
        catch (_: PhoneVoiceKeyFailure) {
            _state.value = _state.value.copy(problem = VoiceKeyProblem.INVALID)
            return
        } finally { input.fill('\u0000') }
        if (_state.value.busy) { key.close(); return }
        invalidate()
        clearMemory()
        if (!persist) {
            memory = key
            _state.value = _state.value.copy(oneCallReady = true, useSaved = false, problem = null)
        } else {
            operation(owned = key) {
                save(key)
                currentCoroutineContext().ensureActive()
                _state.value = _state.value.copy(saved = VoiceSavedKeyStatus.AVAILABLE, useSaved = true)
            }
        }
    }

    fun remove() {
        if (_state.value.busy) return
        invalidate()
        clearMemory()
        _state.value = _state.value.copy(useSaved = false)
        operation {
            delete()
            _state.value = _state.value.copy(saved = VoiceSavedKeyStatus.MISSING)
        }
    }

    suspend fun acquire(current: () -> Boolean): PhoneVoiceKey {
        if (!current()) throw CancellationException("Voice credential changed")
        val selected = if (_state.value.oneCallReady) memory.also {
            memory = null
            _state.value = _state.value.copy(oneCallReady = false)
        } else if (_state.value.useSaved) {
            when (val result = read()) {
                is PhoneVoiceKeyRead.Available -> result.key
                PhoneVoiceKeyRead.Missing -> {
                    _state.value = _state.value.copy(saved = VoiceSavedKeyStatus.MISSING, useSaved = false, problem = VoiceKeyProblem.MISSING)
                    null
                }
                PhoneVoiceKeyRead.Corrupt -> {
                    _state.value = _state.value.copy(saved = VoiceSavedKeyStatus.CORRUPT, useSaved = false, problem = VoiceKeyProblem.CORRUPT)
                    null
                }
            }
        } else null
        val key = selected ?: throw dev.minios.ocremote.data.voice.VoiceFailure(dev.minios.ocremote.data.voice.VoiceFailure.Reason.AUTH)
        try {
            currentCoroutineContext().ensureActive()
            if (!current()) throw CancellationException("Voice credential changed")
            active?.close()
            active = key
            return key
        } catch (e: Exception) { key.close(); throw e }
    }

    fun endCall() { active?.close(); active = null }
    fun clearMemory() {
        memory?.close(); memory = null
        _state.value = _state.value.copy(oneCallReady = false, useSaved = false)
    }

    private fun operation(owned: PhoneVoiceKey? = null, block: suspend () -> Unit) {
        job?.cancel()
        val token = ++generation
        _state.value = _state.value.copy(busy = true, problem = null)
        val next = scope.launch(start = CoroutineStart.LAZY) {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                Log.e("Voice", "Phone key action failed", PhoneVoiceKeyFailure(PhoneVoiceKeyFailure.Reason.STORAGE))
                if (token == generation) _state.value = _state.value.copy(problem = VoiceKeyProblem.STORAGE, useSaved = false)
            } finally {
                if (token == generation) { job = null; _state.value = _state.value.copy(busy = false) }
            }
        }
        next.invokeOnCompletion { owned?.close() }
        job = next
        next.start()
    }

    override fun close() {
        generation++
        job?.cancel(); job = null
        endCall(); clearMemory()
        _state.value = _state.value.copy(busy = false)
    }
}

/** Foreground initialization only; inspection preserves one-call precedence and never starts audio. */
internal fun restoreVoiceReasoningAccess(
    source: dev.minios.ocremote.data.voice.VoiceReasoningSource,
    access: VoicePhoneAccess,
) {
    if (source == dev.minios.ocremote.data.voice.VoiceReasoningSource.PHONE_RESPONSES)
        access.inspect(useSaved = true)
}
