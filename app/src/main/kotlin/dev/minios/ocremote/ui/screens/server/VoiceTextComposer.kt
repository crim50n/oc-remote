package dev.minios.ocremote.ui.screens.server

import android.view.KeyEvent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.ArrowUp
import com.composables.icons.lucide.Lucide
import dev.minios.ocremote.R
import dev.minios.ocremote.data.voice.VoiceTextProblem

/** No persistence or audio side effects. Enter sends, Shift+Enter inserts a line break. */
@Composable
internal fun VoiceTextComposer(state: VoiceUiState, onChanged: (String) -> Unit, onSend: () -> Unit,
    onFocus: (Boolean) -> Unit = {}, maxLines: Int = 3) {
    // An inactive call has no editor, focus target or reserved composer space.
    // Remove it immediately on disconnect so a retiring animation cannot accept input.
    if (state.phase != VoicePhase.ACTIVE) return
    val entrance = remember { MutableTransitionState(false).apply { targetState = true } }
    AnimatedVisibility(
        visibleState = entrance,
        enter = fadeIn(tween(240)) +
            slideInVertically(tween(320, easing = FastOutSlowInEasing)) { it } +
            expandVertically(tween(320, easing = FastOutSlowInEasing), expandFrom = Alignment.Bottom),
        exit = ExitTransition.None,
    ) {
        VoiceTextComposerContent(state, onChanged, onSend, onFocus, maxLines)
    }
}

@Composable
private fun VoiceTextComposerContent(state: VoiceUiState, onChanged: (String) -> Unit, onSend: () -> Unit,
    onFocus: (Boolean) -> Unit, maxLines: Int) {
    var field by remember { mutableStateOf(TextFieldValue(state.textDraft)) }
    if (field.text != state.textDraft) field = TextFieldValue(state.textDraft)
    val canSend = state.phase == VoicePhase.ACTIVE && state.liveCommandsReady && !state.textSending &&
        dev.minios.ocremote.data.voice.validVoiceText(state.textDraft)
    // Clicking Send / the IME send action explicitly commits the displayed draft. A still
    // composing last word must not leave the button disabled after the call connects.
    val send = { if (canSend) { field = field.copy(composition = null); onSend() } }
    Column(Modifier.fillMaxWidth().padding(top = 8.dp).testTag("voiceTextComposer").hideInAppScreenshots(),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        OutlinedTextField(value = field, onValueChange = {
            if (state.phase == VoicePhase.ACTIVE && state.liveCommandsReady && it.text.length <= 4096 && '\u0000' !in it.text) { field = it; onChanged(it.text) }
        }, modifier = Modifier.fillMaxWidth().testTag("voiceTextInput").onFocusChanged { onFocus(it.isFocused) }
            .onPreviewKeyEvent { event ->
                val key = event.nativeKeyEvent
                val enter = key.keyCode == KeyEvent.KEYCODE_ENTER || key.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
                if (state.phase != VoicePhase.ACTIVE || !state.liveCommandsReady || !enter || field.composition != null || key.isCtrlPressed || key.isAltPressed ||
                    key.isMetaPressed || key.isSymPressed || key.isFunctionPressed) false
                else when (key.action) {
                    KeyEvent.ACTION_DOWN -> {
                        if (!key.isCanceled && key.repeatCount == 0) {
                            if (key.isShiftPressed) {
                                val next = voiceComposerNewline(field)
                                field = next
                                onChanged(next.text)
                            } else send()
                        }
                        true
                    }
                    KeyEvent.ACTION_UP -> true
                    else -> false
                }
            },
            placeholder = { Text(stringResource(R.string.voice_text_placeholder)) },
            enabled = state.phase == VoicePhase.ACTIVE && state.liveCommandsReady,
            minLines = 1, maxLines = maxLines.coerceIn(1, 3), shape = MaterialTheme.shapes.extraLarge,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send, autoCorrectEnabled = false),
            keyboardActions = KeyboardActions(onSend = { send() }),
            trailingIcon = {
                IconButton(onClick = send, enabled = canSend, modifier = Modifier.testTag("voiceTextSend")) {
                    if (state.textSending) dev.minios.ocremote.ui.components.ActivityIndicator(width = 22.dp, height = 16.dp)
                    else Icon(Lucide.ArrowUp, stringResource(R.string.voice_text_send))
                }
            })
        val problem = state.textProblem
        val hint = when {
            problem == VoiceTextProblem.UNAVAILABLE -> R.string.voice_text_unavailable
            problem == VoiceTextProblem.SUPERSEDED -> R.string.voice_text_superseded
            problem == VoiceTextProblem.UNCERTAIN -> R.string.voice_text_uncertain
            problem == VoiceTextProblem.FAILED -> R.string.voice_text_failed
            state.textSending -> R.string.voice_text_pending
            else -> null
        }
        hint?.let { Text(stringResource(it), Modifier.padding(horizontal = 12.dp),
            style = MaterialTheme.typography.bodySmall,
            color = if (problem != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

/** Preserve caret/selection; Shift+Enter must never invoke the IME send action. */
internal fun voiceComposerNewline(value: TextFieldValue): TextFieldValue {
    val start = value.selection.min
    val end = value.selection.max
    if (value.text.length - (end - start) >= 4096) return value
    return value.copy(text = value.text.replaceRange(start, end, "\n"),
        selection = TextRange(start + 1), composition = null)
}
