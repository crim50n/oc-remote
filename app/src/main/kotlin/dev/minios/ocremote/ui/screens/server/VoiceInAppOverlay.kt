package dev.minios.ocremote.ui.screens.server

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntOffset
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.ChevronDown
import com.composables.icons.lucide.Mic
import com.composables.icons.lucide.MicOff
import com.composables.icons.lucide.PhoneOff
import dev.minios.ocremote.R
import dev.minios.ocremote.data.voice.VoiceCallSnapshot
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/** The retained call's age, independent of the screen currently showing it. */
internal fun voiceCallElapsedSeconds(call: VoiceCallSnapshot, nowMonotonicMs: Long): Long =
    if (call.startedMonotonicMs <= 0L) 0L
    else ((nowMonotonicMs - call.startedMonotonicMs).coerceAtLeast(0L) / 1000L)

/**
 * Call-owned, bottom-sheet-like UI that stays above ordinary app screens.
 *
 * This is strictly a presentation of the existing foreground-service call. It never owns a
 * microphone, transport, provider, or coding target. Collapsing, switching tabs, muting, and
 * reopening the full voice conversation do not restart the call or rebind admitted tasks.
 */
@Composable
internal fun VoiceInAppOverlay(
    snapshot: VoiceCallSnapshot?,
    owners: VoiceSessionOwners,
    onOpen: (VoiceCallSnapshot) -> Unit,
    currentSessionTitle: String? = null,
    confirmationPending: Boolean = false,
) {
    val call = snapshot ?: return
    val presentation = owners.presentation(call) ?: return
    val state by presentation.state.collectAsState()
    if (state.phase !in setOf(VoicePhase.CONNECTING, VoicePhase.ACTIVE, VoicePhase.STOPPING)) return
    remember(presentation.orbPlacement, call.ownerCallId) { presentation.orbPlacement.bind(call.ownerCallId) }

    var expanded by remember(call.id) { mutableStateOf(false) }
    BackHandler(enabled = expanded) { expanded = false }

    val title = currentSessionTitle?.trim()?.takeIf(String::isNotBlank)
        ?: state.codingTitle?.trim()?.takeIf(String::isNotBlank)
        ?: call.launch?.sessionId ?: stringResource(R.string.voice_scope_global_title)
    val sound by presentation.audioLevels.collectAsState()
    val status = when {
        state.phase == VoicePhase.CONNECTING -> stringResource(R.string.voice_connecting)
        state.phase == VoicePhase.STOPPING -> stringResource(R.string.voice_call_ended)
        confirmationPending || state.pendingPermissions.isNotEmpty() ||
            state.pendingQuestions.isNotEmpty() ->
            stringResource(R.string.voice_review_permissions)
        sound.assistant > 0.07f -> stringResource(R.string.voice_speaking_short)
        state.assistantWorking || state.textSending -> stringResource(R.string.chat_thinking)
        state.muted -> stringResource(R.string.voice_muted)
        else -> stringResource(R.string.voice_listening_short)
    }
    val elapsed by produceState(0L, call.id, call.startedMonotonicMs) {
        while (true) {
            value = voiceCallElapsedSeconds(call, System.nanoTime() / 1_000_000)
            delay(1000)
        }
    }

    Box(Modifier.fillMaxSize()) {
        if (!expanded) {
            VoiceFloatingOrb(
                state = state,
                placement = presentation.orbPlacement,
                audioLevels = presentation.audioLevels,
                confirmationPending = confirmationPending,
                onOpenControls = { expanded = true },
            )
        }
        AnimatedVisibility(
            visible = expanded,
            modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding(),
            enter = slideInVertically(initialOffsetY = { it }) + fadeIn(),
            exit = slideOutVertically(targetOffsetY = { it }) + fadeOut(),
        ) {
            VoiceCompactCallPanel(
                state = state,
                title = title,
                status = status,
                elapsedSeconds = elapsed,
                audioLevels = presentation.audioLevels,
                onMute = { owners.toggleMute(call) },
                onEnd = { owners.end(call) },
                onOpen = { onOpen(call) },
                onCollapse = { expanded = false },
                confirmationPending = confirmationPending,
            )
        }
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
                    state.pendingPermissions.isNotEmpty() || state.pendingQuestions.isNotEmpty())
        }

    }
}

/** Stateless compact surface: Compose regression tests can exercise it without starting media. */
@Composable
internal fun VoiceCompactCallPanel(
    state: VoiceUiState,
    title: String,
    status: String,
    elapsedSeconds: Long,
    audioLevels: kotlinx.coroutines.flow.StateFlow<dev.minios.ocremote.data.voice.VoiceAudioLevels>?,
    onMute: () -> Unit,
    onEnd: () -> Unit,
    onOpen: () -> Unit,
    onCollapse: () -> Unit,
    confirmationPending: Boolean = false,
) {
    val openLabel = stringResource(R.string.voice_open_conversation)
    val muteLabel = stringResource(if (state.muted) R.string.voice_unmute else R.string.voice_mute)
    val endLabel = stringResource(R.string.voice_end)
    Card(
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp)
            .widthIn(max = 460.dp).fillMaxWidth()
            .testTag("voiceCompactCallPanel"),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
        elevation = CardDefaults.cardElevation(defaultElevation = 8.dp),
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.voice_talking_in),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(title, style = MaterialTheme.typography.titleMedium,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.testTag("voiceCompactSessionTitle"))
                }
                IconButton(onClick = onCollapse,
                    modifier = Modifier.testTag("voiceCompactCollapse")) {
                    Icon(Lucide.ChevronDown, stringResource(R.string.voice_hide_controls))
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.size(62.dp).clip(CircleShape)) {
                    VoiceCallOrb(state.phase, state.muted, Modifier.fillMaxSize(),
                        audioLevels, state.assistantWorking || state.textSending,
                        confirming = confirmationPending ||
                        state.pendingPermissions.isNotEmpty() || state.pendingQuestions.isNotEmpty())
                }
                Column(Modifier.weight(1f)) {
                    Text(status, style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("%02d:%02d".format(elapsedSeconds / 60L, elapsedSeconds % 60L),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                IconButton(onClick = onMute,
                    enabled = state.phase == VoicePhase.ACTIVE,
                    modifier = Modifier.testTag("voiceCompactMute")) {
                    Icon(if (state.muted) Lucide.MicOff else Lucide.Mic, muteLabel)
                }
                IconButton(onClick = onEnd,
                    enabled = state.phase != VoicePhase.STOPPING,
                    modifier = Modifier.testTag("voiceCompactEnd")) {
                    Icon(Lucide.PhoneOff, endLabel,
                        tint = MaterialTheme.colorScheme.error)
                }
            }
            TextButton(onClick = onOpen,
                modifier = Modifier.align(Alignment.End)
                    .testTag("voiceCompactOpenConversation")) {
                Text(openLabel)
            }
        }
    }
}
