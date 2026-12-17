package dev.minios.ocremote.ui.screens.settings

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.text.BidiFormatter
import androidx.core.text.TextDirectionHeuristicsCompat
import com.composables.icons.lucide.ChevronDown
import com.composables.icons.lucide.ChevronUp
import com.composables.icons.lucide.Copy
import com.composables.icons.lucide.Lucide
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.ThemeRgb
import dev.minios.ocremote.ui.components.AppPrimaryButton
import dev.minios.ocremote.ui.components.AppSecondaryButton
import dev.minios.ocremote.ui.components.AppSettingsDialog
import dev.minios.ocremote.ui.theme.toColor
import dev.minios.ocremote.ui.theme.toThemeRgb
import kotlinx.coroutines.delay

private data class PickerHsv(val hue: Float, val saturation: Float, val brightness: Float) {
    fun color(saturation: Float = this.saturation, brightness: Float = this.brightness): Color =
        Color.hsv(hue % 360f, saturation, brightness)

    val rgb get() = color().toThemeRgb()

    companion object {
        val saver = Saver<PickerHsv, FloatArray>(
            save = { floatArrayOf(it.hue, it.saturation, it.brightness) },
            restore = { PickerHsv(it[0], it[1], it[2]) },
        )

        fun from(color: ThemeRgb): PickerHsv {
            val components = FloatArray(3)
            android.graphics.Color.colorToHSV(color.rgb or 0xFF000000.toInt(), components)
            return PickerHsv(components[0], components[1], components[2])
        }
    }
}

private val quickColors = listOf(
    R.string.settings_accent_teal to ThemeRgb(0x33AB85),
    R.string.settings_accent_blue to ThemeRgb(0x407BD6),
    R.string.settings_accent_rose to ThemeRgb(0xCE658B),
    R.string.settings_accent_amber to ThemeRgb(0xE2A445),
    R.string.settings_theme_builder_white to ThemeRgb(0xFFFFFF),
    R.string.settings_theme_builder_warm_white to ThemeRgb(0xF3F2EC),
    R.string.settings_theme_builder_gray to ThemeRgb(0x808080),
    R.string.settings_theme_builder_charcoal to ThemeRgb(0x1B211F),
    R.string.settings_theme_builder_black to ThemeRgb(0x000000),
)

