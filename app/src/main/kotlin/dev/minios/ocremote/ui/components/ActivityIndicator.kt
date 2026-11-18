package dev.minios.ocremote.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.cos
import kotlin.math.pow

/** A flowing light crest. Indeterminate activity, never audio or fabricated task progress. */
@Composable
internal fun ActivityIndicator(modifier: Modifier = Modifier, width: Dp = 28.dp, height: Dp = 16.dp,
    color: Color = MaterialTheme.colorScheme.primary, active: Boolean = true) {
    var visible by remember { mutableStateOf(false) }
    val phase = rememberActivityPhase(active && visible)
    Canvas(modifier.size(width, height).clearAndSetSemantics { }
        .onGloballyPositioned { visible = it.isAttached && !it.boundsInWindow().isEmpty }) {
        val pitch = size.width / 7f
        val stroke = (pitch * 0.48f).coerceAtMost(3.dp.toPx())
        for (i in 0..6) {
            val crest = ((cos(phase.value - i * 0.64f) + 1f) / 2f).pow(2f)
            val amplitude = size.height * (0.12f + 0.58f * crest)
            val x = pitch * (i + 0.5f)
            val start = Offset(x, (size.height - amplitude) / 2)
            val end = Offset(x, (size.height + amplitude) / 2)
            drawLine(color.copy(alpha = 0.07f * crest), start, end, stroke * 2.8f, cap = StrokeCap.Round)
            drawLine(color.copy(alpha = 0.28f + 0.72f * crest), start, end, stroke, cap = StrokeCap.Round)
        }
    }
}

/** A full-width work slot keeps the waveform compact rather than stretching it into a progress bar. */
@Composable
internal fun ActivityIndicatorLine(modifier: Modifier = Modifier) {
    androidx.compose.foundation.layout.Box(modifier.fillMaxWidth().height(24.dp),
        contentAlignment = androidx.compose.ui.Alignment.Center) { ActivityIndicator() }
}
