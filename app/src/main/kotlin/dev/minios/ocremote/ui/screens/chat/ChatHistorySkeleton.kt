package dev.minios.ocremote.ui.screens.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.progressSemantics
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawStyle
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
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
import dev.minios.ocremote.ui.components.chatSkeletonInk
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
    emptyExit: Boolean = false,
) {
    val ink = chatSkeletonInk()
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
        val tag = when {
            emptyExit -> "chat-history-empty-exit"
            slots == null -> "chat-history-skeleton"
            else -> "chat-history-measured"
        }
        Layout(
            // This is the only drawing surface for source, morph and dissolve.
            modifier = Modifier.testTag(tag)
                .drawWithContent {
                    val progress = handoff.morph.value
                    val stillDrawingSource = !emptyExit && slots == null && handoff.frozen == null
                    val pulse = if (stillDrawingSource) phase.value else handoff.lastDrawnPulse
                    val opacity = 1f - handoff.reveal.value
                    val exit = if (emptyExit) handoff.emptyDissolve.value else 0f
                    val canvasBounds = Rect(0f, 0f, size.width, size.height)
                    var paintedSource = false
                    drawSlots.forEach { slot ->
                        var bounds = slot.bounds(progress)
                        val alpha = when {
                            emptyExit -> {
                                val dissolve = emptySlotProgress(exit, slot.id, drawSlots.lastIndex)
                                // Pull only the free edge in, leaving the row's outer edge and y position fixed.
                                val narrowing = bounds.width * 0.10f * dissolve
                                bounds = if (bounds.center.x > sources.viewport.center.x) {
                                    Rect(bounds.left + narrowing, bounds.top, bounds.right, bounds.bottom)
                                } else {
                                    Rect(bounds.left, bounds.top, bounds.right - narrowing, bounds.bottom)
                                }
                                historyPulse(pulse, slot.id) * (1f - dissolve)
                            }
                            slots == null -> historyPulse(pulse, slot.id)
                            else -> slot.alpha(progress) * opacity
                        }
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
                            val radius = corner(12.dp)
                            val path = if (slot.target?.userBubble == true && stretch > 0f) {
                                val end = corner(4.dp)
                                Path().apply {
                                    addRoundRect(RoundRect(
                                        rect = bounds,
                                        topLeft = if (rtl) end else radius,
                                        topRight = if (rtl) radius else end,
                                        bottomRight = radius,
                                        bottomLeft = radius,
                                    ))
                                }
                            } else null
                            fun paint(color: Color, style: DrawStyle) {
                                val tint = color.copy(alpha = color.alpha * alpha)
                                if (path != null) drawPath(path, tint, style = style)
                                else drawRoundRect(tint, bounds.topLeft, bounds.size, radius, style = style)
                            }
                            fun paintSlot() {
                                paint(ink.fill, Fill)
                                ink.edge?.let { paint(it, Stroke(1.dp.toPx())) }
                            }
                            if (slot.exitBounds != null) {
                                clipRect(top = sources.viewport.top, bottom = sources.viewport.bottom) { paintSlot() }
                            } else paintSlot()
                            if (stillDrawingSource && bounds.overlaps(canvasBounds)) paintedSource = true
                        }
                    }
                    drawContent()
                    if (paintedSource) handoff.drewSources(sources, pulse)
                },
            content = {
                // Test-only bounds for the actual draw slots. The canvas has no accessibility children.
                if (!emptyExit) {
                    for (slot in drawSlots) key(slot.id) {
                        Box(Modifier.testTag("chat-history-slot:${slot.id}")) {
                            val slotTag = if (slots == null) "chat-history-skeleton-bubble"
                                else slot.target?.let { "chat-history-placeholder:${it.key}" }
                            if (slotTag != null) Spacer(Modifier.matchParentSize().testTag(slotTag))
                        }
                    }
                    if (slots == null) Spacer(Modifier.testTag("chat-history-skeleton-bubbles"))
                }
            },
        ) { measurables, _ ->
            val progress = handoff.morph.value
            val clip = Rect(0f, 0f, windowSize.width.toFloat(), windowSize.height.toFloat())
            val positions = if (emptyExit) emptyList() else buildList {
                drawSlots.forEach {
                    val visible = if (it.exitBounds == null) clip else
                        Rect(clip.left, sources.viewport.top, clip.right, sources.viewport.bottom).intersect(clip)
                    add(it.bounds(progress).intersect(visible))
                }
                if (slots == null) add(sources.viewport.intersect(clip))
            }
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

private fun emptySlotProgress(progress: Float, index: Int, lastIndex: Int): Float {
    val stagger = 0.18f
    val delay = stagger * index / lastIndex.coerceAtLeast(1)
    val local = ((progress - delay) / (1f - stagger)).coerceIn(0f, 1f)
    return local * local * (3f - 2f * local)
}

private fun Density.sourceGeometry(
    window: IntSize,
    padding: PaddingValues,
    maxContentWidth: Dp?,
    rtl: Boolean,
): HistorySources {
    val width = minOf(window.width.toFloat(), maxContentWidth?.toPx() ?: window.width.toFloat())
    val horizontalMargin = 20.dp.toPx().coerceAtMost(width / 2f)
    val top = padding.calculateTopPadding().toPx().coerceIn(0f, window.height.toFloat())
    val bottom = (window.height - padding.calculateBottomPadding().toPx() - 12.dp.toPx()).coerceAtLeast(top)
    val viewport = Rect(
        left = (window.width - width) / 2f + horizontalMargin,
        top = top,
        right = (window.width + width) / 2f - horizontalMargin,
        bottom = bottom,
    )
    if (viewport.isEmpty) return HistorySources(viewport, emptyList())
    val gap = 12.dp.toPx()
    val count = ((viewport.height + gap) / 78.dp.toPx()).roundToInt().coerceIn(1, 16)
    val rowWeights = listOf(82f, 44f, 102f, 32f, 60f, 70f)
    val widthFractions = listOf(0.69f, 0.85f, 0.53f, 0.62f, 0.39f, 0.90f)
    val weights = List(count) { rowWeights[it % rowWeights.size] }
    val unitHeight = (viewport.height - gap * (count - 1)) / weights.sum()
    var y = viewport.top
    val rects = weights.mapIndexed { index, weight ->
        val height = weight * unitHeight
        val rectWidth = viewport.width * widthFractions[index % widthFractions.size]
        val end = (index % 2 == 0) != rtl
        val left = if (end) viewport.right - rectWidth else viewport.left
        Rect(left, y, left + rectWidth, y + height).also { y += height + gap }
    }
    return HistorySources(viewport, rects)
}

internal fun historyPulse(phase: Float, index: Int): Float =
    0.56f + 0.44f * (1f - cos(phase + index * 0.42f)) / 2f
