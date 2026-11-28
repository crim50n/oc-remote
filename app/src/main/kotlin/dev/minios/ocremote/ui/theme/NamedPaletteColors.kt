package dev.minios.ocremote.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import dev.minios.ocremote.domain.model.AppPalette

internal class NamedPaletteColors(
    palette: AppPalette,
    private val base: Color,
    private val mantle: Color,
    private val crust: Color,
    private val surface0: Color,
    private val text: Color,
    private val subtext1: Color,
    private val overlay2: Color,
    private val overlay0: Color,
    private val accent: Color,
    private val warning: Color,
    private val red: Color,
) {
    private val dark = checkNotNull(palette.isDark)
    private val foregroundOnAccent = if (dark) crust else Color.White
    private val foregroundAnchor = if (dark) Color.White else Color.Black
    // Keep the canonical Base and Text on the canvas. Stepped panel colors stay close
    // enough to Base to keep text and accent controls legible at every elevation.
    private val raised = if (dark) base.tint(surface0, 0.60f) else base.tint(mantle, 0.68f)

    val scheme: ColorScheme = run {
        val seed = if (dark) darkColorScheme() else lightColorScheme()
        // Pickers render primary on a 50% primaryContainer highlight. Preserve the
        // canonical accent whenever it is already legible on the actual control surfaces.
        val accentContainer = base.tint(accent, if (dark) 0.11f else 0.04f)
        val selectedPanel = accentContainer.copy(alpha = 0.5f).compositeOver(raised)
        val mutedText = subtext1.readableToward(foregroundAnchor, listOf(raised, foregroundOnAccent))
        val secondaryContainer = base.tint(subtext1, 0.16f)
        val warningContainer = base.tint(warning, 0.15f)
        val errorContainer = base.tint(red, 0.16f)
        seed.copy(
            primary = accent.readableToward(foregroundAnchor, listOf(raised, accentContainer, selectedPanel, foregroundOnAccent)),
            onPrimary = foregroundOnAccent,
            primaryContainer = accentContainer,
            onPrimaryContainer = text,
            inversePrimary = accent.readableToward(if (dark) Color.Black else Color.White, listOf(text)),
            secondary = mutedText,
            onSecondary = foregroundOnAccent,
            secondaryContainer = secondaryContainer,
            onSecondaryContainer = text.readableToward(foregroundAnchor, listOf(secondaryContainer)),
            tertiary = warning.readableToward(foregroundAnchor, listOf(raised, foregroundOnAccent)),
            onTertiary = foregroundOnAccent,
            tertiaryContainer = warningContainer,
            onTertiaryContainer = text.readableToward(foregroundAnchor, listOf(warningContainer)),
            error = red.readableToward(foregroundAnchor, listOf(raised, foregroundOnAccent)),
            onError = foregroundOnAccent,
            errorContainer = errorContainer,
            onErrorContainer = text.readableToward(foregroundAnchor, listOf(errorContainer)),
            background = base,
            onBackground = text,
            surface = base,
            onSurface = text,
            surfaceBright = if (dark) raised else base.tint(Color.White, 0.16f),
            surfaceDim = if (dark) mantle else raised,
            surfaceContainerLowest = if (dark) crust else base.tint(Color.White, 0.32f),
            surfaceContainerLow = base.tint(raised, 0.20f),
            surfaceContainer = base.tint(raised, 0.48f),
            surfaceContainerHigh = base.tint(raised, 0.72f),
            surfaceContainerHighest = raised,
            surfaceVariant = raised,
            surfaceTint = accent,
            onSurfaceVariant = mutedText,
            inverseSurface = text,
            inverseOnSurface = base,
            outline = overlay2.readableToward(foregroundAnchor, listOf(raised), minimum = 3f),
            outlineVariant = overlay0,
            scrim = Color.Black,
        )
    }

    fun amoledScheme(): ColorScheme = scheme.copy(
        background = Color.Black,
        surface = Color.Black,
        surfaceDim = Color.Black,
        surfaceBright = Color.Black.tint(raised, 0.70f),
        surfaceContainerLowest = Color.Black,
        surfaceContainerLow = Color.Black.tint(raised, 0.23f),
        surfaceContainer = Color.Black.tint(raised, 0.33f),
        surfaceContainerHigh = Color.Black.tint(raised, 0.44f),
        surfaceContainerHighest = Color.Black.tint(raised, 0.57f),
        surfaceVariant = Color.Black.tint(raised, 0.57f),
        // AMOLED switches draw this border at 80% opacity on a black track.
        outlineVariant = overlay0.readableToward(Color.White, listOf(Color.Black), minimum = 3f, renderedAlpha = 0.8f),
    )
}

