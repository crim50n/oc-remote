package dev.minios.ocremote.ui.screens.chat

import android.animation.ValueAnimator
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.invisibleToUser
import androidx.compose.ui.unit.toSize
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlin.math.abs

@Composable
internal fun rememberChatHistoryHandoff(workspaceKey: String): ChatHistoryHandoff =
    remember(workspaceKey) { ChatHistoryHandoff() }

/** Returns whether this frame should draw the noninteractive exit from the last painted source. */
@Composable
internal fun PrepareChatHistoryHandoff(
    handoff: ChatHistoryHandoff,
    showGeneric: Boolean,
    hasMessages: Boolean,
    abandon: Boolean,
    resolvedEmpty: Boolean = false,
): Boolean {
    val scale = rememberCoroutineScope().coroutineContext[MotionDurationScale]
    val motionEnabled = historyMotionEnabled(scale)
    val emptyExit = !abandon && resolvedEmpty && motionEnabled && handoff.armed &&
        handoff.sourceGeometry != null && handoff.frozen == null
    SideEffect {
        when {
            emptyExit -> handoff.markEmptyExit()
            abandon || resolvedEmpty || handoff.exitingEmpty || (!motionEnabled && handoff.armed) ||
                (hasMessages && handoff.sourceGeometry == null) -> handoff.finish()
            motionEnabled && showGeneric && !handoff.armed -> handoff.arm()
        }
    }
    LaunchedEffect(handoff, emptyExit) {
        if (emptyExit) {
            handoff.emptyDissolve.animateTo(1f, tween(288, easing = LinearEasing))
            handoff.finish()
        }
    }
    return emptyExit
}

/**
 * Only lock the presentation once the real list has landed at its initial anchor and its
 * actual bubble placements have settled. Waiting for a page to restore an anchor is not
 * treated as a timeout. This never changes the real list's items, keys or scroll position.
 */
@Composable
internal fun RunChatHistoryHandoff(
    handoff: ChatHistoryHandoff,
    active: Boolean,
    anchorReady: Boolean,
    following: Boolean,
    conversation: ChatUiState,
    historyLoaded: Boolean,
    listState: LazyListState,
    contentPadding: PaddingValues,
) {
    val latestConversation by rememberUpdatedState(conversation)
    val latestReady by rememberUpdatedState(
        historyLoaded && !conversation.isLoading && !conversation.isLoadingOlder && anchorReady,
    )
    val latestFollowing by rememberUpdatedState(following)
    val latestPadding by rememberUpdatedState(contentPadding)
    val scale = rememberCoroutineScope().coroutineContext[MotionDurationScale]
    LaunchedEffect(handoff, active) {
        if (!active) return@LaunchedEffect
        fun read(): HistoryPlacement? = if (latestReady &&
            (!latestFollowing || !listState.canScrollForward) && !listState.isScrollInProgress) {
            handoff.placement(
                listState,
                PaddingValues(top = latestPadding.calculateTopPadding(), bottom = latestPadding.calculateBottomPadding()),
            )
        } else null

        try {
            var settled: HistoryPlacement
            while (true) {
                settled = snapshotFlow { read() }.filterNotNull().first()
                // Check again across committed placements, not a fixed reveal deadline.
                withFrameNanos { }
                if (settled == read()) break
            }
            if (!historyMotionEnabled(scale) || settled.bubbles.isEmpty()) return@LaunchedEffect
            val sources = handoff.sourceGeometry ?: return@LaunchedEffect
            if (sources.rects.isEmpty()) return@LaunchedEffect
            handoff.begin(
                latestConversation,
                settled.padding,
                settleSlots(sources, settled.bubbles, handoff.lastDrawnPulse),
            )
            handoff.morph.animateTo(1f, tween(700, easing = LinearEasing))
            // Give the exact target geometry one frame before making the content apparent.
            withFrameNanos { }
            handoff.reveal.animateTo(1f, tween(260, easing = LinearEasing))
        } finally {
            // Cancellation is not a completed reveal. Explicit abandonment is handled
            // by PrepareChatHistoryHandoff; a re-entered attempt keeps its painted slots.
            if (isActive) handoff.finish()
        }
    }
}

