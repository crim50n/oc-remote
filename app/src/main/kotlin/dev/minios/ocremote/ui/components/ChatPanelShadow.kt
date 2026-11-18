package dev.minios.ocremote.ui.components

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeChild

/** The chat acrylic background without the shared acrylic modifier's hard edge. */
@Composable
internal fun chatPanelBackground(state: HazeState): Modifier {
    val surface = MaterialTheme.colorScheme.surface.copy(alpha = 1f)
    return if (isAmoledTheme()) Modifier.background(Color.Black)
    else if (!chatPanelSupportsBlur(Build.VERSION.SDK_INT)) Modifier.background(surface)
    else Modifier.hazeChild(state) {
        // Haze defaults to API 32+, although its RenderEffect implementation supports API 31.
        blurEnabled = true
        backgroundColor = surface
        tints = listOf(HazeTint(surface.copy(alpha = 0.78f)))
        blurRadius = 22.dp
        noiseFactor = 0.08f
        fallbackTint = HazeTint(surface)
    }
}

internal fun chatPanelSupportsBlur(sdk: Int): Boolean = sdk >= 31

/** No layout space or input layer. Lower panels cast a real shadow from their whole surface. */
@Composable
internal fun Modifier.chatPanelShadow(top: Boolean, visibility: Float): Modifier {
    // Neither a gradient nor an elevated zero-height layer should survive a complete collapse.
    if (visibility <= 0f) return this
    if (!top) {
        // Keep this outside the surface/collapse clip. Black elevation also preserves pure AMOLED black.
        return shadow(elevation = 8.dp * visibility.coerceIn(0f, 1f), clip = false)
    }
    val color = if (isAmoledTheme()) {
        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.045f * visibility.coerceIn(0f, 1f))
    } else {
        Color.Black.copy(alpha = 0.10f * visibility.coerceIn(0f, 1f))
    }
    return drawWithContent {
        drawContent()
        val depth = 10.dp.toPx()
        val y = size.height
        drawRect(
            brush = Brush.verticalGradient(
                colors = listOf(color, Color.Transparent),
                startY = y,
                endY = y + depth,
            ),
            topLeft = Offset(0f, y),
            size = Size(size.width, depth),
        )
    }
}