private fun Color.tint(toward: Color, fraction: Float): Color = toward.copy(alpha = fraction).compositeOver(this)

/** Keep the source color when readable at its rendered opacity; otherwise move toward the neutral anchor. */
private fun Color.readableToward(
    anchor: Color,
    backgrounds: List<Color>,
    minimum: Float = 4.5f,
    renderedAlpha: Float = 1f,
): Color {
    fun hasContrast(color: Color): Boolean = backgrounds.all { background ->
        val rendered = if (renderedAlpha == 1f) color else color.copy(alpha = renderedAlpha).compositeOver(background)
        val foregroundLuminance = rendered.luminance()
        val backgroundLuminance = background.luminance()
        (maxOf(foregroundLuminance, backgroundLuminance) + 0.05f) /
            (minOf(foregroundLuminance, backgroundLuminance) + 0.05f) >= minimum
    }

    if (hasContrast(this)) return this
    var low = 0f
    var high = 1f
    repeat(8) {
        val middle = (low + high) / 2f
        if (hasContrast(tint(anchor, middle))) high = middle else low = middle
    }
    return tint(anchor, high)
}

// Canonical tokens: https://github.com/catppuccin/palette/blob/main/palette.json
private val Latte = NamedPaletteColors(
    palette = AppPalette.CATPPUCCIN_LATTE,
    base = Color(0xFFEFF1F5), mantle = Color(0xFFE6E9EF), crust = Color(0xFFDCE0E8),
    surface0 = Color(0xFFCCD0DA), text = Color(0xFF4C4F69), subtext1 = Color(0xFF5C5F77),
    overlay2 = Color(0xFF7C7F93), overlay0 = Color(0xFF9CA0B0),
    accent = Color(0xFF8839EF), warning = Color(0xFFDF8E1D), red = Color(0xFFD20F39),
)

private val Frappe = NamedPaletteColors(
    palette = AppPalette.CATPPUCCIN_FRAPPE,
    base = Color(0xFF303446), mantle = Color(0xFF292C3C), crust = Color(0xFF232634),
    surface0 = Color(0xFF414559), text = Color(0xFFC6D0F5), subtext1 = Color(0xFFB5BFE2),
    overlay2 = Color(0xFF949CBB), overlay0 = Color(0xFF737994),
    accent = Color(0xFFCA9EE6), warning = Color(0xFFE5C890), red = Color(0xFFE78284),
)

private val Macchiato = NamedPaletteColors(
    palette = AppPalette.CATPPUCCIN_MACCHIATO,
    base = Color(0xFF24273A), mantle = Color(0xFF1E2030), crust = Color(0xFF181926),
    surface0 = Color(0xFF363A4F), text = Color(0xFFCAD3F5), subtext1 = Color(0xFFB8C0E0),
    overlay2 = Color(0xFF939AB7), overlay0 = Color(0xFF6E738D),
    accent = Color(0xFFC6A0F6), warning = Color(0xFFEED49F), red = Color(0xFFED8796),
)

private val Mocha = NamedPaletteColors(
    palette = AppPalette.CATPPUCCIN_MOCHA,
    base = Color(0xFF1E1E2E), mantle = Color(0xFF181825), crust = Color(0xFF11111B),
    surface0 = Color(0xFF313244), text = Color(0xFFCDD6F4), subtext1 = Color(0xFFBAC2DE),
    overlay2 = Color(0xFF9399B2), overlay0 = Color(0xFF6C7086),
    accent = Color(0xFFCBA6F7), warning = Color(0xFFF9E2AF), red = Color(0xFFF38BA8),
)

