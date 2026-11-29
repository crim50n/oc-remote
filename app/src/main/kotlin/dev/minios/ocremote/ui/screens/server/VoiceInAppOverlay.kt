package dev.minios.ocremote.ui.screens.server

import android.os.Build
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.haze
import dev.minios.ocremote.R
import dev.minios.ocremote.data.voice.VoiceAudioLevels
import dev.minios.ocremote.data.voice.VoiceCallSnapshot
import dev.minios.ocremote.ui.components.chatPanelSupportsBlur
import dev.minios.ocremote.ui.components.isAmoledTheme
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.roundToInt

/** The retained call's age, independent of the screen currently showing it. */
internal fun voiceCallElapsedSeconds(call: VoiceCallSnapshot, nowMonotonicMs: Long): Long =
    if (call.startedMonotonicMs <= 0L) 0L
    else ((nowMonotonicMs - call.startedMonotonicMs).coerceAtLeast(0L) / 1000L)

/** A movable entry point into the retained call's modal controls. It never owns media. */
@Composable
internal fun VoiceInAppOverlay(
    snapshot: VoiceCallSnapshot?,
    owners: VoiceSessionOwners?,
    onOpen: (VoiceCallSnapshot, VoiceOrbEntrance?) -> Unit,
    confirmationPending: Boolean = false,
    onOpenIdle: (VoiceIdleInAppPresentation, VoiceOrbEntrance?) -> Unit = { _, _ -> },
    enabled: Boolean = true,
    retainSource: Boolean = false,
    returning: VoiceOrbReturn? = null,
    backdropContent: (@Composable () -> Unit)? = null,
) {
    val showOrb = enabled || retainSource || returning != null
    val retained = if (showOrb && snapshot == null && owners != null) {
        owners.idlePresentation.collectAsState().value?.takeIf(owners::isCurrent)
    } else null
    val presentation = when {
        !showOrb -> null
        snapshot != null -> owners?.presentation(snapshot)
        else -> retained?.presentation
    }
    val state = presentation?.state?.collectAsState()
    // Only phase changes affecting visibility need to reach the larger backdrop subtree.
    val visible = state != null && (snapshot == null || remember(state) {
        derivedStateOf {
            when (state.value.phase) {
                VoicePhase.CONNECTING, VoicePhase.ACTIVE, VoicePhase.STOPPING -> true
                else -> false
            }
        }
    }.value)

    // Read the orb's actual inset-adjusted constraints rather than estimating the
    // viewport from screen dimensions (which can be wrong with an IME or split screen).
    var fits by remember(visible) { mutableStateOf(false) }
    VoiceOrbBackdrop(visible && fits, backdropContent) { backdrop ->
        if (!visible || presentation == null || state == null) return@VoiceOrbBackdrop
        if (snapshot != null) {
            SideEffect {
                presentation.orbPlacement.bind(snapshot.ownerCallId)
            }
        }
        val returnToOrb = returning?.takeIf { it.placement === presentation.orbPlacement }
        // Retaining the assistant's UI never creates a call, notification or microphone lease.
        VoiceFloatingOrb(
            state.value, presentation.orbPlacement, presentation.audioLevels,
            onOpenControls = { entrance ->
                if (snapshot != null) onOpen(snapshot, entrance)
                else if (retained != null && owners?.isCurrent(retained) == true) onOpenIdle(retained, entrance)
            },
            confirmationPending = snapshot != null && confirmationPending,
            backdrop = backdrop,
            onFitsChanged = { fits = it },
            interactive = enabled,
            returning = returnToOrb,
            paint = enabled || retainSource || returnToOrb?.showDestination == true,
        )
    }
}

/** Record only the same-window content behind the orb, never the orb or dialogs above it. */
@Composable
internal fun VoiceOrbBackdrop(
    visible: Boolean,
    content: (@Composable () -> Unit)?,
    overlay: @Composable (HazeState?) -> Unit,
) {
    val backdrop = if (visible && content != null && !isAmoledTheme() && chatPanelSupportsBlur(Build.VERSION.SDK_INT)) {
        remember { HazeState() }
    } else null
    if (content != null) {
        Box(Modifier.fillMaxSize().then(if (backdrop != null) Modifier.haze(backdrop) else Modifier)) {
            content()
        }
    }
    overlay(backdrop)
}

/**
 * Two-dimensional presentation drag in stable parent coordinates. Only a press inside the
 * circle is claimed, so scrolling and controls underneath remain accessible everywhere else.
 */
