package dev.minios.ocremote.ui.screens.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.ui.components.appDialogContainerColor
import dev.minios.ocremote.ui.components.isAmoledTheme
import kotlin.math.roundToInt

private val EDITOR_MAX_WIDTH = 680.dp
private val EDITOR_VERTICAL_PADDING = 8.dp

internal data class ComposerEditorAnchor(
    val fieldBounds: Rect,
    val gapBelowField: Float,
) {
    fun inViewport(origin: Offset, height: Float, viewportBottomPadding: Float): Rect {
        val local = fieldBounds.translate(-origin)
        // The inline field sits above the chat controls. Project that clearance onto the
        // editor's IME viewport even when the chat window behind it still has no IME inset.
        val bottomLimit = (height + viewportBottomPadding - gapBelowField).coerceIn(0f, height)
        val fieldHeight = local.height.coerceIn(0f, height)
        val top = local.top.coerceIn(0f, (bottomLimit - fieldHeight).coerceAtLeast(0f))
        return Rect(local.left, top, local.right, top + fieldHeight)
    }
}

internal fun LayoutCoordinates.boundsOnScreen(): Rect? {
    if (!isAttached || size.width <= 0 || size.height <= 0) return null
    val topLeft = localToScreen(Offset.Zero)
    val bottomRight = localToScreen(Offset(size.width.toFloat(), size.height.toFloat()))
    return if (topLeft.isSpecified && bottomRight.isSpecified) Rect(topLeft, bottomRight) else null
}

/** Morph the outline, not the text layout. The real editor always measures to the safe IME viewport. */
@Composable
internal fun ComposerEditorFrame(
    fraction: () -> Float,
    anchor: ComposerEditorAnchor?,
    closing: Boolean,
    content: @Composable () -> Unit,
) {
    val container = appDialogContainerColor()
    val border = MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isAmoledTheme()) 0.65f else 0.45f)
    val latestFraction by rememberUpdatedState(fraction)
    var viewportOrigin by remember { mutableStateOf(Offset.Unspecified) }
    val outline = remember { Path() }

    Box(
        Modifier.fillMaxSize()
            .drawBehind { drawRect(Color.Black, alpha = 0.32f * fraction()) }
            .systemBarsPadding()
            .imePadding()
            .padding(horizontal = 12.dp, vertical = EDITOR_VERTICAL_PADDING),
    ) {
        // Coordinates and drawing share the padded viewport; modifier position alone is not
        // sufficient to select a different origin in onGloballyPositioned.
        Box(
            Modifier.fillMaxSize()
                .onGloballyPositioned { viewportOrigin = it.localToScreen(Offset.Zero) }
                .drawWithContent {
                    val progress = fraction()
                    if (progress <= 0f || size.width <= 0f || size.height <= 0f) return@drawWithContent
                    val width = minOf(size.width, EDITOR_MAX_WIDTH.roundToPx().toFloat())
                    val left = ((size.width - width) / 2).roundToInt().toFloat()
                    val expanded = Rect(left, 0f, left + width, size.height)
                    val collapsed = if (anchor != null && viewportOrigin.isSpecified) {
                        anchor.inViewport(viewportOrigin, size.height, EDITOR_VERTICAL_PADDING.toPx())
                    } else {
                        expanded.copy(top = (expanded.bottom - 48.dp.toPx()).coerceAtLeast(0f))
                    }
                    val bounds = lerp(collapsed, expanded, progress)
                    val radius = CornerRadius((22f - 2f * progress).dp.toPx())
                    val opacity = (progress * 5f).coerceAtMost(1f)
                    outline.rewind()
                    outline.addRoundRect(RoundRect(bounds, radius))
                    drawPath(outline, container, alpha = opacity)
                    clipPath(outline) {
                        drawPath(outline, border, alpha = opacity, style = Stroke(2.dp.toPx()))
                        this@drawWithContent.drawContent()
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier.widthIn(max = EDITOR_MAX_WIDTH).fillMaxWidth().fillMaxHeight()
                    .graphicsLayer { alpha = ((fraction() - 0.35f) / 0.65f).coerceIn(0f, 1f) }
                    .then(if (closing) Modifier.clearAndSetSemantics {} else Modifier)
                    .pointerInput(closing) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                if (closing || latestFraction() < 1f) event.changes.forEach { it.consume() }
                            }
                        }
                    },
            ) {
                content()
            }
        }
    }
}
