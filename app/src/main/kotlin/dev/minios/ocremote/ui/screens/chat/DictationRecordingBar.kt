package dev.minios.ocremote.ui.screens.chat

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.inset
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Constraints
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Plus
import com.composables.icons.lucide.Square
import com.composables.icons.lucide.X
import dev.minios.ocremote.R
import dev.minios.ocremote.ui.components.drawVoiceActivityWaveform
import dev.minios.ocremote.ui.components.rememberActivityPhase
import dev.minios.ocremote.ui.components.voiceActivityPalette
import dev.minios.ocremote.ui.components.voiceVisualLevel
import kotlin.math.sin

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
internal fun DictationRecordingBar(
    state: DictationState,
    onCancel: () -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
    showStop: Boolean = true,
    showCancel: Boolean = true,
) {
    val listening = state.phase == DictationPhase.LISTENING
    val finishing = state.phase == DictationPhase.FINISHING
    val status = stringResource(when (state.phase) {
        DictationPhase.PERMISSION -> R.string.dictation_permission_wait
        DictationPhase.LISTENING -> R.string.dictation_listening
        DictationPhase.FINISHING -> R.string.dictation_finishing
        else -> R.string.dictation_preparing
    })
    val phase = rememberActivityPhase(state.phase != DictationPhase.IDLE, 2400)
    val target = if (listening) voiceVisualLevel(state.audioLevel) else 0f
    val energy = animateFloatAsState(target, tween(if (target > 0f) 65 else 180), label = "dictation envelope")
    val palette = voiceActivityPalette()
    val ink = if (finishing) palette.aqua else palette.iris
    Row(modifier.fillMaxWidth().heightIn(min = 52.dp).testTag("dictationRecordingBar")
        .semantics { stateDescription = status; liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        if (showCancel) DictationCancelButton(onCancel, Modifier.size(44.dp))
        Box(Modifier.weight(1f).fillMaxHeight().testTag("dictationWaveform").clearAndSetSemantics { }
            .drawWithCache {
                val outline = Stroke(1.dp.toPx())
                val edge = 2.dp.toPx()
                val capsuleHeight = size.height - 2f * edge - outline.width
                val capsuleWidth = size.width - outline.width
                val capsule = Size(capsuleWidth.coerceAtLeast(0f), capsuleHeight.coerceAtLeast(0f))
                val corner = CornerRadius(capsule.height / 2f)
                val capsuleTopLeft = Offset(outline.width / 2f, (size.height - capsule.height) / 2f)
                val body = Brush.horizontalGradient(listOf(palette.bodyStart, palette.bodyEnd), endX = size.width)
                val pad = minOf(12.dp.toPx(), size.width / 4f)
                val pitch = 9.dp.toPx()
                val count = ((size.width - 2f * pad) / pitch).toInt().coerceIn(1, 17)
                val stroke = 3.dp.toPx()
                onDrawBehind {
                    if (capsule.width > 0f && capsule.height > 0f) {
                        drawRoundRect(body, capsuleTopLeft, capsule, corner)
                        drawRoundRect(ink.copy(alpha = 0.34f), capsuleTopLeft, capsule, corner, style = outline)
                    }
                    if (listening && capsule.height > 0f) {
                        val verticalPad = minOf(3.dp.toPx(), capsule.height / 4f)
                        inset(pad, capsuleTopLeft.y + verticalPad) {
                            drawVoiceActivityWaveform(palette, count, energy.value, phase.value, maxStrokePx = stroke)
                        }
                    } else if (state.phase != DictationPhase.IDLE && size.width > 2f * pad) {
                        // Preparation and finalization are processing, not a fake mic waveform.
                        val span = size.width - 2f * pad
                        val length = span * 0.28f
                        val start = pad + (span - length) * (1f + sin(phase.value)) * 0.5f
                        drawLine(ink.copy(alpha = 0.20f), Offset(pad, center.y), Offset(size.width - pad, center.y),
                            stroke, StrokeCap.Round)
                        drawLine(ink, Offset(start, center.y), Offset(start + length, center.y), stroke, StrokeCap.Round)
                    }
                }
            })
        if (showStop) IconButton(onStop, enabled = state.phase != DictationPhase.FINISHING,
            modifier = Modifier.size(44.dp)) {
            Icon(Lucide.Square, stringResource(R.string.dictation_stop), Modifier.size(18.dp), tint = ink)
        }
    }
}

@Composable
internal fun ComposerAttachmentButton(
    recording: Boolean,
    onAttach: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val rotation = animateFloatAsState(if (recording) 45f else 0f, tween(180), label = "attach to cancel")
    IconButton(onClick = if (recording) onCancel else onAttach, modifier = modifier.size(48.dp)) {
        Icon(
            Lucide.Plus,
            contentDescription = stringResource(if (recording) R.string.dictation_cancel else R.string.chat_attach),
            modifier = Modifier.size(24.dp).graphicsLayer { rotationZ = rotation.value },
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (recording) 1f else 0.78f),
        )
    }
}

@Composable
internal fun DictationCancelButton(onCancel: () -> Unit, modifier: Modifier = Modifier.size(48.dp)) {
    IconButton(onCancel, modifier) {
        Icon(
            Lucide.X,
            contentDescription = stringResource(R.string.dictation_cancel),
            modifier = Modifier.size(22.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
