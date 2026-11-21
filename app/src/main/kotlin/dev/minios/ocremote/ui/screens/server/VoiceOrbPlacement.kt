package dev.minios.ocremote.ui.screens.server

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset

/** Presentation only. A retained call keeps its placement while its Compose surfaces are absent. */
internal class VoiceOrbPlacement {
    private var callId: String? = null
    var normalized by mutableStateOf<Offset?>(null)
        private set
    val reveal = mutableFloatStateOf(0f)
    val manuallyPlaced = mutableStateOf(false)

    /** An ended call retains its transcript position; only a real next call resets it. */
    fun bind(id: String?) {
        if (id == null || id == callId) return
        callId = id
        normalized = null
        reveal.floatValue = 0f
        manuallyPlaced.value = false
    }

    fun center(bounds: VoiceOrbDragBounds, default: Offset): Offset =
        normalized?.let { bounds.fromFraction(it) } ?: bounds.clamp(default)

    fun moveTo(center: Offset, bounds: VoiceOrbDragBounds) {
        normalized = bounds.toFraction(center)
        manuallyPlaced.value = true
    }

    companion object {
        val Saver = listSaver<VoiceOrbPlacement, Any>(
            save = { listOf(it.callId.orEmpty(), it.normalized?.x ?: -1f, it.normalized?.y ?: -1f,
                it.reveal.floatValue, it.manuallyPlaced.value) },
            restore = { saved ->
                VoiceOrbPlacement().apply {
                    callId = (saved[0] as String).ifEmpty { null }
                    val x = saved[1] as Float
                    val y = saved[2] as Float
                    normalized = if (x in 0f..1f && y in 0f..1f) Offset(x, y) else null
                    reveal.floatValue = (saved[3] as Float).coerceIn(0f, 1f)
                    manuallyPlaced.value = saved[4] as Boolean
                }
            },
        )
    }
}

/** Center-coordinate bounds. Fractions preserve placement across window and keyboard changes. */
internal data class VoiceOrbDragBounds(
    val minX: Float, val maxX: Float, val minY: Float, val maxY: Float,
) {
    fun clamp(point: Offset): Offset = Offset(
        finite(point.x, minX).coerceIn(minX, maxX),
        finite(point.y, minY).coerceIn(minY, maxY),
    )

    fun fromFraction(fraction: Offset): Offset = Offset(
        minX + (maxX - minX) * finite(fraction.x, 0.5f).coerceIn(0f, 1f),
        minY + (maxY - minY) * finite(fraction.y, 0.5f).coerceIn(0f, 1f),
    )

    fun toFraction(point: Offset): Offset {
        val bounded = clamp(point)
        return Offset(
            if (maxX > minX) (bounded.x - minX) / (maxX - minX) else 0.5f,
            if (maxY > minY) (bounded.y - minY) / (maxY - minY) else 0.5f,
        )
    }

    companion object {
        fun inside(width: Float, height: Float, diameter: Float, inset: Float = 0f,
            maxCenterY: Float = Float.POSITIVE_INFINITY): VoiceOrbDragBounds {
            val w = finite(width, 0f).coerceAtLeast(0f)
            val h = finite(height, 0f).coerceAtLeast(0f)
            val radius = finite(diameter, 0f).coerceIn(0f, minOf(w, h)) / 2f
            val margin = finite(inset, 0f).coerceAtLeast(0f)
            val left = (radius + margin).coerceAtMost(w / 2f)
            val top = (radius + margin).coerceAtMost(h / 2f)
            val right = (w - radius - margin).coerceAtLeast(left)
            val bottom = minOf((h - radius - margin).coerceAtLeast(top),
                finite(maxCenterY, h).coerceAtLeast(top))
            return VoiceOrbDragBounds(left, right, top, bottom)
        }

        private fun finite(value: Float, fallback: Float): Float =
            value.takeIf(Float::isFinite) ?: fallback
    }
}
