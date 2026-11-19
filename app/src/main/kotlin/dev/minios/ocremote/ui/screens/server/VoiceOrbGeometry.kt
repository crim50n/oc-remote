package dev.minios.ocremote.ui.screens.server

import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

internal const val VOICE_ORB_MAX_RADIUS = 1.14f

private fun boundedVoiceOrbLevel(value: Float): Float = value.takeIf(Float::isFinite)?.coerceIn(0f, 1f) ?: 0f

/** Display gain only: it never changes audio samples, speech detection or the zero-signal baseline. */
internal fun voiceOrbVisualLevel(level: Float): Float = boundedVoiceOrbLevel(level).pow(0.65f)

/** Reserve the complete microphone envelope plus the shader's outward antialiasing, even at 24dp. */
internal fun voiceOrbBaseRadius(side: Float): Float {
    val extent = side.takeIf(Float::isFinite)?.coerceAtLeast(0f) ?: 0f
    return min(extent * 0.43f, ((extent * 0.5f - 1.5f) / VOICE_ORB_MAX_RADIUS).coerceAtLeast(0f))
}

/** User input only scales a true circle. Neither phase, direction nor agent work can deform it. */
internal fun voiceOrbRadius(user: Float): Float = 1f + 0.14f * boundedVoiceOrbLevel(user)

internal fun voiceOrbLightEnergy(agent: Float, work: Float, modeEnergy: Float = 0f): Float =
    (0.22f + 0.38f * boundedVoiceOrbLevel(work) + 0.62f * boundedVoiceOrbLevel(agent) +
        0.16f * boundedVoiceOrbLevel(modeEnergy)).coerceIn(0f, 1f)

/** All harmonics share one continuous periodic clock. Energy changes amplitudes, never phase. */
internal fun voiceOrbPointLight(x: Float, y: Float, phase: Float, agent: Float,
    work: Float, modeEnergy: Float = 0f): Float {
    if (!x.isFinite() || !y.isFinite()) return 0f
    val t = phase.takeIf(Float::isFinite) ?: 0f
    val a = boundedVoiceOrbLevel(agent)
    val w = boundedVoiceOrbLevel(work)
    val energy = voiceOrbLightEnergy(a, w, modeEnergy)
    val curve = 0.25f * sin(x * 3.3f - t) + 0.10f * sin(x * 7.5f + t * 2f) +
        0.11f * w * sin(x * 4.8f + t * 3f) + a * (0.28f * sin(x * 4.4f - t * 6f) + 0.12f * sin(t * 5f))
    val second = -0.30f * sin(x * 2.6f + t) + 0.08f * cos(x * 8f - t * 2f) +
        0.09f * w * cos(x * 4.1f - t * 3f) - a * (0.22f * cos(x * 6.2f + t * 7f) + 0.12f * sin(t * 5f))
    val ribbon = exp(-((y - curve) / (0.10f + 0.11f * energy)).pow(2))
    val echo = exp(-((y - second) / (0.08f + 0.07f * energy)).pow(2))
    val swell = 0.78f + 0.22f * sin(x * 3f + y * 2.5f - t * 2f) +
        0.12f * a * (0.5f + 0.5f * sin(x * 7f - y * 5f - t * 6f))
    return ((ribbon * (0.58f + 0.62f * energy) + echo * (0.18f + 0.44f * energy)) * swell).coerceIn(0f, 1f)
}

/** Speech adds a moving colour highlight; zero playout retains the calm idle palette. */
internal fun voiceOrbTintMix(x: Float, y: Float, phase: Float, agent: Float): Float {
    if (!x.isFinite() || !y.isFinite()) return 0.30f
    val t = phase.takeIf(Float::isFinite) ?: 0f
    return (0.30f + x * 0.20f + 0.22f * boundedVoiceOrbLevel(agent) *
        sin(x * 4f + y * 3f - t * 5f)).coerceIn(0f, 1f)
}

/** Only two placements: centered hero (0) and the floating conversation overlay (1).
 * Pulling down can return to the hero, never dock the sphere below its center. */
internal fun voiceRevealFraction(current: Float, dragY: Float, travel: Float): Float =
    (current.coerceIn(0f, 1f) - dragY / travel.coerceAtLeast(1f)).coerceIn(0f, 1f)

internal fun voiceRevealTarget(progress: Float, velocityY: Float): Float = when {
    velocityY < -500f -> 1f
    velocityY > 500f -> 0f
    progress >= 0.35f -> 1f
    else -> 0f
}
