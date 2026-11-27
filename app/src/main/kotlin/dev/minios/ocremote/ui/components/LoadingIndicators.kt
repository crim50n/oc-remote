package dev.minios.ocremote.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.progressSemantics
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Content loading: a fine orbit with a soft trailing crest, not the agent's waveform. */
@Composable
internal fun LoadingIndicator(modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary, strokeWidth: Dp = 2.dp) {
    var visible by remember { mutableStateOf(false) }
    val phase = rememberActivityPhase(visible, 1900)
    Canvas(modifier.size(32.dp).progressSemantics().testTag("loadingIndicator")
        .onGloballyPositioned { visible = it.isAttached && !it.boundsInWindow().isEmpty }) {
        val stroke = strokeWidth.toPx().coerceAtMost(size.minDimension * 0.16f)
        val inset = stroke * 1.5f
        val diameter = (size.minDimension - inset * 2f).coerceAtLeast(0f)
        val origin = center - Offset(diameter / 2f, diameter / 2f)
        val bounds = Size(diameter, diameter)
        drawArc(color.copy(alpha = 0.12f), 0f, 360f, false, origin, bounds, style = Stroke(stroke))
        val angle = phase.value * 180f / PI.toFloat()
        for (index in 0..11) {
            val light = (index + 1) / 12f
            drawArc(color.copy(alpha = 0.12f + 0.88f * light * light), angle - 180f + index * 14f,
                11f, false, origin, bounds, style = Stroke(stroke, cap = StrokeCap.Round))
        }
    }
}

/** Connection negotiation: two endpoints and a travelling signal, shared by server/MCP/PTY. */
@Composable
internal fun ConnectionIndicator(modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary, strokeWidth: Dp = 2.dp, announceProgress: Boolean = true) {
    var visible by remember { mutableStateOf(false) }
    val phase = rememberActivityPhase(visible, 2200)
    val progress = if (announceProgress) Modifier.progressSemantics().testTag("connectionIndicator") else Modifier
    Canvas(modifier.size(20.dp).then(progress)
        .onGloballyPositioned { visible = it.isAttached && !it.boundsInWindow().isEmpty }) {
        val unit = size.minDimension
        val stroke = strokeWidth.toPx().coerceAtMost(unit * 0.10f)
        val radius = unit * 0.22f
        val left = center + Offset(-unit * 0.22f, unit * 0.10f)
        val right = center + Offset(unit * 0.22f, -unit * 0.10f)
        val pulse = (1f - cos(phase.value)) / 2f
        drawArc(color.copy(alpha = 0.48f + 0.4f * (1f - pulse)), 45f, 270f, false,
            left - Offset(radius, radius), Size(radius * 2, radius * 2), style = Stroke(stroke, cap = StrokeCap.Round))
        drawArc(color.copy(alpha = 0.48f + 0.4f * pulse), 225f, 270f, false,
            right - Offset(radius, radius), Size(radius * 2, radius * 2), style = Stroke(stroke, cap = StrokeCap.Round))
        drawLine(color.copy(alpha = 0.18f), left, right, stroke, cap = StrokeCap.Round)
        val signal = left + (right - left) * pulse
        drawCircle(color.copy(alpha = 0.12f), stroke * 1.8f, signal)
        drawCircle(color, stroke * 0.70f, signal)
    }
}

/** Indeterminate reading/saving: a restrained light sweep. Measured progress uses its real value. */
@Composable
internal fun LoadingLine(modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.primary,
    trackColor: Color = color.copy(alpha = 0.10f), announceProgress: Boolean = true) {
    var visible by remember { mutableStateOf(false) }
    val phase = rememberActivityPhase(visible, 2400)
    val progress = if (announceProgress) Modifier.progressSemantics().testTag("loadingLine") else Modifier
    Canvas(modifier.fillMaxWidth().height(3.dp).clipToBounds().then(progress)
        .onGloballyPositioned { visible = it.isAttached && !it.boundsInWindow().isEmpty }) {
        val h = size.height
        val end = ((phase.value / (2f * PI.toFloat())) * 1.6f - 0.3f) * size.width
        val start = end - size.width * 0.35f
        drawLine(trackColor, Offset(0f, h / 2f), Offset(size.width, h / 2f), h, cap = StrokeCap.Round)
        drawLine(Brush.horizontalGradient(listOf(Color.Transparent, color.copy(alpha = 0.55f), color), start, end),
            Offset(start, h / 2f), Offset(end, h / 2f), h, cap = StrokeCap.Round)
    }
}
