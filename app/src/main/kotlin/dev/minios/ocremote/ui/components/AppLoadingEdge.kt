package dev.minios.ocremote.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.unit.dp
import kotlin.math.cos

/** Shared, lifecycle-aware light sweep. The non-active fraction remains caller-owned. */
@Composable
fun AppLoadingEdge(active: Boolean, progress: Float = if (active) 1f else 0f, modifier: Modifier = Modifier) {
    val phase = rememberActivityPhase(active, 2800)
    val accent = MaterialTheme.colorScheme.primary
    Box(modifier.fillMaxWidth().height(3.dp).clipToBounds().drawWithCache {
        val brush = Brush.horizontalGradient(listOf(Color.Transparent, accent.copy(alpha = 0.65f), accent, Color.Transparent),
            startX = 0f, endX = size.width * 0.65f)
        val pullBrush = Brush.horizontalGradient(listOf(Color.Transparent, accent.copy(alpha = 0.55f),
            accent, accent.copy(alpha = 0.55f), Color.Transparent))
        onDrawBehind {
            if (active) {
                val x = ((1f - cos(phase.value)) / 2f) * size.width * 0.8f - size.width * 0.2f
                translate(x, 0f) { drawRect(brush) }
            } else if (progress > 0f) {
                val pull = progress.coerceIn(0f, 1f)
                scale(pull, 1f, center) { drawRect(pullBrush, alpha = (pull * 1.8f).coerceAtMost(0.9f)) }
            }
        }
    })
}
