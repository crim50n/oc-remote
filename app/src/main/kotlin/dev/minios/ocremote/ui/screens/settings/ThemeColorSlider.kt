package dev.minios.ocremote.ui.screens.settings

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.R
import java.text.NumberFormat
import kotlin.math.roundToInt

internal val hueColors = listOf(Color.Red, Color.Yellow, Color.Green, Color.Cyan, Color.Blue, Color.Magenta, Color.Red)

internal enum class PickerChannel(val label: Int, val divisions: Int) {
    HUE(R.string.settings_theme_builder_hue, 360),
    SATURATION(R.string.settings_theme_builder_saturation, 100),
    BRIGHTNESS(R.string.settings_theme_builder_brightness, 100);

    val range: ClosedFloatingPointRange<Float>
        get() = if (this == HUE) 0f..360f else 0f..1f
}

@Composable
internal fun PickerChannel.valueLabel(value: Float): String {
    val locale = LocalConfiguration.current.locales[0]
    val format = remember(locale, this) {
        if (this == PickerChannel.HUE) NumberFormat.getIntegerInstance(locale)
        else NumberFormat.getPercentInstance(locale)
    }
    return if (this == PickerChannel.HUE) {
        format.format(value.roundToInt()) + "°"
    } else {
        format.format((value * 100).roundToInt() / 100.0)
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun ThemeColorSlider(
    channel: PickerChannel,
    value: Float,
    railColors: List<Color>,
    thumbColor: Color,
    modifier: Modifier = Modifier,
    showValue: Boolean = true,
    onChange: (Float) -> Unit,
) {
    val label = stringResource(channel.label)
    val displayValue = channel.valueLabel(value)
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val interactions = remember { MutableInteractionSource() }
    val focused by interactions.collectIsFocusedAsState()
    val pressed by interactions.collectIsPressedAsState()

    Column(Modifier.fillMaxWidth()) {
        if (showValue) {
            // Let translations and large text wrap without shrinking the number or the touch target.
            FlowRow(
                modifier = Modifier.fillMaxWidth().clearAndSetSemantics { },
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(label, style = MaterialTheme.typography.labelLarge)
                Text(displayValue, style = MaterialTheme.typography.labelLarge)
            }
        }
        Slider(
            value = value,
            onValueChange = onChange,
            valueRange = channel.range,
            steps = channel.divisions - 1,
            interactionSource = interactions,
            modifier = modifier.fillMaxWidth()
                .colorSliderKeys(channel, value, rtl, onChange)
                .semantics {
                    contentDescription = label
                    stateDescription = displayValue
                },
            thumb = {
                Canvas(Modifier.size(24.dp)) {
                    if (focused || pressed) {
                        drawCircle(Color.Black, radius = 11.5.dp.toPx(), style = Stroke(1.dp.toPx()))
                        drawCircle(Color.White, radius = 10.5.dp.toPx(), style = Stroke(1.dp.toPx()))
                    }
                    drawColorMarker(thumbColor, center, radius = 9.dp.toPx(), ring = 1.5.dp.toPx())
                }
            },
            track = { ColorRail(railColors) },
        )
    }
}

// The Material slider used by this build handles touch and accessibility progress, but not hardware keys.
private fun Modifier.colorSliderKeys(
    channel: PickerChannel,
    value: Float,
    rtl: Boolean,
    onChange: (Float) -> Unit,
): Modifier = onPreviewKeyEvent { event ->
    val stepSize = channel.range.endInclusive / channel.divisions
    val step = (value / stepSize).roundToInt()
    val next = when (event.key) {
        Key.DirectionRight -> step + if (rtl) -1 else 1
        Key.DirectionLeft -> step + if (rtl) 1 else -1
        Key.DirectionUp -> step + 1
        Key.DirectionDown -> step - 1
        Key.MoveHome -> 0
        Key.MoveEnd -> channel.divisions
        else -> return@onPreviewKeyEvent false
    }
    if (event.type == KeyEventType.KeyDown) {
        onChange(next.coerceIn(0, channel.divisions) * stepSize)
    }
    true
}

@Composable
private fun ColorRail(colors: List<Color>) {
    val outline = MaterialTheme.colorScheme.onSurface
    Canvas(Modifier.fillMaxWidth().height(16.dp)) {
        val ordered = if (layoutDirection == LayoutDirection.Rtl) colors.asReversed() else colors
        val height = 12.dp.toPx()
        val centerLine = size.height / 2f
        val top = Offset(0f, centerLine - height / 2f)
        val corners = CornerRadius(height / 2f)
        drawRoundRect(
            Brush.horizontalGradient(ordered),
            topLeft = top,
            size = Size(size.width, height),
            cornerRadius = corners,
        )
        val border = 1.dp.toPx()
        if (size.width > border) drawRoundRect(
            outline.copy(alpha = 0.7f),
            topLeft = top + Offset(border / 2f, border / 2f),
            size = Size(size.width - border, height - border),
            cornerRadius = CornerRadius((height - border) / 2f),
            style = Stroke(border),
        )
        val radius = 4.dp.toPx().coerceAtMost(size.width / 2f)
        if (radius > 1.dp.toPx()) {
            val ring = 1.dp.toPx().coerceAtMost(radius / 3)
            drawColorMarker(ordered.first(), Offset(radius, centerLine), radius, ring)
            drawColorMarker(ordered.last(), Offset(size.width - radius, centerLine), radius, ring)
        }
    }
}

private fun DrawScope.drawColorMarker(color: Color, point: Offset, radius: Float, ring: Float) {
    drawCircle(Color.Black, radius, point)
    drawCircle(Color.White, radius - ring, point)
    drawCircle(color, radius - 2 * ring, point)
}
