package dev.minios.ocremote.ui.screens.server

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
