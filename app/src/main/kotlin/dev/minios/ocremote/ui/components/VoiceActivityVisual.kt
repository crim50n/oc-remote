package dev.minios.ocremote.ui.components

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.chrisbanes.haze.HazeState
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

internal data class VoiceActivityPalette(
    val iris: Color,
    val aqua: Color,
    val standby: Color,
    val muted: Color,
    val bodyStart: Color,
    val bodyEnd: Color,
)

/** A consistent iris-to-aqua accent, with luminance tuned separately for each background. */
@Composable
internal fun voiceActivityPalette(): VoiceActivityPalette {
    val scheme = MaterialTheme.colorScheme
    val dark = scheme.surface.luminance() < 0.5f
    val amoled = isAmoledTheme()
    return remember(dark, amoled, scheme.onSurfaceVariant) {
        VoiceActivityPalette(
            iris = if (dark) Color(0xFFB9AEFF) else Color(0xFF4F37C5),
            aqua = if (dark) Color(0xFF68E7E7) else Color(0xFF006D7A),
            standby = if (dark) Color(0xFFB8BDF7) else Color(0xFF555BA2),
            muted = scheme.onSurfaceVariant,
            bodyStart = when {
                amoled -> Color(0xFF17132D)
                dark -> Color(0xFF282047)
                else -> Color(0xFFECE5FF)
            },
            bodyEnd = when {
                amoled -> Color.Black
                dark -> Color(0xFF0D1929)
                else -> Color(0xFFE8F7FA)
            },
        )
    }
}

private const val MAX_DIAL_SCALE = 1.06f

/** Display gain only; no speech detection or media state depends on it. */
internal fun voiceVisualLevel(level: Float): Float = sqrt(boundedVoiceVisualLevel(level))

private fun boundedVoiceVisualLevel(level: Float): Float = if (level.isFinite()) level.coerceIn(0f, 1f) else 0f

internal fun voiceDialScale(input: Float): Float = 1f + (MAX_DIAL_SCALE - 1f) * boundedVoiceVisualLevel(input)

internal fun voiceDialRadius(side: Float): Float {
    val extent = if (side.isFinite()) side.coerceAtLeast(0f) else 0f
    return min(extent * 0.46f, ((extent * 0.5f - 1.5f) / MAX_DIAL_SCALE).coerceAtLeast(0f))
}

private data class VoiceDialClip(val scale: Float) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val radius = voiceDialRadius(size.minDimension) * scale
        val center = Offset(size.width / 2f, size.height / 2f)
        val extent = Offset(radius, radius)
        return Outline.Rounded(RoundRect(Rect(center - extent, center + extent), CornerRadius(radius)))
    }
}

/** Ambient motion stays above a circular body; only mic input can resize its outline. */
@Composable
internal fun VoiceActivityDial(
    palette: VoiceActivityPalette,
    accent: State<Color>,
    sweep: State<Float>,
    phase: State<Float>,
    modifier: Modifier = Modifier,
    input: State<Float>? = null,
    backdrop: HazeState? = null,
    content: @Composable () -> Unit,
) {
    val acrylic = backdrop?.takeIf { !isAmoledTheme() && chatPanelSupportsBlur(Build.VERSION.SDK_INT) }
    Box(modifier, contentAlignment = Alignment.Center) {
        if (acrylic != null) {
            Box(
                Modifier.matchParentSize()
                    .graphicsLayer {
                        // Resize the clip, not the recorded pixels: the blur must stay registered
                        // to the actual scene as the mic pulses or the user drags the orb.
                        shape = VoiceDialClip(voiceDialScale(input?.value ?: 0f))
                        clip = true
                    }
                    // Haze also falls back opaquely; cover its first, not-yet-positioned frame.
                    .background(MaterialTheme.colorScheme.surface.copy(alpha = 1f))
                    .then(chatPanelBackground(acrylic)),
            )
        }
        Box(Modifier.matchParentSize().drawWithCache {
            val radius = voiceDialRadius(size.minDimension)
            val center = Offset(size.width / 2f, size.height / 2f)
            val body = Brush.linearGradient(
                listOf(palette.bodyStart, palette.bodyEnd),
                start = center - Offset(radius, radius),
                end = center + Offset(radius, radius),
            )
            val edge = Stroke(width = (radius * 0.018f).coerceIn(0.75.dp.toPx(), 2.dp.toPx()))
            val orbitRadius = radius * 0.77f
            val orbitSize = Size(orbitRadius * 2f, orbitRadius * 2f)
            val orbitTopLeft = center - Offset(orbitRadius, orbitRadius)
            val orbit = Stroke(
                width = (radius * 0.040f).coerceIn(1.5.dp.toPx(), 3.5.dp.toPx()),
                cap = StrokeCap.Round,
            )
            val micRadius = radius * 0.91f
            val micSize = Size(micRadius * 2f, micRadius * 2f)
            val micTopLeft = center - Offset(micRadius, micRadius)
            onDrawBehind {
                if (radius > edge.width) {
                    val mic = boundedVoiceVisualLevel(input?.value ?: 0f)
                    val dialScale = voiceDialScale(mic)
                    val ink = accent.value
                    scale(dialScale, dialScale, center) {
                        if (acrylic == null) drawCircle(body, radius, center)
                        drawCircle(ink.copy(alpha = 0.43f), radius - edge.width, center, style = edge)
                        drawCircle(ink.copy(alpha = 0.18f), orbitRadius, center, style = orbit)
                        if (sweep.value > 1f) {
                            drawArc(
                                color = ink.copy(alpha = (sweep.value / 28f).coerceIn(0f, 0.96f)),
                                startAngle = phase.value * DEGREES_PER_RADIAN - 90f,
                                sweepAngle = sweep.value,
                                useCenter = false, topLeft = orbitTopLeft, size = orbitSize, style = orbit,
                            )
                        }
                        // Independent of playout: both input and response stay visible on overlap.
                        if (mic > 0.01f) {
                            val span = mic * 300f
                            drawArc(
                                color = palette.iris.copy(alpha = (mic * 2.4f).coerceAtMost(1f)),
                                startAngle = 90f - span / 2f,
                                sweepAngle = span,
                                useCenter = false, topLeft = micTopLeft, size = micSize, style = orbit,
                            )
                        }
                    }
                }
            }
        })
        content()
    }
}

private const val DEGREES_PER_RADIAN = 57.29578f

/** Rounded, spaced peaks. No level means a stationary baseline, not simulated speech. */
internal fun DrawScope.drawVoiceActivityWaveform(
    palette: VoiceActivityPalette,
    bars: Int,
    level: Float,
    phase: Float,
    maxStrokePx: Float = Float.POSITIVE_INFINITY,
) {
    if (bars <= 0 || size.width <= 0f || size.height <= 0f) return
    val pitch = size.width / bars
    val stroke = minOf(pitch * 0.43f, size.height * 0.22f, maxStrokePx)
    val energy = boundedVoiceVisualLevel(level)
    val height = size.height - stroke
    for (bar in 0 until bars) {
        val fraction = if (bars > 1) bar.toFloat() / (bars - 1) else 0.5f
        val profile = 1f - abs(fraction * 2f - 1f) * 0.50f
        val wave = (1f + sin(phase * 4f + fraction * 11f)) * 0.5f
        val half = height * profile * (0.10f + energy * (0.13f + 0.22f * wave))
        val x = (bar + 0.5f) * pitch
        drawLine(
            lerp(palette.iris, palette.aqua, fraction),
            Offset(x, center.y - half), Offset(x, center.y + half), stroke, StrokeCap.Round,
        )
    }
}