@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun ThemeColorPicker(
    title: String,
    original: ThemeRgb,
    onChoose: (ThemeRgb) -> Unit,
    onDismiss: () -> Unit,
    preview: @Composable (ThemeRgb) -> Unit,
) {
    var hsv by rememberSaveable(stateSaver = PickerHsv.saver) { mutableStateOf(PickerHsv.from(original)) }
    var showSliders by rememberSaveable { mutableStateOf(false) }
    var discardPending by rememberSaveable { mutableStateOf(false) }
    val startingHsv = remember(original) { PickerHsv.from(original) }
    val rgb = if (hsv == startingHsv) original else hsv.rgb
    val hex = rgb.toHex()
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val displayedHex = remember(rtl, hex) {
        BidiFormatter.getInstance(rtl).unicodeWrap(hex, TextDirectionHeuristicsCompat.LTR) ?: hex
    }
    val adjustLabel = stringResource(R.string.settings_theme_builder_sliders)
    val finePanel = remember { BringIntoViewRequester() }
    val clipboard = LocalClipboardManager.current
    val accessibility = LocalAccessibilityManager.current
    var copiedColor by remember { mutableStateOf<ThemeRgb?>(null) }
    var copyCount by remember { mutableIntStateOf(0) }
    LaunchedEffect(copyCount, rgb) {
        if (copiedColor != rgb) copiedColor = null
        if (copiedColor == null) return@LaunchedEffect
        delay(accessibility?.calculateRecommendedTimeoutMillis(2_000L, containsText = true) ?: 2_000L)
        copiedColor = null
    }
    LaunchedEffect(showSliders) {
        if (showSliders) finePanel.bringIntoView()
    }

    fun requestDismiss() {
        if (rgb == original) onDismiss() else discardPending = true
    }

    AppSettingsDialog(
        title = title,
        onDismissRequest = ::requestDismiss,
        bodySpacing = 8.dp,
        actions = {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                ThemeColorSample(rgb, Modifier.size(24.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        stringResource(R.string.settings_theme_builder_hex, displayedHex),
                        style = MaterialTheme.typography.labelLarge,
                    )
                    if (copiedColor == rgb) {
                        Text(
                            stringResource(R.string.settings_theme_builder_color_copied),
                            Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                IconButton(onClick = {
                    clipboard.setText(AnnotatedString(hex))
                    copiedColor = rgb
                    copyCount++
                }) {
                    Icon(Lucide.Copy, stringResource(R.string.settings_theme_builder_copy_color))
                }
            }
            AppSecondaryButton(onClick = ::requestDismiss) { Text(stringResource(R.string.cancel)) }
            AppPrimaryButton(onClick = { onChoose(rgb) }) { Text(stringResource(R.string.settings_theme_builder_use_color)) }
        },
    ) {
        preview(rgb)
        SaturationArea(hsv, adjustLabel, showSliders = { showSliders = true }) { saturation, brightness ->
            hsv = hsv.copy(saturation = saturation, brightness = brightness)
        }
        ThemeColorSlider(
            PickerChannel.HUE, hsv.hue, hueColors, hsv.color(saturation = 1f, brightness = 1f),
            modifier = Modifier.testTag("theme_picker_main_hue"), showValue = false,
        ) { hsv = hsv.copy(hue = it) }
        Column(Modifier.bringIntoViewRequester(finePanel)) {
            FineAdjustmentDisclosure(adjustLabel, showSliders) { showSliders = !showSliders }
            if (showSliders) {
                ThemeColorSlider(
                    PickerChannel.HUE, hsv.hue, hueColors, hsv.color(saturation = 1f, brightness = 1f),
                    modifier = Modifier.testTag("theme_picker_fine_hue"),
                ) { hsv = hsv.copy(hue = it) }
                ThemeColorSlider(
                    PickerChannel.SATURATION, hsv.saturation,
                    listOf(hsv.color(saturation = 0f), hsv.color(saturation = 1f)),
                    hsv.color(),
                    modifier = Modifier.testTag("theme_picker_fine_saturation"),
                ) { hsv = hsv.copy(saturation = it) }
                ThemeColorSlider(
                    PickerChannel.BRIGHTNESS, hsv.brightness,
                    listOf(Color.Black, hsv.color(brightness = 1f)),
                    hsv.color(),
                    modifier = Modifier.testTag("theme_picker_fine_brightness"),
                ) { hsv = hsv.copy(brightness = it) }
            }
        }
        Text(stringResource(R.string.settings_theme_builder_quick_colors), style = MaterialTheme.typography.titleSmall)
        FlowRow(Modifier.selectableGroup()) {
            quickColors.forEach { (label, color) ->
                val description = stringResource(label)
                val selected = rgb == color
                Box(
                    Modifier.size(48.dp)
                        .clip(CircleShape)
                        .selectable(selected, role = Role.RadioButton, onClick = { hsv = PickerHsv.from(color) })
                        .semantics { contentDescription = description },
                    contentAlignment = Alignment.Center,
                ) {
                    if (selected) {
                        Box(Modifier.size(42.dp).border(2.dp, MaterialTheme.colorScheme.onSurface, CircleShape))
                    }
                    ThemeColorSample(color, Modifier.size(32.dp))
                }
            }
        }
    }
    if (discardPending) {
        ThemeEditorConfirmation(
            message = R.string.settings_theme_editor_color_discard_confirm,
            action = R.string.details_ux_discard,
            onDismiss = { discardPending = false },
            onConfirm = onDismiss,
        )
    }
}

@Composable
private fun FineAdjustmentDisclosure(label: String, expanded: Boolean, onClick: () -> Unit) {
    val state = stringResource(if (expanded) R.string.settings_theme_builder_fine_expanded
        else R.string.settings_theme_builder_fine_collapsed)
    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { stateDescription = state }
            .heightIn(min = 48.dp)
            .padding(horizontal = 4.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        Icon(if (expanded) Lucide.ChevronUp else Lucide.ChevronDown, null, Modifier.size(20.dp))
    }
}

@Composable
internal fun ThemeColorSample(color: ThemeRgb, modifier: Modifier) {
    Box(modifier.background(color.toColor(), CircleShape).border(1.dp, MaterialTheme.colorScheme.outline, CircleShape))
}

@Composable
private fun SaturationArea(
    hsv: PickerHsv,
    adjustLabel: String,
    showSliders: () -> Unit,
    onChange: (Float, Float) -> Unit,
) {
    val areaLabel = stringResource(R.string.settings_theme_builder_color_area)
    val saturationLabel = stringResource(R.string.settings_theme_builder_saturation)
    val brightnessLabel = stringResource(R.string.settings_theme_builder_brightness)
    val saturation = PickerChannel.SATURATION.valueLabel(hsv.saturation)
    val brightness = PickerChannel.BRIGHTNESS.valueLabel(hsv.brightness)
    val shape = RoundedCornerShape(10.dp)
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    Canvas(
        Modifier.fillMaxWidth().height(132.dp)
            .clip(shape).border(1.dp, MaterialTheme.colorScheme.outline, shape)
            .colorPointer { x, y -> onChange(if (rtl) 1f - x else x, 1f - y) }
            .onKeyEvent {
                if (it.key != Key.Enter && it.key != Key.NumPadEnter && it.key != Key.Spacebar) false
                else {
                    if (it.type == KeyEventType.KeyUp) showSliders()
                    true
                }
            }
            .semantics {
                contentDescription = areaLabel
                stateDescription =
                    "$saturationLabel $saturation · $brightnessLabel $brightness"
                onClick(label = adjustLabel) { showSliders(); true }
            }
            .focusable(),
    ) {
        val colors = listOf(Color.White, hsv.color(saturation = 1f, brightness = 1f))
        drawRect(Brush.horizontalGradient(if (rtl) colors.asReversed() else colors))
        drawRect(Brush.verticalGradient(listOf(Color.Transparent, Color.Black)))
        val x = if (rtl) 1f - hsv.saturation else hsv.saturation
        val radius = 8.dp.toPx()
        val xInset = radius.coerceAtMost(size.width / 2)
        val yInset = radius.coerceAtMost(size.height / 2)
        val point = Offset(
            (x * size.width).coerceIn(xInset, size.width - xInset),
            ((1f - hsv.brightness) * size.height).coerceIn(yInset, size.height - yInset),
        )
        drawSelector(point)
    }
}

private fun DrawScope.drawSelector(position: Offset) {
    drawCircle(Color.Black, radius = 8.dp.toPx(), center = position, style = Stroke(width = 3.dp.toPx()))
    drawCircle(Color.White, radius = 7.dp.toPx(), center = position, style = Stroke(width = 2.dp.toPx()))
}

@Composable
private fun Modifier.colorPointer(onMove: (Float, Float) -> Unit): Modifier {
    val currentMove by rememberUpdatedState(onMove)
    return pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown()
            fun move(point: Offset) {
                if (size.width > 0 && size.height > 0) currentMove(
                    (point.x / size.width).coerceIn(0f, 1f),
                    (point.y / size.height).coerceIn(0f, 1f),
                )
            }
            down.consume()
            move(down.position)
            do {
                val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                if (!change.pressed || change.isConsumed) break
                change.consume()
                move(change.position)
            } while (true)
        }
    }
}
