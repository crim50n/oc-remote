package dev.minios.ocremote.ui.screens.server

import android.animation.ValueAnimator
import android.graphics.Rect as AndroidRect
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewTreeObserver
import android.view.Window
import android.view.WindowManager.LayoutParams
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.absolutePadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.LocalAbsoluteTonalElevation
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.surfaceColorAtElevation
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.inset
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.invisibleToUser
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import dev.minios.ocremote.ui.components.AppDialogShape
import dev.minios.ocremote.ui.components.VoiceActivityPalette
import dev.minios.ocremote.ui.components.appAmoledBorder
import dev.minios.ocremote.ui.components.appDialogContainerColor
import dev.minios.ocremote.ui.components.appDialogElevation
import dev.minios.ocremote.ui.components.drawVoiceActivityWaveform
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

internal data class VoiceOrbEntrance(
    val boundsOnScreen: Rect,
    val displayId: Int,
    val startColor: Color,
    val endColor: Color,
    val ringColor: Color,
    val ringStart: Float,
    val ringSweep: Float,
    val glyph: VoiceOrbEntranceGlyph,
    val handoff: VoiceOrbHandoff = VoiceOrbHandoff(),
)

internal data class VoiceOrbEntranceGlyph(
    val mode: VoiceOrbMode,
    val sidePx: Float,
    val phase: Float,
    val waveLevel: Float,
    val palette: VoiceActivityPalette,
)

/** Navigation keeps the activity's orb paint through the first committed dialog frame. */
internal class VoiceOrbHandoff {
    var retainingSource by mutableStateOf(true)
        private set

    fun releaseSource() { retainingSource = false }
}

internal class VoiceFrameCommit(private val view: View, onCommit: () -> Unit) {
    private var requested = false
    @Volatile private var disposed = false
    private val release = Runnable { if (!disposed) onCommit() }
    private val commit = Runnable { if (!disposed) view.post(release) }

    fun afterDrawing() {
        if (requested || !view.isAttachedToWindow) return
        requested = true
        if (Build.VERSION.SDK_INT >= 29 && view.isHardwareAccelerated) {
            view.viewTreeObserver.registerFrameCommitCallback(commit)
            // If this traversal has already collected frame callbacks, commit on the next one.
            view.postInvalidateOnAnimation()
        } else {
            view.postOnAnimation(release)
        }
    }

    fun dispose() {
        disposed = true
        view.removeCallbacks(release)
        if (Build.VERSION.SDK_INT >= 29 && view.viewTreeObserver.isAlive) {
            view.viewTreeObserver.unregisterFrameCommitCallback(commit)
        }
    }
}

/** The renderer supplies a reader so a tap samples the dial, not a previous recomposition. */
internal class VoiceOrbEntranceSnapshot {
    var read: ((Rect, Int) -> VoiceOrbEntrance)? = null
}

internal fun LayoutCoordinates.voiceBoundsOnScreen(): Rect? {
    if (!isAttached || size.width <= 0 || size.height <= 0) return null
    val near = localToScreen(Offset.Zero)
    val far = localToScreen(Offset(size.width.toFloat(), size.height.toFloat()))
    if (!near.isSpecified || !far.isSpecified ||
        !near.x.isFinite() || !near.y.isFinite() || !far.x.isFinite() || !far.y.isFinite()) return null
    return Rect(near, far).takeUnless { it.isEmpty }
}

internal data class VoiceEntranceFrame(val bounds: Rect, val corner: Float)

internal fun voiceEntranceFrame(
    sourceOnScreen: Rect,
    stageOnScreen: Offset,
    cardInStage: Rect,
    cardCorner: Float,
    progress: Float,
): VoiceEntranceFrame {
    val source = sourceOnScreen.translate(-stageOnScreen)
    val bounds = lerp(source, cardInStage, progress)
    val sourceCorner = minOf(source.width, source.height) / 2f
    val corner = sourceCorner + (cardCorner - sourceCorner) * progress
    return VoiceEntranceFrame(bounds, corner.coerceAtMost(minOf(bounds.width, bounds.height) / 2f))
}

