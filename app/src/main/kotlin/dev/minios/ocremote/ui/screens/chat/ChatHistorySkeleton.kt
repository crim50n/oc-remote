package dev.minios.ocremote.ui.screens.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.progressSemantics
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import dev.minios.ocremote.R
import kotlin.math.cos
import kotlin.math.roundToInt

/**
 * One drawing layer and stable slot IDs from first source pixel to the end of the dissolve.
 * Scaffold chrome and accessibility copy do not participate in its layout after first draw.
 */
@Composable
internal fun ChatHistoryOverlay(
    handoff: ChatHistoryHandoff,
    announceLoading: Boolean,
    blockHistoryInput: Boolean,
    phase: State<Float>,
    padding: PaddingValues,
    maxContentWidth: Dp?,
    modifier: Modifier = Modifier,
) {
    val color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.16f)
    val density = LocalDensity.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val slots = handoff.frozen?.slots
    val label = stringResource(R.string.chat_history_loading)
    val inputGate = if (blockHistoryInput) Modifier.pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
        }
    } else Modifier
    BoxWithConstraints(
        modifier.clipToBounds().testTag("chat-history-overlay").then(inputGate)
            .onGloballyPositioned { handoff.viewport = Rect(it.positionInRoot(), it.size.toSize()) },
    ) {
        val windowSize = IntSize(constraints.maxWidth, constraints.maxHeight)
        val sources = handoff.sourceGeometry ?: with(density) {
            sourceGeometry(windowSize, padding, maxContentWidth, rtl)
        }
        val drawSlots = slots ?: sources.rects.mapIndexed { index, rect -> HistorySlot(index, rect, null, 0f) }
        Layout(
            // This is the only drawing surface for source, morph and dissolve.
            modifier = Modifier.testTag(if (slots == null) "chat-history-skeleton" else "chat-history-measured")
                .drawWithContent {
                    val progress = handoff.morph.value
                    val stillDrawingSource = slots == null && handoff.frozen == null
                    val pulse = if (stillDrawingSource) phase.value else handoff.lastDrawnPulse
                    val opacity = 1f - handoff.reveal.value
                    drawSlots.forEach { slot ->
                        val bounds = slot.bounds(progress)
                        val alpha = if (slots == null) historyPulse(pulse, slot.id) else slot.alpha(progress) * opacity
                        if (alpha > 0f && !bounds.isEmpty) {
                            val stretch = when {
                                slot.target == null -> 0f
                                slot.source == null -> 1f
                                else -> slot.stretch(progress)
                            }
                            fun corner(target: Dp) = CornerRadius(
                                (14.dp.toPx() + (target.toPx() - 14.dp.toPx()) * stretch)
                                    .coerceAtMost(bounds.minDimension / 2f),
                            )
                            val brushColor = color.copy(alpha = color.alpha * alpha)
                            val radius = corner(12.dp)
                            if (slot.target?.userBubble == true && stretch > 0f) {
                                val end = corner(4.dp)
                                drawPath(Path().apply {
                                    addRoundRect(RoundRect(
                                        rect = bounds,
                                        topLeft = if (rtl) end else radius,
                                        topRight = if (rtl) radius else end,
                                        bottomRight = radius,
                                        bottomLeft = radius,
                                    ))
                                }, brushColor)
                            } else drawRoundRect(brushColor, bounds.topLeft, bounds.size, radius)
                        }
                    }
                    drawContent()
                    if (stillDrawingSource) handoff.drewSources(sources, pulse)
                },
            content = {
                // Test-only bounds for the actual draw slots. The canvas has no accessibility children.
                for (slot in drawSlots) key(slot.id) {
                    Box(Modifier.testTag("chat-history-slot:${slot.id}")) {
                        val tag = if (slots == null) "chat-history-skeleton-bubble"
                            else slot.target?.let { "chat-history-placeholder:${it.key}" }
                        if (tag != null) Spacer(Modifier.matchParentSize().testTag(tag))
                    }
                }
                if (slots == null) Spacer(Modifier.testTag("chat-history-skeleton-bubbles"))
            },
        ) { measurables, _ ->
            val progress = handoff.morph.value
            val clip = Rect(0f, 0f, windowSize.width.toFloat(), windowSize.height.toFloat())
            val positions = drawSlots.map { it.bounds(progress).intersect(clip) } +
                if (slots == null) listOf(sources.viewport.intersect(clip)) else emptyList()
            val items = measurables.mapIndexed { index, measurable ->
                val rect = positions[index]
                measurable.measure(Constraints.fixed(
                    (rect.right.roundToInt() - rect.left.roundToInt()).coerceAtLeast(0),
                    (rect.bottom.roundToInt() - rect.top.roundToInt()).coerceAtLeast(0),
                ))
            }
            layout(windowSize.width, windowSize.height) {
                items.forEachIndexed { index, item ->
                    item.place(positions[index].left.roundToInt(), positions[index].top.roundToInt())
                }
            }
        }
        // Keep the live region in a dedicated node so it does not subsume the drawing layer.
        if (announceLoading) Spacer(Modifier.matchParentSize().progressSemantics().semantics {
            liveRegion = LiveRegionMode.Polite
            contentDescription = label
        })
    }
}

private fun Density.sourceGeometry(
    window: IntSize,
    padding: PaddingValues,
    maxContentWidth: Dp?,
    rtl: Boolean,
): HistorySources {
    val width = minOf(window.width.toFloat(), maxContentWidth?.toPx() ?: window.width.toFloat())
    val horizontalMargin = 20.dp.toPx().coerceAtMost(width / 2f)
    val top = (padding.calculateTopPadding().toPx() + 12.dp.toPx()).coerceIn(0f, window.height.toFloat())
    val bottom = (window.height - padding.calculateBottomPadding().toPx() - 12.dp.toPx()).coerceAtLeast(top)
    val viewport = Rect(
        left = (window.width - width) / 2f + horizontalMargin,
        top = top,
        right = (window.width + width) / 2f - horizontalMargin,
        bottom = bottom,
    )
    if (viewport.isEmpty) return HistorySources(viewport, emptyList())
    val gap = 12.dp.toPx()
    val count = ((viewport.height + gap) / 64.dp.toPx()).toInt().coerceIn(1, 16)
    val rowCap = (viewport.height - gap * (count - 1)) / count
    val rowHeights = listOf(36.dp, 58.dp, 42.dp, 52.dp)
    val widthFractions = listOf(0.46f, 0.76f, 0.61f, 0.84f)
    val heights = List(count) { minOf(rowCap, rowHeights[it % 4].toPx()) }
    val spacing = if (count == 1) 0f else (viewport.height - heights.sum()) / (count - 1)
    var y = viewport.top
    val rects = heights.mapIndexed { index, height ->
        val rectWidth = viewport.width * widthFractions[index % 4]
        val end = (index % 2 == 0) != rtl
        val left = if (end) viewport.right - rectWidth else viewport.left
        Rect(left, y, left + rectWidth, y + height).also { y += height + spacing }
    }
    return HistorySources(viewport, rects)
}

internal fun historyPulse(phase: Float, index: Int): Float =
    0.56f + 0.44f * (1f - cos(phase + index * 0.42f)) / 2f
