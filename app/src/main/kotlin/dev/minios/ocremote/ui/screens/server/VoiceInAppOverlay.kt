package dev.minios.ocremote.ui.screens.server

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntOffset
import dev.minios.ocremote.R
import dev.minios.ocremote.data.voice.VoiceCallSnapshot
import kotlin.math.roundToInt

/** The retained call's age, independent of the screen currently showing it. */
internal fun voiceCallElapsedSeconds(call: VoiceCallSnapshot, nowMonotonicMs: Long): Long =
    if (call.startedMonotonicMs <= 0L) 0L
    else ((nowMonotonicMs - call.startedMonotonicMs).coerceAtLeast(0L) / 1000L)

/** A movable entry point into the retained call's modal controls. It never owns media. */
@Composable
internal fun VoiceInAppOverlay(
    snapshot: VoiceCallSnapshot?,
    owners: VoiceSessionOwners,
    onOpen: (VoiceCallSnapshot) -> Unit,
    confirmationPending: Boolean = false,
    onOpenIdle: (VoiceIdleInAppPresentation) -> Unit = {},
) {
    val idle by owners.idlePresentation.collectAsState()
    if (snapshot != null) {
        val presentation = owners.presentation(snapshot) ?: return
        val state by presentation.state.collectAsState()
        if (state.phase !in setOf(VoicePhase.CONNECTING, VoicePhase.ACTIVE, VoicePhase.STOPPING)) return
        remember(presentation.orbPlacement, snapshot.ownerCallId) { presentation.orbPlacement.bind(snapshot.ownerCallId) }
        VoiceFloatingOrb(state, presentation.orbPlacement, presentation.audioLevels,
            onOpenControls = { onOpen(snapshot) }, confirmationPending = confirmationPending)
    } else {
        val retained = idle?.takeIf(owners::isCurrent) ?: return
        val presentation = retained.presentation
        val state by presentation.state.collectAsState()
        // Retaining the assistant's UI never creates a call, notification or microphone lease.
        VoiceFloatingOrb(state, presentation.orbPlacement, presentation.audioLevels,
            onOpenControls = { if (owners.isCurrent(retained)) onOpenIdle(retained) })
    }
}

/**
 * Two-dimensional presentation drag in stable parent coordinates. Only a press inside the
 * circle is claimed, so scrolling and controls underneath remain accessible everywhere else.
 */
@Composable
internal fun VoiceFloatingOrb(
    state: VoiceUiState,
    placement: VoiceOrbPlacement,
    audioLevels: kotlinx.coroutines.flow.StateFlow<dev.minios.ocremote.data.voice.VoiceAudioLevels>?,
    onOpenControls: () -> Unit,
    confirmationPending: Boolean = false,
) {
    val density = LocalDensity.current
    val label = stringResource(R.string.voice_control)
    val openControls by rememberUpdatedState(onOpenControls)
    var surfaceCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var orbCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding().imePadding()
        .padding(start = 14.dp, end = 14.dp, top = 56.dp, bottom = 112.dp)
        .testTag("voiceFloatingOrbSurface").onGloballyPositioned { surfaceCoordinates = it }) {
        val side = minOf(88.dp, maxWidth, maxHeight).coerceAtLeast(0.dp)
        if (side < 24.dp) return@BoxWithConstraints
        val sidePx = with(density) { side.toPx() }
        val widthPx = with(density) { maxWidth.toPx() }
        val heightPx = with(density) { maxHeight.toPx() }
        val bounds = VoiceOrbDragBounds.inside(widthPx, heightPx, sidePx)
        val center = placement.center(bounds, Offset(widthPx - sidePx / 2f, heightPx - sidePx / 2f))
        val currentBounds by rememberUpdatedState(bounds)
        Box(Modifier.offset {
            IntOffset((center.x - sidePx / 2f).roundToInt(), (center.y - sidePx / 2f).roundToInt())
        }.size(side).clip(CircleShape).onGloballyPositioned { orbCoordinates = it }
            .pointerInput(placement) {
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
                    if (released && !dragging) openControls()
                }
            }.testTag("voiceInAppOverlay").semantics {
                role = Role.Button
                contentDescription = label
                onClick(label = label) { openControls(); true }
            }) {
            VoiceCallOrb(state.phase, state.muted, Modifier.fillMaxSize(),
                audioLevels, state.assistantWorking || state.textSending,
                confirming = confirmationPending ||
                    state.pendingPermissions.isNotEmpty() || state.pendingQuestions.isNotEmpty(),
                standby = state.liveStandby)
        }

    }
}