@Composable
internal fun VoiceFloatingOrb(
    state: VoiceUiState,
    placement: VoiceOrbPlacement,
    audioLevels: StateFlow<VoiceAudioLevels>?,
    onOpenControls: (VoiceOrbEntrance?) -> Unit,
    confirmationPending: Boolean = false,
    backdrop: HazeState? = null,
    onFitsChanged: ((Boolean) -> Unit)? = null,
    interactive: Boolean = true,
    returning: VoiceOrbReturn? = null,
    paint: Boolean = true,
) {
    val density = LocalDensity.current
    val view = LocalView.current
    val label = stringResource(R.string.voice_control)
    val levels = audioLevels?.collectAsState()?.value ?: VoiceAudioLevels()
    val working = state.assistantWorking || state.textSending
    val confirming = confirmationPending || state.pendingPermissions.isNotEmpty() || state.pendingQuestions.isNotEmpty()
    val mode = voiceOrbMode(state.phase, state.muted, levels, working, confirming, state.liveStandby)
    val status = stringResource(mode.statusLabel(state.phase))
    val openControls by rememberUpdatedState(onOpenControls)
    val entranceSnapshot = remember { VoiceOrbEntranceSnapshot() }
    var surfaceCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var orbCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    fun sample(): VoiceOrbEntrance? {
        // The node can be dragged, resized or moved with its native window between frames.
        // Read its current screen position and radius on activation or during a return.
        val bounds = orbCoordinates?.voiceBoundsOnScreen()
        val display = view.display?.displayId
        return if (bounds != null && display != null) entranceSnapshot.read?.invoke(bounds, display) else null
    }
    fun activate() = openControls(sample())
    val destinationCommit = remember(view, returning) {
        returning?.let { request -> VoiceFrameCommit(view) { request.destinationCommitted = true } }
    }
    DisposableEffect(returning, destinationCommit) {
        val reader = ::sample
        returning?.sampleDestination = reader
        onDispose {
            if (returning != null && returning.sampleDestination === reader) returning.sampleDestination = null
            destinationCommit?.dispose()
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding().imePadding()
        .padding(start = 14.dp, end = 14.dp, top = 56.dp, bottom = 112.dp)
        .testTag("voiceFloatingOrbSurface").onGloballyPositioned { surfaceCoordinates = it }) {
        val side = minOf(88.dp, maxWidth, maxHeight).coerceAtLeast(0.dp)
        val fits = side >= 24.dp
        if (onFitsChanged != null) SideEffect { onFitsChanged(fits) }
        if (!fits) return@BoxWithConstraints
        val sidePx = with(density) { side.toPx() }
        val widthPx = with(density) { maxWidth.toPx() }
        val heightPx = with(density) { maxHeight.toPx() }
        val bounds = VoiceOrbDragBounds.inside(widthPx, heightPx, sidePx)
        val center = placement.center(bounds, Offset(widthPx - sidePx / 2f, heightPx - sidePx / 2f))
        val currentBounds by rememberUpdatedState(bounds)
        val interaction = if (!interactive) Modifier else Modifier.pointerInput(placement) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                val orb = orbCoordinates?.takeIf { it.isAttached } ?: return@awaitEachGesture
                val surface = surfaceCoordinates?.takeIf { it.isAttached } ?: return@awaitEachGesture
                val radius = orb.size.width / 2f
                val grab = down.position - Offset(radius, radius)
                if (grab.getDistance() > radius) return@awaitEachGesture
                val first = surface.localPositionOf(orb, down.position)
                down.consume()
                var dragging = false
                var released = false
                do {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    val currentOrb = orbCoordinates?.takeIf { it.isAttached } ?: break
                    val currentSurface = surfaceCoordinates?.takeIf { it.isAttached } ?: break
                    // The node moves during the gesture; local deltas would otherwise
                    // alternate between following and undoing the previous displacement.
                    val point = currentSurface.localPositionOf(currentOrb, change.position)
                    if (!dragging && (point - first).getDistance() > viewConfiguration.touchSlop) dragging = true
                    if (dragging) placement.moveTo(point - grab, currentBounds)
                    change.consume()
                    if (!change.pressed) { released = true; break }
                } while (true)
                // A completed drag or cancelled pointer never opens the call panel.
                if (released && !dragging) activate()
            }
        }.testTag("voiceInAppOverlay").semantics {
            role = Role.Button
            contentDescription = label
            stateDescription = status
            onClick(label = label) { activate(); true }
        }
        Box(Modifier.offset {
            IntOffset((center.x - sidePx / 2f).roundToInt(), (center.y - sidePx / 2f).roundToInt())
        }.size(side).clip(CircleShape).onGloballyPositioned { orbCoordinates = it }
            .drawWithContent {
                if (paint) {
                    drawContent()
                    if (returning?.showDestination == true) destinationCommit?.afterDrawing()
                }
            }.then(interaction)) {
            VoiceCallOrb(
                state.phase, state.muted, Modifier.fillMaxSize(), levels, working, confirming, state.liveStandby,
                backdrop = backdrop, entranceSnapshot = entranceSnapshot,
            )
        }

    }
}
