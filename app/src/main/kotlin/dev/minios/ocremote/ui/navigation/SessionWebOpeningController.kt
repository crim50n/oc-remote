package dev.minios.ocremote.ui.navigation

import dev.minios.ocremote.domain.model.WebOpeningPreference
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal data class SessionWebOpeningTarget(val link: SessionWebLink, val configurationRevision: Long)

internal data class SessionWebOpeningState(
    val target: SessionWebOpeningTarget? = null,
    val choosing: Boolean = false,
    val busy: Boolean = false,
    val failed: Boolean = false,
)

/** One explicit menu request. Settings are read before routing, never from a cold UI default. */
internal class SessionWebOpeningController(
    private val scope: CoroutineScope,
    private val currentTarget: () -> SessionWebOpeningTarget?,
    private val readPreference: suspend () -> WebOpeningPreference,
    private val savePreference: suspend (WebOpeningPreference) -> Unit,
    private val openInApp: (SessionWebLink) -> Unit,
    private val openExternal: (SessionWebLink) -> Unit,
    private val onFailure: () -> Unit,
) {
    private val _state = MutableStateFlow(SessionWebOpeningState())
    val state = _state.asStateFlow()
    private var generation = 0L

    fun request() {
        if (_state.value.busy) return
        val target = currentTarget() ?: return
        val token = ++generation
        _state.value = SessionWebOpeningState(target, busy = true)
        scope.launch {
            try {
                val preference = readPreference()
                ensureActive()
                if (!current(token, target)) return@launch
                if (preference == WebOpeningPreference.ASK) {
                    _state.value = SessionWebOpeningState(target, choosing = true)
                } else {
                    open(target, preference)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("SessionWebOpening", "Unable to read web opening preference", e)
                if (current(token, target)) fail(target)
            } finally {
                if (token == generation && currentTarget() != target) dismiss()
            }
        }
    }

    fun choose(preference: WebOpeningPreference, remember: Boolean) {
        val target = _state.value.target ?: return
        if (_state.value.busy || !_state.value.choosing || preference == WebOpeningPreference.ASK) return
        val token = ++generation
        if (!current(token, target)) { dismiss(); return }
        _state.value = _state.value.copy(busy = true)
        scope.launch {
            try {
                ensureActive()
                if (!current(token, target)) return@launch
                if (remember) savePreference(preference)
                ensureActive()
                if (!current(token, target)) return@launch
                open(target, preference)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("SessionWebOpening", "Unable to save web opening preference", e)
                if (current(token, target)) fail(target)
            } finally {
                if (token == generation && currentTarget() != target) dismiss()
            }
        }
    }

    fun dismiss() {
        generation++
        _state.value = SessionWebOpeningState()
    }

    private fun current(token: Long, target: SessionWebOpeningTarget): Boolean =
        token == generation && currentTarget() == target

    private fun open(target: SessionWebOpeningTarget, preference: WebOpeningPreference) {
        try {
            when (preference) {
                WebOpeningPreference.IN_APP -> openInApp(target.link)
                WebOpeningPreference.EXTERNAL_BROWSER -> openExternal(target.link)
                WebOpeningPreference.ASK -> return
            }
            _state.value = SessionWebOpeningState()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("SessionWebOpening", "Unable to open session web interface", e)
            fail(target)
        }
    }

    private fun fail(target: SessionWebOpeningTarget) {
        _state.value = SessionWebOpeningState(target, choosing = true, failed = true)
        onFailure()
    }
}
