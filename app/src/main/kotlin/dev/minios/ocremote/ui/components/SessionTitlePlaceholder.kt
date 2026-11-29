package dev.minios.ocremote.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlin.math.cos

/** Dim fill and a fine edge keep large placeholders legible against a pure black canvas. */
internal data class ChatSkeletonInk(val fill: Color, val edge: Color?)

@Composable
internal fun chatSkeletonInk(): ChatSkeletonInk {
    val ink = MaterialTheme.colorScheme.onSurface
    return if (isAmoledTheme()) ChatSkeletonInk(ink.copy(alpha = 0.09f), ink.copy(alpha = 0.22f))
    else ChatSkeletonInk(ink.copy(alpha = 0.16f), null)
}

@Composable
internal fun SessionTitlePlaceholder(phase: State<Float>) {
    val ink = chatSkeletonInk()
    val shape = RoundedCornerShape(5.dp)
    Box(
        Modifier.widthIn(max = 180.dp).fillMaxWidth(0.7f).height(18.dp)
            .testTag("chat-title-skeleton")
            .skeletonPulse(phase)
            .clip(shape)
            .background(ink.fill)
            .then(ink.edge?.let { Modifier.border(1.dp, it, shape) } ?: Modifier),
    )
}

internal fun Modifier.skeletonPulse(phase: State<Float>, offset: Float = 0f): Modifier = graphicsLayer {
    alpha = 0.56f + 0.44f * (1f - cos(phase.value + offset)) / 2f
}
