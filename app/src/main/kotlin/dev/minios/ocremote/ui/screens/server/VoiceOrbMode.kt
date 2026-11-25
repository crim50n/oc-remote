package dev.minios.ocremote.ui.screens.server

import androidx.annotation.StringRes
import dev.minios.ocremote.R
import dev.minios.ocremote.data.voice.VoiceAudioLevels

/** Visual and accessibility status only; none of these states drive the call. */
internal enum class VoiceOrbMode(@StringRes val label: Int) {
    SLEEPING(R.string.voice_ready_session),
    CONNECTING(R.string.voice_connecting),
    LISTENING(R.string.voice_listening_short),
    SPEAKING(R.string.voice_speaking_short),
    THINKING(R.string.chat_thinking),
    CONFIRMING(R.string.subagent_status_waiting),
    MUTED(R.string.voice_muted),
    STANDBY(R.string.voice_standby_short),
}

@StringRes
internal fun VoiceOrbMode.statusLabel(phase: VoicePhase): Int = when (phase) {
    VoicePhase.LOADING -> R.string.voice_loading
    VoicePhase.STOPPING -> R.string.voice_stopping
    else -> label
}

internal fun voiceOrbMode(
    phase: VoicePhase,
    muted: Boolean,
    audio: VoiceAudioLevels,
    working: Boolean,
    awaitingConfirmation: Boolean = false,
    standby: Boolean = false,
): VoiceOrbMode = when {
    phase == VoicePhase.LOADING || phase == VoicePhase.CONNECTING -> VoiceOrbMode.CONNECTING
    phase != VoicePhase.ACTIVE -> VoiceOrbMode.SLEEPING
    awaitingConfirmation -> VoiceOrbMode.CONFIRMING
    !standby && audio.assistant.isFinite() && audio.assistant > 0.025f -> VoiceOrbMode.SPEAKING
    muted -> VoiceOrbMode.MUTED
    standby -> VoiceOrbMode.STANDBY
    working -> VoiceOrbMode.THINKING
    else -> VoiceOrbMode.LISTENING
}
