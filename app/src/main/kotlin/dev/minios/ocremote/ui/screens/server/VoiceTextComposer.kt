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
import dev.minios.ocremote.data.voice.VoiceLiveClientProtocol
import dev.minios.ocremote.data.voice.VoiceTextProblem
import dev.minios.ocremote.data.voice.validVoiceText

/** Editing never starts audio. Enter invokes the visible send action; Shift+Enter adds a line break. */
@Composable
internal fun VoiceTextComposer(state: VoiceUiState, onChanged: (String) -> Unit, onSend: () -> Unit,
    onFocus: (Boolean) -> Unit = {}, maxLines: Int = 3,
    preCall: Boolean = false, canStart: Boolean = false, pendingStart: Boolean = false, showHints: Boolean = true) {
    val visible = if (preCall) state.isPreCall else state.phase == VoicePhase.ACTIVE
    if (!visible) return
    val canEdit = state.canEditText && !pendingStart
    val canSubmit = if (preCall) canStart && !state.textSending else state.canSubmitActiveText
    val canSend = canEdit && canSubmit && validVoiceText(state.textDraft)
    val entrance = remember { MutableTransitionState(false).apply { targetState = true } }
    AnimatedVisibility(
        visibleState = entrance,
        enter = fadeIn(tween(240)) +
            slideInVertically(tween(320, easing = FastOutSlowInEasing)) { it } +
            expandVertically(tween(320, easing = FastOutSlowInEasing), expandFrom = Alignment.Bottom),
        exit = ExitTransition.None,
    ) {
        VoiceTextComposerContent(state, onChanged, onSend, onFocus, maxLines, preCall, canEdit, canSend, showHints)
    }
}

@Composable
private fun VoiceTextComposerContent(state: VoiceUiState, onChanged: (String) -> Unit, onSend: () -> Unit,
    onFocus: (Boolean) -> Unit, maxLines: Int, preCall: Boolean, canEdit: Boolean, canSend: Boolean, showHints: Boolean) {
    var field by remember { mutableStateOf(TextFieldValue(state.textDraft)) }
    if (field.text != state.textDraft) field = TextFieldValue(state.textDraft)
    // Clicking Send / the IME send action explicitly commits the displayed draft.
    val send = { if (canSend) { field = field.copy(composition = null); onSend() } }
    Column(Modifier.fillMaxWidth().padding(top = 8.dp).testTag("voiceTextComposer").hideInAppScreenshots(),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = field,
                onValueChange = {
                    if (canEdit && it.text.length <= VoiceLiveClientProtocol.MAX_UTTERANCE && '\u0000' !in it.text) {
                        field = it
                        onChanged(it.text)
                    }
                },
                modifier = Modifier.weight(1f).testTag("voiceTextInput").onFocusChanged { onFocus(it.isFocused) }
                    .onPreviewKeyEvent { event ->
                        val key = event.nativeKeyEvent
                        val enter = key.keyCode == KeyEvent.KEYCODE_ENTER || key.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
                        if (!canEdit || !enter || field.composition != null || key.isCtrlPressed || key.isAltPressed ||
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
                enabled = canEdit,
                minLines = 1,
                maxLines = maxLines.coerceIn(1, 3),
                shape = MaterialTheme.shapes.extraLarge,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send, autoCorrectEnabled = false),
                keyboardActions = KeyboardActions(onSend = { send() }),
            )
            // The editable field's decoration must not own or shrink this action's hit area.
            IconButton(onClick = send, enabled = canSend, modifier = Modifier.size(48.dp).testTag("voiceTextSend")) {
                if (state.textSending) dev.minios.ocremote.ui.components.ActivityIndicator(width = 22.dp, height = 16.dp)
                else Icon(Lucide.ArrowUp, stringResource(
                    if (preCall) R.string.voice_text_start_send else R.string.voice_text_send))
            }
        }
        if (showHints) VoiceTextComposerHints(state, preCall)
    }
}

@Composable
internal fun VoiceTextComposerHints(state: VoiceUiState, preCall: Boolean) {
    val hasStandbyHint = !preCall && state.liveStandby
    val problem = state.textProblem
    val hint = when {
        problem == VoiceTextProblem.UNAVAILABLE -> R.string.voice_text_unavailable
        problem == VoiceTextProblem.SUPERSEDED -> R.string.voice_text_superseded
        problem == VoiceTextProblem.UNCERTAIN -> R.string.voice_text_uncertain
        problem == VoiceTextProblem.FAILED -> R.string.voice_text_failed
        state.textSending -> R.string.voice_text_pending
        else -> null
    }
    if (hasStandbyHint || hint != null) Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (hasStandbyHint) {
            val standbyHint = when {
                state.liveCommandsReady -> R.string.voice_text_standby_reply
                state.muted -> R.string.voice_text_standby_wait_muted
                else -> R.string.voice_text_standby_wait
            }
            Text(stringResource(standbyHint),
                modifier = Modifier.padding(horizontal = 12.dp).testTag("voiceTextStandbyHint"),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
    if (value.text.length - (end - start) >= VoiceLiveClientProtocol.MAX_UTTERANCE) return value
    return value.copy(text = value.text.replaceRange(start, end, "\n"),
        selection = TextRange(start + 1), composition = null)
}