// Dracula: https://spec.draculatheme.com/
private val Dracula = NamedPaletteColors(
    palette = AppPalette.DRACULA,
    base = Color(0xFF282A36), mantle = Color(0xFF21222C), crust = Color(0xFF191A21),
    surface0 = Color(0xFF44475A), text = Color(0xFFF8F8F2), subtext1 = Color(0xFFBFC4DE),
    overlay2 = Color(0xFF6272A4), overlay0 = Color(0xFF6272A4),
    accent = Color(0xFFBD93F9), warning = Color(0xFFF1FA8C), red = Color(0xFFFF5555),
)

// Nord: https://www.nordtheme.com/docs/colors-and-palettes/
private val Nord = NamedPaletteColors(
    palette = AppPalette.NORD,
    base = Color(0xFF2E3440), mantle = Color(0xFF272C36), crust = Color(0xFF20242C),
    surface0 = Color(0xFF3B4252), text = Color(0xFFECEFF4), subtext1 = Color(0xFFD8DEE9),
    overlay2 = Color(0xFF81A1C1), overlay0 = Color(0xFF4C566A),
    accent = Color(0xFF88C0D0), warning = Color(0xFFEBCB8B), red = Color(0xFFBF616A),
)

// Solarized: https://ethanschoonover.com/solarized/
private val SolarizedLight = NamedPaletteColors(
    palette = AppPalette.SOLARIZED_LIGHT,
    base = Color(0xFFFDF6E3), mantle = Color(0xFFEEE8D5), crust = Color(0xFFEEE8D5),
    surface0 = Color(0xFFEEE8D5), text = Color(0xFF586E75), subtext1 = Color(0xFF657B83),
    overlay2 = Color(0xFF839496), overlay0 = Color(0xFF93A1A1),
    accent = Color(0xFF268BD2), warning = Color(0xFFB58900), red = Color(0xFFDC322F),
)

private val SolarizedDark = NamedPaletteColors(
    palette = AppPalette.SOLARIZED_DARK,
    base = Color(0xFF002B36), mantle = Color(0xFF00242D), crust = Color(0xFF001C24),
    surface0 = Color(0xFF073642), text = Color(0xFF93A1A1), subtext1 = Color(0xFF839496),
    overlay2 = Color(0xFF657B83), overlay0 = Color(0xFF586E75),
    accent = Color(0xFF268BD2), warning = Color(0xFFB58900), red = Color(0xFFDC322F),
)

// Gruvbox dark (medium contrast): https://github.com/morhetz/gruvbox
private val GruvboxDark = NamedPaletteColors(
    palette = AppPalette.GRUVBOX_DARK,
    base = Color(0xFF282828), mantle = Color(0xFF222222), crust = Color(0xFF1D2021),
    surface0 = Color(0xFF3C3836), text = Color(0xFFEBDBB2), subtext1 = Color(0xFFD5C4A1),
    overlay2 = Color(0xFFA89984), overlay0 = Color(0xFF928374),
    accent = Color(0xFFFE8019), warning = Color(0xFFFABD2F), red = Color(0xFFFB4934),
)

internal fun AppPalette.namedPaletteColors(): NamedPaletteColors? = when (this) {
    AppPalette.DEFAULT -> null
    AppPalette.CATPPUCCIN_LATTE -> Latte
    AppPalette.CATPPUCCIN_FRAPPE -> Frappe
    AppPalette.CATPPUCCIN_MACCHIATO -> Macchiato
    AppPalette.CATPPUCCIN_MOCHA -> Mocha
    AppPalette.DRACULA -> Dracula
    AppPalette.NORD -> Nord
    AppPalette.SOLARIZED_LIGHT -> SolarizedLight
    AppPalette.SOLARIZED_DARK -> SolarizedDark
    AppPalette.GRUVBOX_DARK -> GruvboxDark
}
