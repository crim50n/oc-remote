package dev.minios.ocremote.ui.screens.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Mic
import com.composables.icons.lucide.Square
import dev.minios.ocremote.R

/** One immutable recognition ticket per physical hold, including rejected/duplicate downs. */
internal class DictationHoldGesture(
    private val start: () -> Long?,
    private val release: (Long) -> Unit,
    private val cancel: (Long) -> Unit,
) {
    private var pressed = false
    private var ticket: Long? = null

    fun down() {
        if (pressed) return
        pressed = true
        ticket = start()
    }

    fun up() = finish(release)

    fun cancel() = finish(cancel)

    private fun finish(action: (Long) -> Unit) {
        val owned = ticket
        ticket = null
        pressed = false
        owned?.let(action)
    }
}

/**
 * Default touch starts on DOWN, not after a long-press timeout. Optional toggle touch and
 * semantics/keyboard activation use Start/Stop, without sending the resulting draft.
 */
@Composable
internal fun DictationMicButton(
    state: DictationState,
    enabled: Boolean,
    readState: () -> DictationState,
    onStart: () -> Long?,
    onRelease: (Long) -> Unit,
    onCancel: (Long) -> Unit,
    onActivate: () -> Boolean,
    onAccessibilityCancel: () -> Boolean,
    onHoldChange: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
    toggleMode: Boolean = false,
) {
    val start by rememberUpdatedState(onStart)
    val release by rememberUpdatedState(onRelease)
    val cancel by rememberUpdatedState(onCancel)
    val activate by rememberUpdatedState(onActivate)
    val accessibilityCancel by rememberUpdatedState(onAccessibilityCancel)
    val holdChange by rememberUpdatedState(onHoldChange)
    // Read the controller directly: collected Compose state may lag a final between DOWN/UP.
    val readCurrentState by rememberUpdatedState(readState)
    val gesture = remember { DictationHoldGesture({ start() }, { release(it) }, { cancel(it) }) }
    val tapGesture = remember { DictationTapGesture({ readCurrentState() }, { activate() }) }
    DisposableEffect(gesture, tapGesture) {
        onDispose {
            gesture.cancel()
            tapGesture.cancel()
        }
    }
    val active = state.phase != DictationPhase.IDLE
    val stopAction = state.phase == DictationPhase.PREPARING || state.phase == DictationPhase.MODEL_PREPARING ||
        state.phase == DictationPhase.LISTENING
    val description = stringResource(
        if (toggleMode) R.string.dictation_tap_to_record else R.string.dictation_hold_to_record,
    )
    val actionLabel = stringResource(if (stopAction) R.string.dictation_stop else R.string.dictation_start)
    val cancelLabel = stringResource(R.string.dictation_cancel)
    val status = stringResource(when (state.phase) {
        DictationPhase.IDLE -> R.string.dictation_title
        DictationPhase.PERMISSION -> R.string.dictation_permission_wait
        DictationPhase.PREPARING -> R.string.dictation_preparing
        DictationPhase.MODEL_PREPARING -> R.string.dictation_preparing
        DictationPhase.LISTENING -> R.string.dictation_listening
        DictationPhase.FINISHING -> R.string.dictation_finishing
    })
    Box(
        modifier = modifier
            .size(48.dp)
            .background(
                if (active) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                else androidx.compose.ui.graphics.Color.Transparent,
                CircleShape,
            )
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = description
                stateDescription = status
                liveRegion = LiveRegionMode.Polite
                if (!enabled) disabled()
                else {
                    if (state.phase != DictationPhase.FINISHING) {
                        onClick(label = actionLabel) { activate() }
                    }
                    if (active) customActions = listOf(
                        CustomAccessibilityAction(cancelLabel) { accessibilityCancel() },
                    )
                }
            }
            .onKeyEvent { event ->
                if (enabled && event.type == KeyEventType.KeyUp &&
                    (event.key == Key.Enter || event.key == Key.NumPadEnter || event.key == Key.Spacebar)
                ) activate() else false
            }
            .focusable(enabled)
            .pointerInput(enabled, toggleMode) {
                if (!enabled) return@pointerInput
                try {
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        down.consume()
                        // Latch the slot BEFORE a synchronous backend can finalize/update the draft.
                        holdChange(true)
                        try {
                            if (toggleMode) tapGesture.down() else gesture.down()
                            val up = waitForUpOrCancellation()
                            if (up != null) {
                                up.consume()
                                if (toggleMode) tapGesture.up() else gesture.up()
                            } else {
                                if (toggleMode) tapGesture.cancel() else gesture.cancel()
                            }
                        } finally {
                            // Also runs on interception, navigation, disablement and disposal.
                            gesture.cancel()
                            tapGesture.cancel()
                            holdChange(false)
                        }
                    }
                } finally {
                    gesture.cancel()
                    tapGesture.cancel()
                    holdChange(false)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        if (state.phase == DictationPhase.PREPARING || state.phase == DictationPhase.MODEL_PREPARING ||
            state.phase == DictationPhase.FINISHING
        ) {
            dev.minios.ocremote.ui.components.ActivityIndicator(width = 22.dp, height = 16.dp)
        } else {
            Icon(
                if (toggleMode && state.phase == DictationPhase.LISTENING) Lucide.Square else Lucide.Mic,
                contentDescription = null,
                modifier = Modifier.size(22.dp),
                tint = when {
                    !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.3f)
                    active -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
    }
}

internal fun dictationFailureMessage(failure: DictationFailure): Int = when (failure) {
    DictationFailure.UNAVAILABLE -> R.string.dictation_unavailable
    DictationFailure.UNSUPPORTED -> R.string.dictation_pcm_unsupported
    DictationFailure.LANGUAGE_UNSUPPORTED -> R.string.dictation_language_unsupported
    DictationFailure.LANGUAGE_UNAVAILABLE -> R.string.dictation_language_unavailable
    DictationFailure.PCM_SERVICE -> R.string.dictation_pcm_service_error
    DictationFailure.AUDIO -> R.string.dictation_audio_error
    DictationFailure.PERMISSION -> R.string.dictation_permission_denied
    DictationFailure.NO_MATCH -> R.string.dictation_no_match
    DictationFailure.TIMEOUT -> R.string.dictation_timeout
    DictationFailure.SERVICE -> R.string.dictation_service_error
}