/** Full native modal input window; a separately measured, bottom-anchored card inside it. */
@Composable
internal fun VoiceModalFrame(
    entrance: VoiceOrbEntrance? = null,
    returning: VoiceOrbReturn? = null,
    onDismissRequest: (() -> Unit)? = null,
    compactOrbOnScreen: () -> Rect? = { null },
    readingTranscript: Boolean = false,
    content: @Composable () -> Unit,
) {
    val view = LocalView.current
    val density = LocalDensity.current
    val theme = MaterialTheme.colorScheme
    val container = appDialogContainerColor()
    val elevation = appDialogElevation()
    val paintedContainer = if (container == theme.surface) {
        theme.surfaceColorAtElevation(LocalAbsoluteTonalElevation.current + elevation)
    } else container
    val modalWindow = rememberVoiceModalWindow(view, paintedContainer, theme.surface)
    val viewport = modalWindow.insets
    val duration = rememberCoroutineScope().coroutineContext[MotionDurationScale]
    val animate = duration?.let { it.scaleFactor > 0f } ?: ValueAnimator.areAnimatorsEnabled()
    val progress = remember(entrance) { Animatable(0f) }
    val retreat = remember(returning) { Animatable(0f) }
    var retreatOrb by remember(returning) { mutableStateOf<VoiceOrbEntrance?>(null) }
    var retreatFrom by remember(returning) { mutableStateOf(1f) }
    var interruptedFrameOnScreen by remember(returning) { mutableStateOf<VoiceEntranceFrame?>(null) }
    var confirmClearBackdrop by remember(returning) { mutableStateOf(false) }
    var clearBackdropCommitted by remember(returning) { mutableStateOf(false) }
    val stagePath = remember { Path() }
    var stage by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var card by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val source = entrance?.takeIf { it.displayId == view.display?.displayId }
    val landing = returning?.landing
    val orb = landing ?: retreatOrb ?: source
    val glyph = orb?.glyph
    val glyphPainter = if (glyph != null && glyph.mode != VoiceOrbMode.SPEAKING) {
        rememberVectorPainter(voiceOrbGlyph(glyph.mode))
    } else null
    val firstPaint = remember(view, entrance) {
        entrance?.let { VoiceFrameCommit(view, it.handoff::releaseSource) }
    }
    val finalPaint = remember(view, returning, landing) {
        returning?.let { request ->
            VoiceFrameCommit(view) {
                clearBackdropCommitted = true
                if (landing != null) request.committedDialogVisual = landing
            }
        }
    }
    DisposableEffect(firstPaint) { onDispose { firstPaint?.dispose() } }
    DisposableEffect(finalPaint) { onDispose { finalPaint?.dispose() } }
    val laidOut = viewport != null && stage != null && card != null
    var ready by remember(entrance) { mutableStateOf(false) }
    val settled by remember(progress, animate, returning) {
        derivedStateOf { returning == null && ready && (!animate || progress.value == 1f) }
    }
    val dismiss by rememberUpdatedState(onDismissRequest)
    val readProgress by rememberUpdatedState<() -> Float>({
        when {
            retreatOrb != null -> voiceReturnCardFraction(retreatFrom, retreat.value)
            animate -> progress.value
            else -> 1f
        }
    })
    val canUseControls by rememberUpdatedState<() -> Boolean>({ settled })
    val cardCorner = with(density) { 20.dp.toPx() }

    fun targetBounds(): Rect? {
        val outer = stage?.takeIf { it.isAttached } ?: return null
        val inner = card?.takeIf { it.isAttached && it.size.width > 0 && it.size.height > 0 } ?: return null
        return Rect(outer.localPositionOf(inner, Offset.Zero), inner.size.toSize())
    }

    fun travelingFrame(target: Rect, fraction: Float): VoiceEntranceFrame? {
        val dial = orb ?: return null
        val origin = stage?.takeIf { it.isAttached }?.localToScreen(Offset.Zero) ?: return null
        if (!origin.isSpecified) return null
        val interrupted = interruptedFrameOnScreen
        if (interrupted != null) {
            // When the orb moved during entry (for example, when an existing IME went
            // away), reverse the painted shell, not a different interpolation endpoint.
            val start = interrupted.bounds.translate(-origin)
            val end = dial.boundsOnScreen.translate(-origin)
            val amount = retreat.value
            val endCorner = minOf(end.width, end.height) / 2f
            return VoiceEntranceFrame(lerp(start, end, amount),
                interrupted.corner + (endCorner - interrupted.corner) * amount)
        }
        return voiceEntranceFrame(dial.boundsOnScreen, origin, target, cardCorner, fraction)
    }

    // The effect owns the exact request. Only the insets need to follow recomposition while
    // the IME closes; a stored local function reference can compare equal to its stale capture.
    val returnViewport by rememberUpdatedState(viewport)
    fun sampleReturnOrb(request: VoiceOrbReturn): VoiceOrbEntrance? {
        val bounds = stage?.voiceBoundsOnScreen() ?: return null
        val insets = returnViewport ?: return null
        val visible = Rect(bounds.left + insets.left, bounds.top + insets.top,
            bounds.right - insets.right, bounds.bottom - insets.bottom)
        val dial = request.sampleDestination?.invoke() ?: return null
        // A legacy dialog can still be shrinking/undocking while the keyboard closes.
        // Do not animate toward a circle the modal window would clip.
        return dial.takeIf { it.displayId == view.display?.displayId && voiceOrbFitsStage(it.boundsOnScreen, visible) }
    }

    val hitTest by rememberUpdatedState<(Offset) -> Boolean>({ point ->
        targetBounds()?.let { (travelingFrame(it, readProgress())?.bounds ?: it).contains(point) } == true
    })
    val retreatStarted = retreatOrb != null
    LaunchedEffect(laidOut, entrance, animate, source, retreatStarted) {
        if (!laidOut || retreatStarted) return@LaunchedEffect
        // Wait for the real native viewport layout after MATCH_PARENT and fit/resize are
        // applied, not the platform dialog's initial centered pre-measure.
        if (!ready) withFrameNanos { }
        if (!animate) progress.snapTo(1f)
        ready = true
        // Keep our first shell at the exact source until the dialog has covered the old orb.
        if (source != null) snapshotFlow { source.handoff.retainingSource }.first { !it }
        if (animate && progress.value < 1f) {
            progress.animateTo(1f, tween(if (source != null) 320 else 140, easing = FastOutSlowInEasing))
        }
    }

    LaunchedEffect(returning, animate, view) {
        val request = returning ?: return@LaunchedEffect
        if (!animate) {
            request.finish()
            return@LaunchedEffect
        }
        // A toolbar/notification open may never have drawn the activity orb. Ask its
        // real overlay to measure, rather than using a cached tap or an estimated anchor.
        val target = withTimeoutOrNull(550L) {
            var result: VoiceOrbEntrance? = null
            while (result == null) {
                withFrameNanos { }
                if (ready && (source != null || progress.value == 1f)) result = sampleReturnOrb(request)
            }
            result
        }
        if (target == null) {
            // There may be no room for a destination orb while a very short window is
            // resizing. Still clear the backdrop on a drawn frame before dismissing.
            retreat.animateTo(1f, tween(140, easing = FastOutSlowInEasing))
            confirmClearBackdrop = true
            withTimeoutOrNull(350L) { snapshotFlow { clearBackdropCommitted }.first { it } }
            request.finish()
            return@LaunchedEffect
        }

        // Back while an orb-open is animating reverses the current visible extent.
        retreatFrom = progress.value
        if (retreatFrom < 1f && source != null) {
            val origin = stage?.localToScreen(Offset.Zero)?.takeIf { it.isSpecified }
            val cardBounds = targetBounds()
            if (origin != null && cardBounds != null) {
                val frame = voiceEntranceFrame(source.boundsOnScreen, origin, cardBounds, cardCorner, retreatFrom)
                interruptedFrameOnScreen = frame.copy(bounds = frame.bounds.translate(origin))
            }
        }
        retreatOrb = target
        retreat.animateTo(1f, tween((280 * retreatFrom).toInt().coerceAtLeast(1), easing = FastOutSlowInEasing)) {
            // Keep following the placed orb if insets or the window change mid-motion.
            sampleReturnOrb(request)?.boundsOnScreen?.let { bounds ->
                retreatOrb?.takeIf { it.boundsOnScreen != bounds }?.let {
                    retreatOrb = it.copy(boundsOnScreen = bounds)
                }
            }
        }
        val landed = sampleReturnOrb(request)
        confirmClearBackdrop = true
        if (landed != null) {
            // Use the complete latest visual, not the old icon/ring copied onto the
            // final bounds. The committed frame must be of this snapshot.
            request.landing = landed
            // Keep the modal's final circle over the activity until that activity has
            // submitted the real orb. If it stopped drawing, do not strand the modal.
            withTimeoutOrNull(350L) {
                snapshotFlow { request.destinationCommitted && request.committedDialogVisual === landed }.first { it }
            }
        } else {
            withTimeoutOrNull(350L) { snapshotFlow { clearBackdropCommitted }.first { it } }
        }
        request.finish()
    }

    Box(
        Modifier.fillMaxSize().testTag("voiceModalViewport")
            .onGloballyPositioned { stage = it }
            .pointerInput(returning) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    if (returning != null) {
                        down.consume()
                        return@awaitEachGesture
                    }
                    val inCard = hitTest(down.position)
                    if (!inCard && dismiss != null) {
                        var isTap = !down.isConsumed
                        down.consume()
                        val slopSquared = viewConfiguration.touchSlop * viewConfiguration.touchSlop
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            val up = change.changedToUp()
                            val point = change.position
                            if (change.isConsumed || event.changes.any { it.id != down.id && it.pressed } ||
                                (point - down.position).getDistanceSquared() > slopSquared ||
                                point.x < 0f || point.y < 0f || point.x >= size.width || point.y >= size.height
                            ) isTap = false
                            change.consume()
                            if (!change.pressed) {
                                if (up && isTap && !hitTest(point)) dismiss?.invoke()
                                break
                            }
                        }
                    } else if (!canUseControls()) {
                        // Do not dispatch controls before the card they belong to is visible.
                        down.consume()
                    }
                }
            }
            .drawWithContent {
                // Match the window's original dim on entry. Draw the retreat and scrim in
                // one window buffer, so dropping native dim cannot flash at the handoff.
                val scrimAlpha = modalWindow.scrimAlpha * (1f - retreat.value)
                if (scrimAlpha > 0f) drawRect(Color.Black, alpha = scrimAlpha)
                if (confirmClearBackdrop && landing == null) finalPaint?.afterDrawing()
                if (!laidOut || !ready) return@drawWithContent
                val fraction = readProgress()
                val target = targetBounds() ?: return@drawWithContent
                val frame = if (fraction < 1f) travelingFrame(target, fraction) else null
                if (frame == null || orb == null) {
                    drawContent()
                } else {
                    val (bounds, radius) = frame
                    val corners = CornerRadius(radius)
                    val roundRect = RoundRect(bounds, corners)
                    drawRoundRect(
                        brush = Brush.linearGradient(
                            listOf(
                                lerp(orb.startColor, paintedContainer, fraction),
                                lerp(orb.endColor, paintedContainer, fraction),
                            ),
                            start = bounds.topLeft, end = bounds.bottomRight,
                        ),
                        topLeft = bounds.topLeft, size = bounds.size, cornerRadius = corners,
                    )
                    // The orb's accent survives the first part of the expansion and yields to
                    // the actual card. Layout and text do not stretch with the growing outline.
                    if (fraction < 0.45f) {
                        val fading = 1f - fraction / 0.45f
                        val ringRadius = minOf(orb.boundsOnScreen.width, orb.boundsOnScreen.height) *
                            (0.77f / 2f)
                        val ringExtent = Offset(ringRadius, ringRadius)
                        drawArc(
                            color = orb.ringColor.copy(alpha = 0.84f * fading),
                            startAngle = orb.ringStart, sweepAngle = orb.ringSweep, useCenter = false,
                            topLeft = bounds.center - ringExtent, size = Size(ringRadius * 2f, ringRadius * 2f),
                            style = Stroke(2.dp.toPx()),
                        )
                    }
                    stagePath.rewind()
                    stagePath.addRoundRect(roundRect)
                    clipPath(stagePath) {
                        this@drawWithContent.drawContent()
                        if (glyph != null) {
                            val origin = stage?.localToScreen(Offset.Zero)
                            val compact = if (retreatOrb != null && retreatFrom >= 0.999f && origin != null && origin.isSpecified)
                                compactOrbOnScreen()?.translate(-origin)?.takeIf { target.contains(it.center) } else null
                            if (compact != null) {
                                // Continue the glyph from its visible place in the real panel as
                                // the controls fade; the last frame uses the floating dial size.
                                val emerge = (1f - fraction) * (1f - fraction)
                                val side = glyph.sidePx + (minOf(compact.width, compact.height) * 0.43f - glyph.sidePx) *
                                    (1f - emerge)
                                val center = lerp(compact.center, bounds.center, emerge)
                                drawVoiceTransitionGlyph(glyph, glyphPainter, orb.ringColor, center, side,
                                    1f - voiceCardAlpha(fraction))
                            } else if (fraction < 0.45f) {
                                drawVoiceTransitionGlyph(glyph, glyphPainter, orb.ringColor, bounds.center, glyph.sidePx,
                                    1f - fraction / 0.45f)
                            }
                        }
                    }
                }
                firstPaint?.afterDrawing()
                if (landing != null && confirmClearBackdrop && orb === landing && fraction == 0f && frame != null) {
                    finalPaint?.afterDrawing()
                }
            },
    ) {
        val area = viewport ?: VoiceModalInsets()
        val padding = with(density) {
            Modifier.absolutePadding(area.left.toDp(), area.top.toDp(), area.right.toDp(), area.bottom.toDp())
        }
        BoxWithConstraints(Modifier.matchParentSize().then(padding), contentAlignment = Alignment.BottomCenter) {
            val panelHeight = if (readingTranscript) (maxHeight - 8.dp).coerceAtLeast(0.dp)
            else maxOf(maxHeight * 0.86f, minOf(224.dp, maxHeight - 8.dp)).coerceIn(0.dp, 720.dp)
            val panelWidth = if (readingTranscript) 800.dp else 560.dp
            Surface(
                Modifier.widthIn(max = panelWidth).fillMaxWidth(if (readingTranscript) 0.98f else 0.94f)
                    .heightIn(max = panelHeight)
                    .testTag("voiceModalPanel").onGloballyPositioned { card = it }
                    // Do not expose controls to accessibility before the same gesture gate
                    // accepts touches. Keep the real layout mounted for measurement and draft.
                    .then(if (settled) Modifier else Modifier.clearAndSetSemantics { invisibleToUser() })
                    .graphicsLayer {
                        val fraction = readProgress()
                        alpha = if (orb == null) fraction else voiceCardAlpha(fraction)
                    },
                shape = AppDialogShape, color = container, tonalElevation = elevation, border = appAmoledBorder(),
            ) { content() }
        }
    }
}

