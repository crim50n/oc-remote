package dev.minios.ocremote.ui.screens.chat

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

internal val ComposerControlsGap = 2.dp

/** Keep the frame tall enough for one line of status, without an empty row in the idle UI. */
@Composable
internal fun ComposerStatusFrame(
    status: (@Composable () -> Unit)?,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val statusLineHeight = with(LocalDensity.current) { MaterialTheme.typography.labelSmall.lineHeight.toDp() }
    val extraHeight = maxOf(14.dp, statusLineHeight) + 8.dp
    Column(
        modifier.fillMaxWidth().then(if (status == null) Modifier.padding(top = extraHeight) else Modifier),
    ) {
        if (status != null) {
            Box(Modifier.fillMaxWidth().heightIn(min = extraHeight), contentAlignment = Alignment.CenterStart) {
                status()
            }
        }
        content()
    }
}

/** Both arrangements keep the editor and action in the same composition slots. */
@Composable
internal fun ChatComposerLayout(
    expanded: Boolean,
    modifier: Modifier = Modifier,
    field: @Composable () -> Unit,
    attachment: @Composable () -> Unit,
    settings: @Composable () -> Unit,
    action: @Composable () -> Unit,
) {
    val expansion = animateFloatAsState(
        targetValue = if (expanded) 1f else 0f,
        animationSpec = tween(durationMillis = if (expanded) 220 else 180, easing = FastOutSlowInEasing),
        label = "chat composer expansion",
    )
    Layout(
        modifier = modifier.fillMaxWidth().clipToBounds(),
        content = {
            Box(propagateMinConstraints = true) { field() }
            Box { attachment() }
            Box(
                Modifier.graphicsLayer {
                    val reveal = ((expansion.value - 0.55f) / 0.45f).coerceIn(0f, 1f)
                    alpha = reveal * reveal
                }.then(if (expanded) Modifier else Modifier.clearAndSetSemantics {}),
            ) {
                if (expanded || expansion.value > 0f) settings()
            }
            Box { action() }
        },
    ) { (fieldMeasurable, attachMeasurable, settingsMeasurable, actionMeasurable), constraints ->
        val progress = expansion.value
        fun between(start: Int, end: Int) = (start + (end - start) * progress).roundToInt()
        val width = constraints.maxWidth
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val right = actionMeasurable.measure(loose)
        val attach = attachMeasurable.measure(loose.copy(maxWidth = width - right.width))
        val remainingWidth = width - right.width - attach.width
        val controls = settingsMeasurable.measure(loose.copy(maxWidth = remainingWidth))
        val compactHeight = maxOf(attach.height, right.height)
        val controlsHeight = maxOf(attach.height, controls.height, right.height)
        val rowGap = if (controlsHeight > 0) {
            ComposerControlsGap.roundToPx().coerceAtMost(constraints.maxHeight - controlsHeight)
        } else {
            0
        }
        val fieldWidth = between(remainingWidth, width)
        val fieldHeight = if (constraints.hasBoundedHeight) {
            constraints.maxHeight - between(0, controlsHeight + rowGap)
        } else {
            constraints.maxHeight
        }
        val editor = fieldMeasurable.measure(
            loose.copy(minWidth = fieldWidth, maxWidth = fieldWidth, maxHeight = fieldHeight),
        )
        val compactRowHeight = maxOf(editor.height, compactHeight)
        val controlsTop = between(0, editor.height + rowGap)
        val rowHeight = between(compactRowHeight, controlsHeight)
        val height = controlsTop + rowHeight

        layout(width, constraints.constrainHeight(height)) {
            editor.placeRelative(between(attach.width, 0), between((compactRowHeight - editor.height) / 2, 0))
            attach.placeRelative(0, controlsTop + (rowHeight - attach.height) / 2)
            if (progress > 0.55f) controls.placeRelative(attach.width, controlsTop + (rowHeight - controls.height) / 2)
            right.placeRelative(width - right.width, controlsTop + (rowHeight - right.height) / 2)
        }
    }
}