private fun historyMotionEnabled(scale: MotionDurationScale?): Boolean =
    scale?.let { it.scaleFactor > 0f } ?: ValueAnimator.areAnimatorsEnabled()

internal class ChatHistoryHandoff {
    var armed by mutableStateOf(false)
    var morph = Animatable(0f)
        private set
    var reveal = Animatable(0f)
        private set
    var emptyDissolve = Animatable(0f)
        private set
    var exitingEmpty by mutableStateOf(false)
        private set

    fun arm() {
        morph = Animatable(0f)
        reveal = Animatable(0f)
        emptyDissolve = Animatable(0f)
        armed = true
    }

    // Once empty has been presented, late messages must bypass the populated morph.
    fun markEmptyExit() {
        if (armed) exitingEmpty = true
    }

    var sourceGeometry by mutableStateOf<HistorySources?>(null)
        private set
    var lastDrawnPulse = 0f
        private set
    var viewport by mutableStateOf(Rect.Zero)
    private val bubbleBounds = mutableStateMapOf<String, HistoryBubble>()
    var frozen by mutableStateOf<FrozenChatHistory?>(null)
        private set

    fun drewSources(geometry: HistorySources, pulse: Float) {
        lastDrawnPulse = pulse
        if (sourceGeometry == null && geometry.rects.isNotEmpty()) sourceGeometry = geometry
    }

    fun recordBubble(bubble: HistoryBubble) {
        bubbleBounds[bubble.key] = bubble
    }

    fun placement(listState: LazyListState, padding: PaddingValues): HistoryPlacement? {
        if (sourceGeometry == null || viewport.isEmpty) return null
        val layout = listState.layoutInfo
        val visible = layout.visibleItemsInfo
        if (visible.isEmpty()) return null
        val bubbles = buildList {
            for (item in visible) {
                val key = item.key as? String ?: continue
                if (item.size == 0 || !(key.startsWith("u_") || key.startsWith("t_"))) continue
                // A placed, nonempty message must report its real bubble in the same viewport.
                val bubble = bubbleBounds[key] ?: return null
                // LazyList offsets exclude leading content padding. Reject geometry from the
                // previous scroll/layout pass instead of animating to that stale position.
                val placedTop = viewport.top + item.offset - layout.viewportStartOffset
                if (abs(placedTop - bubble.bounds.top) > 1f) return null
                if (bubble.bounds.overlaps(viewport)) {
                    add(bubble.copy(bounds = bubble.bounds.translate(-viewport.topLeft)))
                }
            }
        }
        return HistoryPlacement(
            viewport, listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset, bubbles, padding,
        )
    }

    fun begin(conversation: ChatUiState, padding: PaddingValues, slots: List<HistorySlot>) {
        frozen = FrozenChatHistory(conversation, padding, slots)
    }

    fun finish() {
        armed = false
        exitingEmpty = false
        frozen = null
        sourceGeometry = null
        bubbleBounds.clear()
    }
}

internal data class HistoryPlacement(
    val viewport: Rect,
    val index: Int,
    val offset: Int,
    val bubbles: List<HistoryBubble>,
    val padding: PaddingValues,
)

internal data class FrozenChatHistory(
    val conversation: ChatUiState,
    val padding: PaddingValues,
    val slots: List<HistorySlot>,
)

internal data class HistoryBubble(val key: String, val bounds: Rect, val userBubble: Boolean)

internal data class HistorySources(val viewport: Rect, val rects: List<Rect>)

