package dev.minios.ocremote.ui.screens.chat

import android.animation.ValueAnimator
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt

/** One presentation-only handoff per cold chat; the actual LazyColumn remains in charge of layout and scroll. */
@Composable
internal fun rememberChatHistoryHandoff(
    workspaceKey: String,
    showGeneric: Boolean,
    hasMessages: Boolean,
    historyLoaded: Boolean,
    canReveal: Boolean,
    abandon: Boolean,
    anchorReady: Boolean,
    listState: LazyListState,
): ChatHistoryHandoff? {
    var historyPresented by rememberSaveable(workspaceKey) { mutableStateOf(false) }
    val handoff = remember(workspaceKey) { ChatHistoryHandoff() }
    val durationScale = rememberCoroutineScope().coroutineContext[MotionDurationScale]
    val motionEnabled = historyMotionEnabled(durationScale)
    val latestAnchorReady by rememberUpdatedState(anchorReady)
    val latestHistoryLoaded by rememberUpdatedState(historyLoaded)
    val active = handoff.armed && hasMessages && canReveal && motionEnabled

    SideEffect {
        if (abandon || !motionEnabled) handoff.finish()
        else if (showGeneric && !historyPresented) handoff.armed = true
        if (hasMessages || historyLoaded) historyPresented = true
    }

    LaunchedEffect(handoff, active) {
        if (!active) return@LaunchedEffect
        try {
            // Let the existing bottom/restore effects position the list. Do not hold the
            // chat hostage to a saved anchor that requires another network page.
            var measured = emptyList<Pair<String, Rect>>()
            for (frame in 0 until 4) {
                withFrameNanos { }
                measured = handoff.visibleMessages(listState)
                if (latestHistoryLoaded && latestAnchorReady && measured.isNotEmpty()) break
            }
            // An SSE message or optimistic row can arrive while REST is still outstanding.
            // It is not a completed cold history load and must not start a morph.
            if (!latestHistoryLoaded || measured.isEmpty() || !historyMotionEnabled(durationScale)) {
                return@LaunchedEffect
            }
            handoff.startMorph(measured)
            handoff.morph.animateTo(1f, tween(380, easing = FastOutSlowInEasing))
            // Commit at least one measured, still-redacted frame before showing any content.
            withFrameNanos { }
            handoff.reveal.animateTo(1f, tween(300, easing = LinearEasing))
        } finally {
            handoff.finish()
        }
    }

    return handoff.takeIf { active || showGeneric && !historyPresented && motionEnabled }
}

private fun historyMotionEnabled(scale: MotionDurationScale?): Boolean =
    scale?.let { it.scaleFactor > 0f } ?: ValueAnimator.areAnimatorsEnabled()

internal class ChatHistoryHandoff {
    var armed by mutableStateOf(false)
    val morph = Animatable(0f)
    val reveal = Animatable(0f)
    private val generic = mutableMapOf<Int, Rect>()
    private val messages = mutableStateMapOf<String, Rect>()
    var phase: State<Float>? = null
    internal var shapes by mutableStateOf<List<HistoryPlaceholder>?>(null)
        private set
    var viewport by mutableStateOf(Rect.Zero)

    fun recordGeneric(index: Int, bounds: Rect) {
        generic[index] = bounds
    }

    fun trimGeneric(count: Int) {
        generic.keys.removeAll { it >= count }
    }

    fun recordMessage(key: String, bounds: Rect) {
        messages[key] = bounds
    }

    fun measuredBounds(key: String): Rect? = messages[key]?.intersect(viewport)
        ?.takeIf { it.width > 0f && it.height > 0f }

    fun visibleMessages(listState: LazyListState): List<Pair<String, Rect>> =
        listState.layoutInfo.visibleItemsInfo.mapNotNull { item ->
            val key = (item.key as? String)?.takeIf { item.size > 0 } ?: return@mapNotNull null
            measuredBounds(key)?.let { key to it }
        }

    fun startMorph(measured: List<Pair<String, Rect>>) {
        val pulse = phase?.value ?: 0f
        val sources = generic.entries.sortedBy { it.key }.filter { it.value.width > 0 && it.value.height > 0 }
        val available = sources.toMutableList()
        shapes = buildList {
            measured.forEach { (key, target) ->
                val source = available.minByOrNull { abs(it.value.center.y - target.center.y) }
                if (source != null) available.remove(source)
                add(HistoryPlaceholder(
                    key = key,
                    from = source?.value ?: target,
                    to = target,
                    fromAlpha = source?.let { pulseAlpha(pulse + it.key * 0.42f) } ?: 0f,
                ))
            }
            available.forEach { source ->
                add(HistoryPlaceholder(null, source.value, source.value, pulseAlpha(pulse + source.key * 0.42f)))
            }
        }
    }

