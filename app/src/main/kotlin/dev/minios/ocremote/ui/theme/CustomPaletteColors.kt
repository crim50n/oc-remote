package dev.minios.ocremote.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import dev.minios.ocremote.domain.model.AppPalette
import dev.minios.ocremote.domain.model.CustomTheme
import dev.minios.ocremote.domain.model.CustomThemeColors
import dev.minios.ocremote.domain.model.InterfaceColors
import dev.minios.ocremote.domain.model.ThemeRgb

internal data class CustomBubbleColors(
    val background: Color,
    val foreground: Color,
    val muted: Color?,
    val link: Color,
    val warning: Color,
    val error: Color,
    val mention: Color = link,
    val linkStyle: Color = link,
    val inlineCode: Color = link,
    val legacyStyling: Boolean = true,
)

internal data class CustomPaletteColors(
    val scheme: ColorScheme,
    val outgoing: CustomBubbleColors,
    val assistant: CustomBubbleColors,
)

internal fun customThemePreset(palette: AppPalette): CustomTheme {
    val source = if (palette == AppPalette.OC_MINT_MONO) palette else AppPalette.OC_MINT
    val template = interfaceThemeTemplate(InterfaceColors(source))
    fun CustomThemeColors.legacy() = CustomThemeColors(accent, canvas, outgoing, assistant)
    return CustomTheme(light = checkNotNull(template.light).legacy(), dark = checkNotNull(template.dark).legacy())
}

internal fun CustomThemeColors.resolveCustomPalette(amoled: Boolean = false): CustomPaletteColors {
    val canvasColor = if (amoled) Color.Black else canvas.toColor()
    val text = canvasColor.contrastingNeutral()
    val opposite = if (text == Color.White) Color.Black else Color.White
    val seed = checkNotNull(AppPalette.OC_MINT.namedPaletteColors(text == Color.White)).scheme
    val requestedAccent = accent.toColor()

    // Keep stepped surfaces legible even when the canvas is a saturated color or mid-gray.
    fun panel(amount: Float): Color {
        val raised = canvasColor.blendToward(text, amount)
        return if (text.contrastAgainst(raised) >= MIN_TEXT_CONTRAST) raised
        else canvasColor.blendToward(opposite, amount)
    }
    val low = panel(0.035f)
    val middle = panel(0.065f)
    val high = panel(0.09f)
    val highest = panel(0.12f)
    val surfaces = listOf(canvasColor, low, middle, high, highest)
    val accentPanel = canvasColor.blendToward(requestedAccent, 0.18f)
    // The Settings picker paints primary over a 50% primary-container highlight.
    fun selectedSurfaces(container: Color) = surfaces.map { it.blendToward(container, 0.5f) }
    val accentPanelReadable = (selectedSurfaces(accentPanel) + accentPanel)
        .all { text.contrastAgainst(it) >= MIN_TEXT_CONTRAST }
    val primaryContainer = if (accentPanelReadable) accentPanel else middle
    val primary = requestedAccent.readableOn(surfaces + selectedSurfaces(primaryContainer), text)
    val muted = canvasColor.blendToward(text, 0.68f).readableOn(surfaces, text)
    val warning = seed.tertiary.readableOn(surfaces, text)
    val error = seed.error.readableOn(surfaces, text)
    val warningContainer = canvasColor.blendToward(seed.tertiary, 0.17f)
    val errorContainer = canvasColor.blendToward(seed.error, 0.17f)
    val scheme = seed.copy(
        primary = primary,
        onPrimary = primary.contrastingNeutral(),
        primaryContainer = primaryContainer,
        onPrimaryContainer = primaryContainer.contrastingNeutral(),
        secondary = muted,
        onSecondary = muted.contrastingNeutral(),
        secondaryContainer = high,
        onSecondaryContainer = text,
        tertiary = warning,
        onTertiary = warning.contrastingNeutral(),
        tertiaryContainer = warningContainer,
        onTertiaryContainer = warningContainer.contrastingNeutral(),
        error = error,
        onError = error.contrastingNeutral(),
        errorContainer = errorContainer,
        onErrorContainer = errorContainer.contrastingNeutral(),
        background = canvasColor,
        onBackground = text,
        surface = canvasColor,
        onSurface = text,
        surfaceVariant = highest,
        onSurfaceVariant = muted,
        surfaceBright = if (text == Color.White) highest else canvasColor,
        surfaceDim = if (text == Color.White) canvasColor else highest,
        surfaceContainerLowest = canvasColor,
        surfaceContainerLow = low,
        surfaceContainer = middle,
        surfaceContainerHigh = high,
        surfaceContainerHighest = highest,
        surfaceTint = middle,
        inverseSurface = text,
        inverseOnSurface = canvasColor,
        inversePrimary = requestedAccent.readableOn(listOf(text), opposite),
        outline = canvasColor.blendToward(text, 0.56f).readableOn(surfaces, text, minimum = 3f),
        outlineVariant = canvasColor.blendToward(text, 0.38f).readableOn(surfaces, text, minimum = 3f),
    )
    fun bubble(value: ThemeRgb): CustomBubbleColors {
        val background = if (amoled) Color.Black else value.toColor()
        val foreground = background.contrastingNeutral()
        val backgrounds = listOf(background)
        return CustomBubbleColors(
            background = background,
            foreground = foreground,
            muted = background.blendToward(foreground, 0.68f).readableOn(backgrounds, foreground),
            link = requestedAccent.readableOn(backgrounds, foreground),
            warning = seed.tertiary.readableOn(backgrounds, foreground),
            error = seed.error.readableOn(backgrounds, foreground),
        )
    }
    return CustomPaletteColors(scheme, outgoing = bubble(outgoing), assistant = bubble(assistant))
}

internal fun ThemeRgb.toColor(): Color = Color(rgb or 0xFF000000.toInt())

internal fun Color.toThemeRgb(): ThemeRgb = ThemeRgb(toArgb() and 0xFFFFFF)

private const val MIN_TEXT_CONTRAST = 4.5f

internal fun Color.contrastAgainst(background: Color): Float {
    val foregroundLuminance = luminance()
    val backgroundLuminance = background.luminance()
    return (maxOf(foregroundLuminance, backgroundLuminance) + 0.05f) /
        (minOf(foregroundLuminance, backgroundLuminance) + 0.05f)
}

private fun Color.contrastingNeutral(): Color =
    if (contrastAgainst(Color.Black) >= contrastAgainst(Color.White)) Color.Black else Color.White

private fun Color.blendToward(toward: Color, amount: Float): Color = toward.copy(alpha = amount).compositeOver(this)

/** Adjust foreground uses only as far toward the readable endpoint as needed. */
private fun Color.readableOn(
    backgrounds: List<Color>,
    endpoint: Color,
    minimum: Float = MIN_TEXT_CONTRAST,
): Color {
    fun readable(color: Color) = backgrounds.all { color.contrastAgainst(it) >= minimum }
    if (readable(this)) return this
    var lower = 0f
    var upper = 1f
    repeat(8) {
        val fraction = (lower + upper) / 2f
        if (readable(blendToward(endpoint, fraction))) upper = fraction else lower = fraction
    }
    return blendToward(endpoint, upper)
}