private fun voiceCardAlpha(fraction: Float) = ((fraction - 0.58f) / 0.42f).coerceIn(0f, 1f)

private fun DrawScope.drawVoiceTransitionGlyph(
    glyph: VoiceOrbEntranceGlyph,
    painter: Painter?,
    tint: Color,
    center: Offset,
    side: Float,
    alpha: Float,
) {
    if (side <= 0f || alpha <= 0f) return
    val topLeft = center - Offset(side / 2f, side / 2f)
    if (painter != null) {
        translate(topLeft.x, topLeft.y) {
            with(painter) { draw(Size(side, side), alpha = alpha, colorFilter = ColorFilter.tint(tint)) }
        }
    } else {
        val palette = glyph.palette.copy(iris = glyph.palette.iris.copy(alpha = alpha),
            aqua = glyph.palette.aqua.copy(alpha = alpha))
        inset(topLeft.x, topLeft.y, size.width - topLeft.x - side, size.height - topLeft.y - side) {
            drawVoiceActivityWaveform(palette, bars = 5, level = glyph.waveLevel, phase = glyph.phase)
        }
    }
}

internal data class VoiceModalInsets(val left: Int = 0, val top: Int = 0, val right: Int = 0, val bottom: Int = 0)

/** Both rectangles are physical screen pixels; a legacy root already resized by IME gets no second inset. */
internal fun voiceModalInsets(
    root: IntRect,
    visible: IntRect,
): VoiceModalInsets? {
    val left = maxOf(root.left, visible.left)
    val top = maxOf(root.top, visible.top)
    val right = minOf(root.right, visible.right)
    val bottom = minOf(root.bottom, visible.bottom)
    if (left >= right || top >= bottom) return null
    return VoiceModalInsets(left - root.left, top - root.top, root.right - right, root.bottom - bottom)
}

