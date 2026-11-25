package dev.minios.ocremote.ui.screens.server

import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.clearAndSetSemantics
import com.composables.icons.lucide.CircleAlert
import com.composables.icons.lucide.Ellipsis
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Mic
import com.composables.icons.lucide.MicOff
import com.composables.icons.lucide.Phone
import dev.chrisbanes.haze.HazeState
import dev.minios.ocremote.data.voice.VoiceAudioLevels
import dev.minios.ocremote.ui.components.VoiceActivityDial
import dev.minios.ocremote.ui.components.drawVoiceActivityWaveform
import dev.minios.ocremote.ui.components.rememberActivityPhase
import dev.minios.ocremote.ui.components.voiceActivityPalette
import dev.minios.ocremote.ui.components.voiceVisualLevel
import kotlinx.coroutines.delay

private const val ASSISTANT_PAUSE_HOLD_MS = 500L

/** Circular dial with acrylic only when the caller provides an actual local backdrop. */
@Composable
internal fun VoiceCallOrb(
    phase: VoicePhase,
    muted: Boolean,
    modifier: Modifier = Modifier,
    levels: VoiceAudioLevels = VoiceAudioLevels(),
    working: Boolean = false,
    confirming: Boolean = false,
    standby: Boolean = false,
    backdrop: HazeState? = null,
) {
    var visible by remember { mutableStateOf(false) }
    val currentMode = voiceOrbMode(phase, muted, levels, working, confirming, standby)
    val holdAllowed = phase == VoicePhase.ACTIVE && !standby && !confirming
    var replyHeld by remember(holdAllowed) { mutableStateOf(false) }
    val playing = currentMode == VoiceOrbMode.SPEAKING
    LaunchedEffect(playing, holdAllowed) {
        if (playing) {
            replyHeld = true
        } else if (holdAllowed && replyHeld) {
            delay(ASSISTANT_PAUSE_HOLD_MS)
            replyHeld = false
        }
    }
    // Keep the waveform between words while its amplitude still follows actual playout.
    val mode = if (holdAllowed && replyHeld) VoiceOrbMode.SPEAKING else currentMode
    val clock = rememberActivityPhase(visible, durationMillis = 7_200)
    val palette = voiceActivityPalette()
    val ink = animateColorAsState(when (mode) {
        VoiceOrbMode.SPEAKING -> palette.aqua
        VoiceOrbMode.MUTED -> palette.muted
        VoiceOrbMode.STANDBY -> palette.standby
        else -> palette.iris
    }, tween(180), label = "voice orb ink")
    val sweep = animateFloatAsState(when (mode) {
        VoiceOrbMode.SLEEPING -> 34f
        VoiceOrbMode.CONNECTING -> 104f
        VoiceOrbMode.LISTENING -> 86f
        VoiceOrbMode.SPEAKING -> 124f
        VoiceOrbMode.THINKING -> 62f
        VoiceOrbMode.CONFIRMING -> 156f
        // The small sweep is ambient motion, not microphone or playback activity.
        VoiceOrbMode.MUTED -> 24f
        VoiceOrbMode.STANDBY -> 32f
    }, tween(180), label = "voice orb sweep")
    // Live standby still listens for the user to resume; muting is what suppresses mic response.
    val userTarget = if (phase == VoicePhase.ACTIVE && !muted) voiceVisualLevel(levels.user) else 0f
    val user = animateFloatAsState(userTarget, tween(if (userTarget > 0f) 65 else 180), label = "voice orb input")
    val reply = animateFloatAsState(
        if (mode == VoiceOrbMode.SPEAKING) voiceVisualLevel(levels.assistant) else 0f,
        tween(110), label = "voice orb response",
    )

    VoiceActivityDial(
        palette, ink, sweep, clock,
        modifier = modifier.clearAndSetSemantics { }.onGloballyPositioned {
            visible = it.isAttached && !it.boundsInWindow().isEmpty
        },
        input = user,
        backdrop = backdrop,
    ) {
        Crossfade(mode, Modifier.fillMaxSize(0.43f), animationSpec = tween(150), label = "voice orb glyph") { current ->
            if (current == VoiceOrbMode.SPEAKING) {
                Canvas(Modifier.fillMaxSize()) {
                    drawVoiceActivityWaveform(palette, bars = 5, level = reply.value, phase = clock.value)
                }
            } else {
                val glyph = when (current) {
                    VoiceOrbMode.CONNECTING -> Lucide.Phone
                    VoiceOrbMode.THINKING -> Lucide.Ellipsis
                    VoiceOrbMode.CONFIRMING -> Lucide.CircleAlert
                    VoiceOrbMode.MUTED -> Lucide.MicOff
                    else -> Lucide.Mic
                }
                Icon(glyph, contentDescription = null, modifier = Modifier.fillMaxSize(), tint = ink.value)
            }
        }
    }
}
