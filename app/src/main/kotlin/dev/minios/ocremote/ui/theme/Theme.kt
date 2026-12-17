package dev.minios.ocremote.ui.theme

import android.app.Activity
import android.content.Context
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import dev.minios.ocremote.domain.model.AppAccentColor
import dev.minios.ocremote.domain.model.AppPalette
import dev.minios.ocremote.domain.model.CustomTheme
import dev.minios.ocremote.domain.model.InterfaceColors
import dev.minios.ocremote.domain.model.ThemeColorRole
import dev.minios.ocremote.ui.components.LocalAmoledTheme

private val ClassicDarkColorScheme = darkColorScheme(
    primary = Color(0xFF9DA3FF),
    onPrimary = Color(0xFF1A1B4B),
    primaryContainer = Color(0xFF2D2F6E),
    onPrimaryContainer = Color(0xFFDEE0FF),
    secondary = Color(0xFFCAC3DC),
    onSecondary = Color(0xFF322E41),
    secondaryContainer = Color(0xFF494559),
    onSecondaryContainer = Color(0xFFE7DFF8),
    tertiary = Color(0xFF7DD0E1),
    onTertiary = Color(0xFF003640),
    surface = Color(0xFF121218),
    onSurface = Color(0xFFE5E1E9),
    surfaceVariant = Color(0xFF2B2B35),
    onSurfaceVariant = Color(0xFFC8C5D0),
    surfaceContainer = Color(0xFF1E1E25),
    surfaceContainerHigh = Color(0xFF262630),
    surfaceContainerHighest = Color(0xFF31313B),
    outline = Color(0xFF918F9A),
    outlineVariant = Color(0xFF47464F),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005)
)

private val ClassicLightColorScheme = lightColorScheme(
    primary = Color(0xFF4F52B8),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFE0E0FF),
    onPrimaryContainer = Color(0xFF0C0F6A),
    secondary = Color(0xFF5D5B71),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE3DFF9),
    onSecondaryContainer = Color(0xFF1A182C),
    tertiary = Color(0xFF006879),
    onTertiary = Color(0xFFFFFFFF),
    surface = Color(0xFFFCF8FF),
    onSurface = Color(0xFF1C1B22),
    surfaceVariant = Color(0xFFE5E1EC),
    onSurfaceVariant = Color(0xFF47464F),
    surfaceContainer = Color(0xFFF3EFF7),
    surfaceContainerHigh = Color(0xFFECE8F1),
    surfaceContainerHighest = Color(0xFFE6E2EB),
    outline = Color(0xFF787680),
    outlineVariant = Color(0xFFC9C5D0),
    error = Color(0xFFBA1A1A),
    onError = Color(0xFFFFFFFF)
)

/**
 * AMOLED dark color scheme — pure black surfaces for OLED battery savings.
 * Uses true black (#000000) for the main surface and very dark tones for containers,
 * ensuring cards/sheets are still visually distinguishable from the background.
 */
private fun ColorScheme.withAmoledSurfaces() = copy(
    background = Color.Black,
    surface = Color.Black,
    surfaceVariant = Color(0xFF1A1A22),
    surfaceContainer = Color(0xFF0D0D12),
    surfaceContainerLow = Color(0xFF080810),
    surfaceContainerLowest = Color.Black,
    surfaceContainerHigh = Color(0xFF141419),
    surfaceContainerHighest = Color(0xFF1C1C24)
)

private val ClassicAmoledDarkColorScheme = ClassicDarkColorScheme.withAmoledSurfaces()

private fun classicColorScheme(darkTheme: Boolean) =
    if (darkTheme) ClassicDarkColorScheme else ClassicLightColorScheme

@Composable
internal fun classicControlColors(): ColorScheme = classicColorScheme(isAppDarkTheme())

private data class ThemeBase(
    val colors: ColorScheme,
    val dark: Boolean,
    val standaloneAccentBase: ColorScheme,
    val customPalette: CustomPaletteColors?,
)

private val LocalThemeBase = compositionLocalOf<ThemeBase?> { null }

/** Theme colors before the accent override, for semantic colors that must not follow it. */
@Composable
internal fun baseThemeColors(): ColorScheme = LocalThemeBase.current?.colors ?: MaterialTheme.colorScheme

@Composable
internal fun customBubbleColors(user: Boolean): CustomBubbleColors? =
    LocalThemeBase.current?.customPalette?.let { if (user) it.outgoing else it.assistant }

/** The app's effective theme mode after resolving the user's System/Light/Dark setting. */
@Composable
internal fun isAppDarkTheme(): Boolean = LocalThemeBase.current?.dark ?: isSystemInDarkTheme()

@Composable
internal fun appThemeUsesDarkColors(mode: String): Boolean = when (mode) {
    "light" -> false
    "dark" -> true
    else -> isSystemInDarkTheme()
}

@Composable
internal fun accentSwatchColor(accentColor: AppAccentColor): Color {
    val base = LocalThemeBase.current
    val colors = base?.standaloneAccentBase ?: MaterialTheme.colorScheme
    return colors.accentPrimary(accentColor, base?.dark ?: (colors.surface.luminance() < 0.5f))
}