@Composable
@Suppress("DEPRECATION")
private fun rememberVoiceModalWindow(view: View, navColor: Color, statusColor: Color): VoiceModalWindow {
    val nav by rememberUpdatedState(navColor)
    val status by rememberUpdatedState(statusColor)
    val imeBottom = WindowInsets.ime.getBottom(LocalDensity.current)
    var viewport by remember(view) { mutableStateOf<VoiceModalInsets?>(null) }
    var scrimAlpha by remember(view) { mutableFloatStateOf(0f) }
    var refresh by remember(view) { mutableStateOf<(() -> Unit)?>(null) }
    DisposableEffect(view) {
        val window = generateSequence(view) { it.parent as? View }
            .filterIsInstance<DialogWindowProvider>().firstOrNull()?.window
        if (window != null) {
            val attrs = window.attributes
            if (attrs.flags and LayoutParams.FLAG_DIM_BEHIND != 0) scrimAlpha = attrs.dimAmount.coerceIn(0f, 1f)
            window.setWindowAnimations(0)
            window.setGravity(Gravity.CENTER)
            window.setLayout(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
            window.clearFlags(LayoutParams.FLAG_FULLSCREEN or LayoutParams.FLAG_TRANSLUCENT_NAVIGATION or
                LayoutParams.FLAG_TRANSLUCENT_STATUS or LayoutParams.FLAG_DIM_BEHIND)
            window.addFlags(LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
            window.navigationBarColor = nav.toArgb()
            window.statusBarColor = status.toArgb()
            // Below 30, let the non-floating decor fit the stable bars/keyboard normally. Our
            // visible-frame fallback intersects the already-resized root rather than adding insets.
            if (Build.VERSION.SDK_INT < 30) WindowCompat.setDecorFitsSystemWindows(window, true)
            window.setSoftInputMode(LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }

        val location = IntArray(2)
        val visibleFrame = AndroidRect()
        var lastObservation: VoiceViewportObservation? = null
        fun update() {
            if (!view.isAttachedToWindow || view.width == 0 || view.height == 0) return
            if (window != null) {
                // Reapply after focus on devices that restore platform dialog bar defaults.
                if (window.navigationBarColor != nav.toArgb()) window.navigationBarColor = nav.toArgb()
                if (Build.VERSION.SDK_INT >= 28 && window.navigationBarDividerColor != nav.toArgb()) {
                    window.navigationBarDividerColor = nav.toArgb()
                }
                if (window.statusBarColor != status.toArgb()) window.statusBarColor = status.toArgb()
                if (Build.VERSION.SDK_INT >= 29 && window.isNavigationBarContrastEnforced) {
                    window.isNavigationBarContrastEnforced = false
                }
                val controller = WindowCompat.getInsetsController(window, window.decorView)
                val lightNavigation = nav.luminance() > 0.5f
                val lightStatus = status.luminance() > 0.5f
                if (controller.isAppearanceLightNavigationBars != lightNavigation) {
                    controller.isAppearanceLightNavigationBars = lightNavigation
                }
                if (controller.isAppearanceLightStatusBars != lightStatus) {
                    controller.isAppearanceLightStatusBars = lightStatus
                }
            }
            view.getLocationOnScreen(location)
            view.getWindowVisibleDisplayFrame(visibleFrame)
            val root = IntRect(location[0], location[1], location[0] + view.width, location[1] + view.height)
            val observation = VoiceViewportObservation(
                root = root,
                visible = IntRect(visibleFrame.left, visibleFrame.top, visibleFrame.right, visibleFrame.bottom),
                modernInsets = if (Build.VERSION.SDK_INT >= 30) view.rootWindowInsets else null,
            )
            if (lastObservation != observation) {
                lastObservation = observation
                viewport = voiceModalInsets(root, voiceModalVisibleBounds(window, observation))
            }
        }
        val observer = view.viewTreeObserver
        val layoutListener = ViewTreeObserver.OnGlobalLayoutListener(::update)
        val focusListener = ViewTreeObserver.OnWindowFocusChangeListener { if (it) update() }
        observer.addOnGlobalLayoutListener(layoutListener)
        observer.addOnWindowFocusChangeListener(focusListener)
        refresh = ::update
        update()
        onDispose {
            refresh = null
            // A pre-attach observer can be merged into the original view root's observer.
            val attached = view.viewTreeObserver
            for (registered in setOf(observer, attached)) if (registered.isAlive) {
                registered.removeOnGlobalLayoutListener(layoutListener)
                registered.removeOnWindowFocusChangeListener(focusListener)
            }
        }
    }
    // Use actual layout, focus and IME insets events, not per-frame visible-frame IPC.
    LaunchedEffect(imeBottom, navColor, statusColor, refresh) { refresh?.invoke() }
    return VoiceModalWindow(viewport, scrimAlpha)
}

private data class VoiceModalWindow(val insets: VoiceModalInsets?, val scrimAlpha: Float)

private data class VoiceViewportObservation(
    val root: IntRect,
    val visible: IntRect,
    val modernInsets: android.view.WindowInsets?,
)

private fun voiceModalVisibleBounds(window: Window?, observation: VoiceViewportObservation): IntRect {
    if (Build.VERSION.SDK_INT >= 30 && window != null) {
        val metrics = window.windowManager.currentWindowMetrics
        val types = WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or
            WindowInsetsCompat.Type.ime()
        val native = WindowInsetsCompat.toWindowInsetsCompat(metrics.windowInsets).getInsets(types)
        val root = observation.modernInsets?.let { WindowInsetsCompat.toWindowInsetsCompat(it).getInsets(types) }
        val safe = IntRect(
            metrics.bounds.left + maxOf(native.left, root?.left ?: 0),
            metrics.bounds.top + maxOf(native.top, root?.top ?: 0),
            metrics.bounds.right - maxOf(native.right, root?.right ?: 0),
            metrics.bounds.bottom - maxOf(native.bottom, root?.bottom ?: 0),
        )
        // A few insets dispatches can lag the native resize. Intersect when the actual visible
        // frame is meaningful rather than counting navigation bars and IME height twice.
        val frame = observation.visible
        val overlap = IntRect(maxOf(safe.left, frame.left), maxOf(safe.top, frame.top),
            minOf(safe.right, frame.right), minOf(safe.bottom, frame.bottom))
        return if (overlap.width > 0 && overlap.height > 0) overlap else safe
    }
    // Unlike root stable insets, this API includes the actually visible keyboard on Android 10.
    return observation.visible
}
