package dev.minios.ocremote.ui.screens.server

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.R
import dev.minios.ocremote.data.voice.VoiceCallSnapshot

/**
 * Small Wisp-style call affordance over any OC Remote screen (not a system window).
 *
 * Unlike the legacy Voice route, this is not a new session owner, assistant or audio endpoint.
 * Opening it only reattaches the still-active foreground call; all work retains its own target.
 */
@Composable
internal fun VoiceInAppOverlay(
    snapshot: VoiceCallSnapshot?,
    owners: VoiceSessionOwners,
    onOpen: (VoiceCallSnapshot) -> Unit,
) {
    val call = snapshot ?: return
    val presentation = owners.presentation(call) ?: return
    val state by presentation.state.collectAsState()
    if (state.phase !in setOf(VoicePhase.CONNECTING, VoicePhase.ACTIVE, VoicePhase.STOPPING)) return
    val label = stringResource(R.string.voice_control)
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomEnd) {
        Box(
            Modifier.padding(end = 14.dp, bottom = 112.dp)
                .size(88.dp)
                .clip(CircleShape)
                .clickable(role = Role.Button, onClickLabel = label) { onOpen(call) }
                .semantics { contentDescription = label }
                .testTag("voiceInAppOverlay"),
        ) {
            VoiceCallOrb(
                phase = state.phase,
                muted = state.muted,
                modifier = Modifier.fillMaxSize(),
                levels = presentation.audioLevels,
                working = state.assistantWorking || state.textSending,
            )
        }
    }
}