    fun finish() {
        armed = false
        shapes = null
        generic.clear()
        messages.clear()
        phase = null
    }
}

internal data class HistoryPlaceholder(
    val key: String?,
    val from: Rect,
    val to: Rect,
    val fromAlpha: Float,
)

private fun pulseAlpha(phase: Float): Float = 0.56f + 0.44f * (1f - cos(phase)) / 2f

internal fun LazyListScope.historyItem(
    handoff: ChatHistoryHandoff?,
    key: String,
    content: @Composable LazyItemScope.() -> Unit,
) {
    item(key) { ChatHistoryItem(handoff) { content() } }
}

internal fun LazyListScope.historyMessages(
    messages: List<ChatTurn>,
    handoff: ChatHistoryHandoff?,
    content: @Composable LazyItemScope.(ChatTurn) -> Unit,
) {
    items(messages, key = { it.key }) { turn ->
        ChatHistoryItem(handoff, turn.key) { content(turn) }
    }
}

/**
 * Measure production content once, in its original lazy item. Until reveal, don't place
 * its children: unlike a transparent overlay, this leaves no hidden input/focus targets.
 */
@Composable
private fun ChatHistoryItem(
    handoff: ChatHistoryHandoff?,
    messageKey: String? = null,
    content: @Composable () -> Unit,
) {
    var modifier: Modifier = Modifier
    if (messageKey != null) {
        modifier = modifier.testTag("chat-history-message:$messageKey")
        if (handoff != null) modifier = modifier.onGloballyPositioned {
            handoff.recordMessage(messageKey, it.boundsInRoot())
        }
    }
    // The wrapper itself is always placed so its geometry is available. Only its
    // production children remain unplaced (and non-interactive) during the morph.
    Layout(modifier = modifier, content = content) { measurables, constraints ->
        val children = measurables.map { it.measure(constraints) }
        val width = children.maxOfOrNull { it.width } ?: constraints.minWidth
        val height = children.maxOfOrNull { it.height } ?: constraints.minHeight
        layout(width, height) {
            if (handoff == null) {
                children.forEach { it.place(0, 0) }
            } else if (handoff.reveal.value > 0f) {
                children.forEach { it.placeWithLayer(0, 0) { alpha = handoff.reveal.value } }
            }
        }
    }
}

@Composable
internal fun ChatHistoryMorph(
    handoff: ChatHistoryHandoff,
    modifier: Modifier = Modifier,
) {
    val shapes = handoff.shapes ?: return
    val color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.16f)
    Layout(
        modifier = modifier.clipToBounds().testTag("chat-history-measured"),
        content = {
            for (shape in shapes) {
                val tag = shape.key?.let { Modifier.testTag("chat-history-placeholder:$it") } ?: Modifier
                Spacer(
                    tag.graphicsLayer {
                        val fraction = handoff.morph.value
                        val targetAlpha = if (shape.key != null) 1f else 0f
                        alpha = blend(shape.fromAlpha, targetAlpha, fraction) * (1f - handoff.reveal.value)
                    }.drawBehind {
                        val radius = blend(14.dp.toPx(), 12.dp.toPx(), handoff.morph.value)
                            .coerceAtMost(minOf(size.width, size.height) / 2f)
                        drawRoundRect(color, cornerRadius = CornerRadius(radius))
                    },
                )
            }
        },
    ) { measurables, constraints ->
        val fraction = handoff.morph.value
        val viewport = handoff.viewport
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val rects = shapes.map { shape ->
            val target = shape.key?.let(handoff::measuredBounds) ?: shape.to
            val box = Rect(
                blend(shape.from.left, target.left, fraction),
                blend(shape.from.top, target.top, fraction),
                blend(shape.from.right, target.right, fraction),
                blend(shape.from.bottom, target.bottom, fraction),
            )
            Rect(
                (box.left - viewport.left).coerceIn(0f, width.toFloat()),
                (box.top - viewport.top).coerceIn(0f, height.toFloat()),
                (box.right - viewport.left).coerceIn(0f, width.toFloat()),
                (box.bottom - viewport.top).coerceIn(0f, height.toFloat()),
            )
        }
        val items = measurables.mapIndexed { index, measurable ->
            val rect = rects[index]
            measurable.measure(Constraints.fixed(
                rect.right.roundToInt() - rect.left.roundToInt(),
                rect.bottom.roundToInt() - rect.top.roundToInt(),
            ))
        }
        layout(width, height) {
            items.forEachIndexed { index, item ->
                item.place(rects[index].left.roundToInt(), rects[index].top.roundToInt())
            }
        }
    }
}

private fun blend(from: Float, to: Float, fraction: Float): Float = from + (to - from) * fraction