@Composable
internal fun paletteSwatchColor(
    palette: AppPalette,
    customTheme: CustomTheme? = null,
    amoledDark: Boolean = false,
): Color {
    val dark = isAppDarkTheme()
    val amoled = dark && amoledDark
    return remember(palette, customTheme, dark, amoled) {
        resolveInterfacePalette(InterfaceColors(palette, customTheme = customTheme), dark, amoled).scheme.primary
    }
}

internal data class ResolvedInterfacePalette(
    val base: ColorScheme,
    val scheme: ColorScheme,
    val custom: CustomPaletteColors?,
    val dark: Boolean,
    val amoled: Boolean,
)

internal fun wallpaperColorScheme(context: Context, dark: Boolean): ColorScheme? =
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) null
    else if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)

/** Shared by live rendering and the Theme builder's template importer. */
internal fun resolveInterfacePalette(
    choice: InterfaceColors,
    dark: Boolean,
    amoledDark: Boolean = false,
    wallpaper: ColorScheme? = null,
): ResolvedInterfacePalette {
    val palette = choice.palette
    val amoled = dark && amoledDark
    val explicit = choice.customTheme?.colors(dark, amoled).takeIf { wallpaper == null && palette == AppPalette.CUSTOM }
    val custom = explicit?.let { if (it.isFullPalette) it.resolveExplicitPalette() else it.resolveCustomPalette(amoled) }
    val named = if (palette == AppPalette.CUSTOM) AppPalette.OC_MINT else palette
    val namedColors = if (wallpaper == null && custom == null) named.namedPaletteColors(dark) else null
    val base = when {
        wallpaper != null -> if (amoled) wallpaper.withAmoledSurfaces() else wallpaper
        custom != null -> custom.scheme
        namedColors != null -> if (amoled) namedColors.amoledScheme() else namedColors.scheme
        amoled -> ClassicAmoledDarkColorScheme
        else -> classicColorScheme(dark)
    }
    val scheme = if (wallpaper == null && palette.supportsStandaloneAccent && choice.accentColor != AppAccentColor.DEFAULT) {
        base.withAccentColor(choice.accentColor, dark, amoled)
    } else base
    val semanticBase = if (explicit?.isFullPalette == true) {
        base.copy(
            primary = explicit[ThemeColorRole.BASE_PRIMARY].toColor(),
            tertiary = explicit[ThemeColorRole.BASE_TERTIARY].toColor(),
        )
    } else base
    return ResolvedInterfacePalette(semanticBase, scheme, custom, dark, amoled)
}

internal fun ColorScheme.standardBubbleBackground(user: Boolean, amoled: Boolean): Color = when {
    amoled -> Color.Black
    user -> primaryContainer
    else -> surfaceVariant
}

/**
 * OpenCode Material 3 Theme
 *
 * Supports:
 * - App/system light or dark mode for every palette
 * - Standalone accents on the Classic base
 * - Dynamic color on Android 12+ (Material You), overriding the manual palette and accent
 * - AMOLED pure black surfaces in the effective dark mode
 * - Edge-to-edge display
 */
@Composable
fun OpenCodeTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = false,
    amoledDark: Boolean = false,
    accentColor: AppAccentColor = AppAccentColor.DEFAULT,
    palette: AppPalette = AppPalette.DEFAULT,
    customTheme: CustomTheme? = null,
    content: @Composable () -> Unit,
) {
    val choice = InterfaceColors(palette, accentColor, customTheme)
    val wallpaper = if (dynamicColor) wallpaperColorScheme(LocalContext.current, darkTheme) else null
    val resolved = if (wallpaper == null) {
        remember(choice, darkTheme, amoledDark) {
            resolveInterfacePalette(choice, darkTheme, amoledDark)
        }
    } else resolveInterfacePalette(choice, darkTheme, amoledDark, wallpaper)
    val (baseColorScheme, colorScheme, customPalette, effectiveDark, usesAmoled) = resolved

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as Activity).window
            // Use surface color for status bar (less jarring than primary)
            window.statusBarColor = colorScheme.surface.toArgb()
            window.navigationBarColor = colorScheme.surface.toArgb()
            val insetsController = WindowCompat.getInsetsController(window, view)
            val darkSystemIcons = if (customPalette?.outgoing?.legacyStyling == true) {
                colorScheme.onSurface == Color.Black
            } else !effectiveDark
            insetsController.isAppearanceLightStatusBars = darkSystemIcons
            insetsController.isAppearanceLightNavigationBars = darkSystemIcons
        }
    }

    CompositionLocalProvider(
        LocalAmoledTheme provides usesAmoled,
        LocalThemeBase provides ThemeBase(
            colors = baseColorScheme,
            dark = effectiveDark,
            standaloneAccentBase = if (wallpaper != null) baseColorScheme else classicColorScheme(darkTheme),
            customPalette = customPalette,
        ),
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = Typography,
            content = content
        )
    }
}
