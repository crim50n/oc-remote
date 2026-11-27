package dev.minios.ocremote.ui.screens.chat

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

internal val ComposerControlsGap = 2.dp
internal val ComposerSettingTouchSize = 48.dp
private val ComposerSettingsGap = 4.dp
private const val SETTINGS_REVEAL_START = 0.55f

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

/** Keep the editor and action in the same composition slots in every arrangement. */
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
    ComposerHeightOverflow(expanded, modifier) { innerModifier ->
    Layout(
        modifier = innerModifier.fillMaxWidth().clipToBounds(),
        content = {
            Box(propagateMinConstraints = true) { field() }
            Box { attachment() }
            Box(
                Modifier.graphicsLayer {
                    val reveal = ((expansion.value - SETTINGS_REVEAL_START) / (1f - SETTINGS_REVEAL_START))
                        .coerceIn(0f, 1f)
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
        val compactHeight = maxOf(attach.height, right.height)
        val separateSettings = remainingWidth < settingsMeasurable.minIntrinsicWidth(0)
        val controls = settingsMeasurable.measure(
            if (separateSettings) {
                loose.copy(maxHeight = if (loose.hasBoundedHeight) loose.maxHeight - compactHeight else Constraints.Infinity)
            } else {
                loose.copy(maxWidth = remainingWidth)
            },
        )
        val controlsHeight = if (separateSettings) compactHeight else maxOf(compactHeight, controls.height)
        val separateHeight = if (separateSettings) controls.height else 0
        val gapBudget = constraints.maxHeight - controlsHeight - separateHeight
        val rowGap = if (controlsHeight > 0) {
            ComposerControlsGap.roundToPx().coerceAtMost(gapBudget)
        } else {
            0
        }
        val separateGap = if (separateHeight > 0) {
            ComposerControlsGap.roundToPx().coerceAtMost(gapBudget - rowGap)
        } else {
            0
        }
        // Make room for the entire settings row before the controls become visible.
        val separateSpace = ((separateHeight + separateGap) * (progress / SETTINGS_REVEAL_START).coerceAtMost(1f))
            .roundToInt()
        val fieldWidth = between(remainingWidth, width)
        val fieldHeight = if (constraints.hasBoundedHeight) {
            constraints.maxHeight - between(0, controlsHeight + rowGap) - separateSpace
        } else {
            constraints.maxHeight
        }
        val editor = fieldMeasurable.measure(
            loose.copy(minWidth = fieldWidth, maxWidth = fieldWidth, maxHeight = fieldHeight),
        )
        val compactRowHeight = maxOf(editor.height, compactHeight)
        val controlsTop = between(0, editor.height + rowGap)
        val rowHeight = between(compactRowHeight, controlsHeight)
        val actionTop = controlsTop + separateSpace
        val height = actionTop + rowHeight

        layout(width, constraints.constrainHeight(height)) {
            editor.placeRelative(between(attach.width, 0), between((compactRowHeight - editor.height) / 2, 0))
            attach.placeRelative(0, actionTop + (rowHeight - attach.height) / 2)
            if (progress > SETTINGS_REVEAL_START) {
                if (separateSettings) controls.placeRelative(0, controlsTop)
                else controls.placeRelative(attach.width, controlsTop + (rowHeight - controls.height) / 2)
            }
            right.placeRelative(width - right.width, actionTop + (rowHeight - right.height) / 2)
        }
    }
    }
}

@Composable
private fun ComposerHeightOverflow(
    expanded: Boolean,
    modifier: Modifier,
    content: @Composable (Modifier) -> Unit,
) {
    BoxWithConstraints(modifier.fillMaxWidth(), propagateMinConstraints = true) {
        // After IME/insets, an unusually short window cannot fit the editor plus
        // two control rows. Let the user scroll to all controls instead of
        // measuring the focused text field or the context target down to zero.
        val overflow = expanded && constraints.hasBoundedHeight && maxHeight < 170.dp
        val scroll = rememberScrollState()
        LaunchedEffect(overflow) {
            if (!overflow) scroll.scrollTo(0)
        }
        content(if (overflow) Modifier.verticalScroll(scroll) else Modifier)
    }
}

/** Children are in display order: agent, model, context, omitting unavailable controls. */
@Composable
internal fun ComposerSettingsLayout(
    hasAgent: Boolean,
    modelMinWidth: Dp?,
    hasContext: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val measurePolicy = remember(hasAgent, modelMinWidth, hasContext) {
        ComposerSettingsMeasurePolicy(hasAgent, modelMinWidth, hasContext)
    }
    Layout(content = content, modifier = modifier, measurePolicy = measurePolicy)
}

private class ComposerSettingsMeasurePolicy(
    private val hasAgent: Boolean,
    private val modelMinWidth: Dp?,
    private val hasContext: Boolean,
) : MeasurePolicy {
    // Report usable control widths, not the intrinsic widths of the full labels.
    override fun IntrinsicMeasureScope.minIntrinsicWidth(measurables: List<IntrinsicMeasurable>, height: Int): Int =
        minimumWidth(measurables.size)

    private fun IntrinsicMeasureScope.minimumWidth(count: Int): Int {
        val fixedCount = count - (if (modelMinWidth != null) 1 else 0)
        return fixedCount * ComposerSettingTouchSize.roundToPx() +
            (modelMinWidth?.roundToPx() ?: 0) + (count - 1).coerceAtLeast(0) * ComposerSettingsGap.roundToPx()
    }

    override fun MeasureScope.measure(measurables: List<Measurable>, constraints: Constraints): MeasureResult {
        val gap = ComposerSettingsGap.roundToPx()
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val context = if (hasContext) measurables.last().measure(loose) else null

        if (loose.maxWidth < minimumWidth(measurables.size)) {
            // Even the standalone row is too narrow. Stack rather than squeezing touch targets.
            val labels = measurables.dropLast(if (hasContext) 1 else 0)
            var height = context?.height ?: 0
            val placeables = labels.map { label ->
                val limit = if (loose.hasBoundedHeight) loose.maxHeight - height else Constraints.Infinity
                label.measure(loose.copy(maxHeight = limit)).also { height += it.height }
            } + listOfNotNull(context)
            val stackGap = if (placeables.size > 1) {
                ComposerControlsGap.roundToPx().coerceAtMost((loose.maxHeight - height) / (placeables.size - 1))
            } else {
                0
            }
            return layout(
                constraints.constrainWidth(placeables.maxOfOrNull { it.width } ?: 0),
                constraints.constrainHeight(height + stackGap * (placeables.size - 1).coerceAtLeast(0)),
            ) {
                var y = 0
                for (placeable in placeables) {
                    placeable.placeRelative(0, y)
                    y += placeable.height + stackGap
                }
            }
        }

        // Measure the fixed ring first, then keep the agent natural when possible. The model
        // receives only what is left, so its label ellipsizes without crowding out a control.
        val labelRoom = if (loose.hasBoundedWidth) {
            loose.maxWidth - (context?.width ?: 0) - (measurables.size - 1).coerceAtLeast(0) * gap
        } else {
            Constraints.Infinity
        }
        val agent = if (hasAgent) {
            val agentRoom = if (loose.hasBoundedWidth) labelRoom - (modelMinWidth?.roundToPx() ?: 0) else labelRoom
            measurables.first().measure(loose.copy(maxWidth = agentRoom))
        } else {
            null
        }
        val model = if (modelMinWidth != null) {
            val modelRoom = if (loose.hasBoundedWidth) labelRoom - (agent?.width ?: 0) else labelRoom
            measurables[if (hasAgent) 1 else 0].measure(loose.copy(maxWidth = modelRoom))
        } else {
            null
        }
        val placeables = listOfNotNull(agent, model, context)
        val width = placeables.sumOf { it.width } + (placeables.size - 1).coerceAtLeast(0) * gap
        val height = placeables.maxOfOrNull { it.height } ?: 0
        return layout(constraints.constrainWidth(width), constraints.constrainHeight(height)) {
            var x = 0
            for (placeable in placeables) {
                placeable.placeRelative(x, (height - placeable.height) / 2)
                x += placeable.width + gap
            }
        }
    }
}