internal data class HistorySlot(
    val id: Int,
    val source: Rect?,
    val target: HistoryBubble?,
    val sourceAlpha: Float,
    val exitBounds: Rect? = null,
) {
    fun stretch(progress: Float): Float {
        val t = ((progress - 0.17f) / 0.72f).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    fun bounds(progress: Float): Rect {
        val end = target?.bounds ?: exitBounds ?: return checkNotNull(source)
        val start = source ?: return end
        return androidx.compose.ui.geometry.lerp(start, end, stretch(progress))
    }

    fun alpha(progress: Float): Float = when {
        source == null -> ((progress - 0.89f) / 0.11f).coerceIn(0f, 1f)
        target == null -> sourceAlpha
        else -> sourceAlpha + (1f - sourceAlpha) * stretch(progress)
    }
}

/** Grow a consecutive run of painted neighbours. Surplus rows slide out as intact strips. */
internal fun settleSlots(history: HistorySources, bubbles: List<HistoryBubble>, pulse: Float): List<HistorySlot> {
    val sources = history.rects
    val targets = bubbles.sortedBy { it.bounds.top }
    val matched = mutableMapOf<Int, Int>()
    var next = 0
    if (sources.size >= targets.size) {
        // Use visible target centres: a tall message can start or end far outside the frame.
        val centres = targets.map { target ->
            val top = target.bounds.top.coerceIn(history.viewport.top, history.viewport.bottom)
            val bottom = target.bounds.bottom.coerceIn(history.viewport.top, history.viewport.bottom)
            (top + bottom) / 2f
        }
        val start = (0..sources.size - targets.size).minBy { first ->
            centres.indices.sumOf { i ->
                val distance = (sources[first + i].center.y - centres[i]).toDouble()
                distance * distance
            }
        }
        targets.indices.forEach { matched[start + it] = it }
    } else {
        sources.forEachIndexed { index, source ->
            val partner = (next..targets.size - (sources.size - index)).minBy {
                abs(targets[it].bounds.center.y - source.center.y)
            }
            matched[index] = partner
            next = partner + 1
        }
    }
    val first = matched.keys.minOrNull()
    val last = matched.keys.maxOrNull()
    return sources.mapIndexed { index, source ->
        val exit = when {
            first != null && index < first ->
                source.translate(0f, minOf(history.viewport.top, targets.first().bounds.top) - sources[first - 1].bottom)
            last != null && index > last ->
                source.translate(0f, maxOf(history.viewport.bottom, targets.last().bounds.bottom) - sources[last + 1].top)
            else -> null
        }
        HistorySlot(index, source, matched[index]?.let(targets::get), historyPulse(pulse, index), exit)
    } + targets.mapIndexedNotNull { index, target ->
        if (index in matched.values) null else HistorySlot(sources.size + index, null, target, 0f)
    }
}

internal fun LazyListScope.historyItem(
    handoff: ChatHistoryHandoff?,
    key: String,
    content: @Composable LazyItemScope.() -> Unit,
) {
    item(key) { ChatHistoryField(handoff) { content() } }
}

/**
 * Applied immediately around the real bubble (not its LazyColumn row). The boundary is
 * placed to measure the background, while its children are unplaced until dissolve.
 */
@Composable
internal fun ChatHistoryField(
    handoff: ChatHistoryHandoff?,
    messageKey: String? = null,
    userBubble: Boolean = false,
    content: @Composable () -> Unit,
) {
    if (handoff == null && messageKey == null) {
        content()
        return
    }
    val tag = messageKey?.let { Modifier.testTag("chat-history-message:$it") } ?: Modifier
    val gate = if (handoff == null) Modifier else Modifier
        .focusProperties { canFocus = false }
        .clearAndSetSemantics { invisibleToUser() }
    val measurement = if (handoff != null && messageKey != null) Modifier.onGloballyPositioned {
        handoff.recordBubble(HistoryBubble(messageKey, Rect(it.positionInRoot(), it.size.toSize()), userBubble))
    } else Modifier
    Layout(modifier = tag.then(gate).then(measurement), content = content) { measurables, constraints ->
        val children = measurables.map { it.measure(constraints) }
        val width = children.maxOfOrNull { it.width } ?: constraints.minWidth
        val height = children.maxOfOrNull { it.height } ?: constraints.minHeight
        layout(width, height) {
            if (handoff == null) children.forEach { it.place(0, 0) }
            else if (handoff.reveal.value > 0f) children.forEach {
                // A fixed origin all the way through; only opacity changes.
                it.placeWithLayer(0, 0) { alpha = handoff.reveal.value }
            }
        }
    }
}
