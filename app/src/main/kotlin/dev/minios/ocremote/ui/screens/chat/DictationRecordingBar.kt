package dev.minios.ocremote.ui.screens.chat

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Constraints
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Square
import com.composables.icons.lucide.X
import dev.minios.ocremote.R
import dev.minios.ocremote.ui.components.rememberActivityPhase
import kotlin.math.*

/**
 * The actual editor measures this shared slot in every phase, including multiline drafts and
 * font/window changes. Recording replaces only placement, so its controls cannot resize the row.
 * The caller disables its editor while recording; hidden editor semantics and hit targets are absent.
 */
@Composable
internal fun DictationComposerSlot(
    recording: Boolean,
    modifier: Modifier = Modifier,
    recordingBar: @Composable () -> Unit,
    editor: @Composable BoxScope.() -> Unit,
) {
    Layout(content = {
        Box(Modifier.fillMaxWidth().then(if (recording) Modifier.clearAndSetSemantics {} else Modifier),
            propagateMinConstraints = true, content = editor)
        if (recording) Box(propagateMinConstraints = true) { recordingBar() }
    }, modifier = modifier) { measurables, constraints ->
        val field = measurables[0].measure(constraints)
        val overlay = if (recording) measurables[1].measure(Constraints.fixed(field.width, field.height)) else null
        layout(field.width, field.height) {
            if (overlay != null) overlay.placeRelative(0, 0) else field.placeRelative(0, 0)
        }
    }
}

/** Existing capture's RMS drives the ribbon; no extra recorder, recording, or automatic send. */
@Composable
internal fun DictationRecordingBar(state: DictationState, onCancel: () -> Unit, onStop: () -> Unit,
    modifier: Modifier = Modifier, showStop: Boolean = true) {
    val listening = state.phase == DictationPhase.LISTENING
    val processing = state.phase == DictationPhase.PREPARING || state.phase == DictationPhase.MODEL_PREPARING ||
        state.phase == DictationPhase.FINISHING
    val status = stringResource(if (listening) R.string.dictation_listening else if (state.phase == DictationPhase.FINISHING)
        R.string.dictation_finishing else R.string.dictation_preparing)
    val phase = rememberActivityPhase(state.phase != DictationPhase.IDLE, 2400)
    val energy = animateFloatAsState(if (listening) state.audioLevel else 0f,
        tween(if (state.audioLevel > 0f && listening) 55 else 220), label = "dictation envelope")
    val accent = MaterialTheme.colorScheme.primary
    val secondary = MaterialTheme.colorScheme.tertiary
    Row(modifier.fillMaxWidth().heightIn(min = 52.dp).testTag("dictationRecordingBar")
        .semantics { stateDescription = status; liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        IconButton(onCancel, Modifier.size(44.dp)) { Icon(Lucide.X, stringResource(R.string.dictation_cancel), Modifier.size(22.dp)) }
        Canvas(Modifier.weight(1f).height(44.dp).testTag("dictationWaveform").clearAndSetSemantics { }) {
            val t = phase.value
            val level = energy.value.coerceIn(0f, 1f)
            val pitch = 4.8.dp.toPx()
            val columns = (size.width / pitch).toInt().coerceIn(1, 128)
            val rows = 7
            val originX = (size.width - (columns - 1) * pitch) / 2f
            val centerY = size.height / 2f
            for (column in 0 until columns) {
                val x = column.toFloat() / (columns - 1).coerceAtLeast(1)
                val window = sin(PI.toFloat() * x).coerceAtLeast(0f).pow(0.55f)
                // Silence is a calm baseline. Preparation scans are intentionally not a fake waveform.
                val wave = level * window * (sin(x * 10f - t * 2f) * 0.65f + sin(x * 19f + t) * 0.35f)
                val beam = if (processing) ((cos(x * 5f - t) + 1f) / 2f).pow(5f) else 0f
                for (row in 0 until rows) {
                    val yy = (row - 3) / 3f
                    val distance = abs(yy - wave)
                    val ink = exp(-distance * distance / (0.025f + level * 0.035f)) * (0.32f + level * 0.68f)
                    val brightness = (if (listening) ink else beam * exp(-yy * yy * 2f)) * window
                    val color = lerp(accent, secondary, (x * 0.35f + brightness * 0.20f).coerceIn(0f, 1f))
                    val center = Offset(originX + column * pitch, centerY + yy * 16.dp.toPx())
                    val radius = (0.72f + brightness * 0.70f).dp.toPx()
                    if (brightness > 0.3f) drawCircle(color.copy(alpha = brightness * 0.08f), radius * 2.3f, center)
                    drawCircle(color.copy(alpha = 0.055f * window + 0.90f * brightness), radius, center)
                }
            }
        }
        if (showStop) IconButton(onStop, enabled = state.phase != DictationPhase.FINISHING,
            modifier = Modifier.size(44.dp)) {
            Icon(Lucide.Square, stringResource(R.string.dictation_stop), Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
        }
    }
}
