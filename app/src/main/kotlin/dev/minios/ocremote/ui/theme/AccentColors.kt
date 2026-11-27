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

private data class AccentPalette(val light: AccentRoles, val dark: AccentRoles)

private val accentPalettes = mapOf(
    AppAccentColor.BLUE to AccentPalette(
        light = AccentRoles(Color(0xFF214B92), Color.White, Color(0xFFD6E3FF), Color(0xFF001946)),
        dark = AccentRoles(Color(0xFFA9C7FF), Color(0xFF002D69), Color(0xFF153E7D), Color(0xFFD6E3FF)),
    ),
    AppAccentColor.TEAL to AccentPalette(
        light = AccentRoles(Color(0xFF005349), Color.White, Color(0xFFA2F2E3), Color(0xFF00201A)),
        dark = AccentRoles(Color(0xFF78D7C7), Color(0xFF00372E), Color(0xFF004D41), Color(0xFFA2F2E3)),
    ),
    AppAccentColor.ROSE to AccentPalette(
        light = AccentRoles(Color(0xFF8A244A), Color.White, Color(0xFFFFD9E3), Color(0xFF3E001D)),
        dark = AccentRoles(Color(0xFFFFB1C8), Color(0xFF5B1030), Color(0xFF772042), Color(0xFFFFD9E3)),
    ),
    AppAccentColor.AMBER to AccentPalette(
        light = AccentRoles(Color(0xFF704600), Color.White, Color(0xFFFFDDB3), Color(0xFF2A1700)),
        dark = AccentRoles(Color(0xFFFFC66D), Color(0xFF472A00), Color(0xFF613D00), Color(0xFFFFDDB3)),
    ),
)

internal fun ColorScheme.accentPrimary(accentColor: AppAccentColor, darkTheme: Boolean): Color {
    val palette = accentPalettes[accentColor] ?: return primary
    return if (darkTheme) palette.dark.primary else palette.light.primary
}

/** Overlay accent roles without regenerating the scheme or its neutral surface tint. */
internal fun ColorScheme.withAccentColor(accentColor: AppAccentColor, darkTheme: Boolean): ColorScheme {
    val palette = accentPalettes[accentColor] ?: return this
    val roles = if (darkTheme) palette.dark else palette.light
    return copy(
        primary = roles.primary,
        onPrimary = roles.onPrimary,
        primaryContainer = roles.container,
        onPrimaryContainer = roles.onContainer,
        inversePrimary = if (darkTheme) palette.light.primary else palette.dark.primary,
    )
}
