package dev.minios.ocremote.ui.screens.server

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.ChevronDown
import com.composables.icons.lucide.Mic
import com.composables.icons.lucide.MicOff
import com.composables.icons.lucide.PhoneOff
import dev.minios.ocremote.R
import dev.minios.ocremote.data.voice.VoiceCallSnapshot
import kotlinx.coroutines.delay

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

    var expanded by remember(call.id) { mutableStateOf(false) }
    BackHandler(enabled = expanded) { expanded = false }

    val callLabel = stringResource(R.string.voice_control)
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
            Box(
                Modifier.align(Alignment.BottomEnd)
                    .padding(end = 14.dp, bottom = 112.dp)
                    .size(88.dp).clip(CircleShape)
                    .clickable(role = Role.Button, onClickLabel = callLabel) { expanded = true }
                    .semantics { contentDescription = callLabel }
                    .testTag("voiceInAppOverlay"),
            ) {
                VoiceCallOrb(state.phase, state.muted, Modifier.fillMaxSize(),
                    presentation.audioLevels, state.assistantWorking || state.textSending,
                    confirming = confirmationPending ||
                        state.pendingPermissions.isNotEmpty() || state.pendingQuestions.isNotEmpty())
            }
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
