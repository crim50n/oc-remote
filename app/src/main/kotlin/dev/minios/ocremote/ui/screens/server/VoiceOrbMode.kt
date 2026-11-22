package dev.minios.ocremote.ui.screens.server

import dev.minios.ocremote.data.voice.VoiceAudioLevels

/**
 * Visual-only state machine. It never changes the model, media transport, cancellation,
 * microphone, permissions, or active coding-task identity.
 *
 * Seven modes correspond to perceivable changes of the existing point-field sphere.
 * These mode attributes affect only inner particles; only real user audio may
 * increase the outer circle's size.
 */
internal enum class VoiceOrbMode(
    val energy: Float,
    val tint: Float,
    val activity: Float,
) {
    SLEEPING(0.02f, 0.12f, 0f),
    CONNECTING(0.45f, 0.42f, 0.55f),
    LISTENING(0.18f, 0.18f, 0.08f),
    SPEAKING(0.72f, 0.65f, 0.40f),
    BOTH_SPEAKING(0.96f, 0.90f, 0.50f),
    THINKING(0.55f, 0.35f, 0.80f),
    CONFIRMING(0.80f, 0.80f, 0.45f),
}

internal fun voiceOrbMode(
    phase: VoicePhase,
    muted: Boolean,
    audio: VoiceAudioLevels,
    working: Boolean,
    awaitingConfirmation: Boolean = false,
    standby: Boolean = false,
): VoiceOrbMode = when {
    phase in setOf(VoicePhase.LOADING, VoicePhase.CONNECTING) -> VoiceOrbMode.CONNECTING
    phase != VoicePhase.ACTIVE -> VoiceOrbMode.SLEEPING
    awaitingConfirmation -> VoiceOrbMode.CONFIRMING
    standby -> VoiceOrbMode.SLEEPING
    !muted && audio.user.isFinite() && audio.user > 0.08f &&
        audio.assistant.isFinite() && audio.assistant > 0.08f -> VoiceOrbMode.BOTH_SPEAKING
    audio.assistant.isFinite() && audio.assistant > 0.08f -> VoiceOrbMode.SPEAKING
    working -> VoiceOrbMode.THINKING
    muted -> VoiceOrbMode.SLEEPING
    else -> VoiceOrbMode.LISTENING
}
