package dev.minios.ocremote.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import dev.minios.ocremote.domain.model.AppAccentColor

private data class AccentRoles(
    val primary: Color,
    val onPrimary: Color,
    val container: Color,
    val onContainer: Color,
)

private data class AccentPalette(
    val hue: Float,
    val light: AccentRoles,
    val dark: AccentRoles,
) {
    fun primaryRoles(darkTheme: Boolean): AccentRoles = if (darkTheme) dark else light

    // Low chroma for large surfaces and text. Keep secondary roles a little more colorful.
    fun neutral(lightness: Float): Color = Color.hsl(hue, 0.20f, lightness)
    fun secondary(lightness: Float): Color = Color.hsl(hue, 0.33f, lightness)
}

private val accentPalettes = mapOf(
    AppAccentColor.BLUE to AccentPalette(
        hue = 218f,
        light = AccentRoles(Color(0xFF214B92), Color.White, Color(0xFFD6E3FF), Color(0xFF001946)),
        dark = AccentRoles(Color(0xFFA9C7FF), Color(0xFF002D69), Color(0xFF153E7D), Color(0xFFD6E3FF)),
    ),
    AppAccentColor.TEAL to AccentPalette(
        hue = 167f,
        light = AccentRoles(Color(0xFF005349), Color.White, Color(0xFFA2F2E3), Color(0xFF00201A)),
        dark = AccentRoles(Color(0xFF78D7C7), Color(0xFF00372E), Color(0xFF004D41), Color(0xFFA2F2E3)),
    ),
    AppAccentColor.ROSE to AccentPalette(
        hue = 340f,
        light = AccentRoles(Color(0xFF8A244A), Color.White, Color(0xFFFFD9E3), Color(0xFF3E001D)),
        dark = AccentRoles(Color(0xFFFFB1C8), Color(0xFF5B1030), Color(0xFF772042), Color(0xFFFFD9E3)),
    ),
    AppAccentColor.AMBER to AccentPalette(
        hue = 36f,
        light = AccentRoles(Color(0xFF704600), Color.White, Color(0xFFFFDDB3), Color(0xFF2A1700)),
        dark = AccentRoles(Color(0xFFFFC66D), Color(0xFF472A00), Color(0xFF613D00), Color(0xFFFFDDB3)),
    ),
    AppAccentColor.PURPLE to AccentPalette(
        hue = 272f,
        light = AccentRoles(Color(0xFF5E2B91), Color.White, Color(0xFFF0DBFF), Color(0xFF2E0753)),
        dark = AccentRoles(Color(0xFFDDBBFF), Color(0xFF3F176F), Color(0xFF58298C), Color(0xFFF0DBFF)),
    ),
    AppAccentColor.GREEN to AccentPalette(
        hue = 110f,
        light = AccentRoles(Color(0xFF2C5421), Color.White, Color(0xFFD8F0C8), Color(0xFF12270A)),
        dark = AccentRoles(Color(0xFFB5DAA4), Color(0xFF17350E), Color(0xFF2B4B20), Color(0xFFD8F0C8)),
    ),
)

private data class SurfaceTones(
    val base: Float,
    val dim: Float,
    val bright: Float,
    val lowest: Float,
    val low: Float,
    val container: Float,
    val high: Float,
    val highest: Float,
    val variant: Float,
)

// Fixed tone steps keep elevation consistent across hues. AMOLED starts at pure black,
// but its raised surfaces retain enough color to distinguish panels from the canvas.
private val lightTones = SurfaceTones(
    base = 0.975f, dim = 0.869f, bright = 0.985f,
    lowest = 0.995f, low = 0.954f, container = 0.934f, high = 0.910f, highest = 0.884f,
    variant = 0.880f,
)
private val darkTones = SurfaceTones(
    base = 0.078f, dim = 0.065f, bright = 0.235f,
    lowest = 0.052f, low = 0.103f, container = 0.135f, high = 0.169f, highest = 0.201f,
    variant = 0.177f,
)
private val amoledTones = SurfaceTones(
    base = 0f, dim = 0f, bright = 0.152f,
    lowest = 0f, low = 0.034f, container = 0.056f, high = 0.082f, highest = 0.114f,
    variant = 0.127f,
)

/** Swatches preview the action color, not the palette's background tint. */
internal fun ColorScheme.accentPrimary(accentColor: AppAccentColor, darkTheme: Boolean): Color =
    accentPalettes[accentColor]?.primaryRoles(darkTheme)?.primary ?: primary

/** Harmonize the non-semantic roles while retaining the base warning and error colors. */
internal fun ColorScheme.withAccentColor(
    accentColor: AppAccentColor,
    darkTheme: Boolean,
    amoledDark: Boolean,
): ColorScheme {
    val palette = accentPalettes[accentColor] ?: return this
    val roles = palette.primaryRoles(darkTheme)
    val tones = when {
        !darkTheme -> lightTones
        amoledDark -> amoledTones
        else -> darkTones
    }
    val surface = palette.neutral(tones.base)
    val onSurface = palette.neutral(if (darkTheme) 0.91f else 0.11f)
    return copy(
        primary = roles.primary,
        onPrimary = roles.onPrimary,
        primaryContainer = roles.container,
        onPrimaryContainer = roles.onContainer,
        inversePrimary = palette.primaryRoles(!darkTheme).primary,
        secondary = palette.secondary(if (darkTheme) 0.76f else 0.31f),
        onSecondary = if (darkTheme) palette.secondary(0.17f) else Color.White,
        secondaryContainer = palette.secondary(if (darkTheme) 0.285f else 0.88f),
        onSecondaryContainer = palette.secondary(if (darkTheme) 0.90f else 0.15f),
        background = surface,
        onBackground = onSurface,
        surface = surface,
        onSurface = onSurface,
        surfaceVariant = palette.neutral(tones.variant),
        onSurfaceVariant = palette.neutral(if (darkTheme) 0.77f else 0.29f),
        surfaceDim = palette.neutral(tones.dim),
        surfaceBright = palette.neutral(tones.bright),
        surfaceContainerLowest = palette.neutral(tones.lowest),
        surfaceContainerLow = palette.neutral(tones.low),
        surfaceContainer = palette.neutral(tones.container),
        surfaceContainerHigh = palette.neutral(tones.high),
        surfaceContainerHighest = palette.neutral(tones.highest),
        surfaceTint = roles.primary,
        inverseSurface = palette.neutral(if (darkTheme) 0.90f else 0.18f),
        inverseOnSurface = palette.neutral(if (darkTheme) 0.15f else 0.94f),
        outline = palette.neutral(if (darkTheme) 0.61f else 0.43f),
        outlineVariant = palette.neutral(if (darkTheme) 0.37f else 0.75f),
    )
}
