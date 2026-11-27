package dev.minios.ocremote.ui.theme

import android.app.Activity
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
import dev.minios.ocremote.ui.components.LocalAmoledTheme

private val DarkColorScheme = darkColorScheme(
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

private val LightColorScheme = lightColorScheme(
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

private val AmoledDarkColorScheme = DarkColorScheme.withAmoledSurfaces()

private data class ThemeBase(
    val colors: ColorScheme,
    val dark: Boolean,
    val standaloneAccentBase: ColorScheme,
    val standaloneAccentDark: Boolean,
)

private val LocalThemeBase = compositionLocalOf<ThemeBase?> { null }

/** Theme colors before the accent override, for semantic colors that must not follow it. */
@Composable
internal fun baseThemeColors(): ColorScheme = LocalThemeBase.current?.colors ?: MaterialTheme.colorScheme

/** Effective theme mode, including a manual palette's fixed light/dark choice. */
@Composable
internal fun isAppDarkTheme(): Boolean = LocalThemeBase.current?.dark ?: isSystemInDarkTheme()

@Composable
internal fun accentSwatchColor(accentColor: AppAccentColor): Color {
    val base = LocalThemeBase.current
    val colors = base?.standaloneAccentBase ?: MaterialTheme.colorScheme
    return colors.accentPrimary(accentColor, base?.standaloneAccentDark ?: (colors.surface.luminance() < 0.5f))
}

@Composable
internal fun paletteSwatchColor(palette: AppPalette): Color =
    palette.namedPaletteColors()?.scheme?.primary ?: accentSwatchColor(AppAccentColor.DEFAULT)

/**
 * OpenCode Material 3 Theme
 * 
 * Supports:
 * - App/system light or dark mode in the default palette
 * - Fixed named palettes with their own light/dark mode, replacing any standalone accent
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
    content: @Composable () -> Unit,
) {
    val usesWallpaper = dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    val namedPalette = if (usesWallpaper) null else palette.namedPaletteColors()
    val effectiveDark = if (usesWallpaper) darkTheme else palette.isDark ?: darkTheme
    val usesAmoled = effectiveDark && amoledDark
    val baseColorScheme = when {
        usesWallpaper -> {
            val context = LocalContext.current
            val scheme = if (effectiveDark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
            if (usesAmoled) scheme.withAmoledSurfaces() else scheme
        }
        namedPalette != null -> if (usesAmoled) {
            remember(namedPalette) { namedPalette.amoledScheme() }
        } else {
            namedPalette.scheme
        }
        usesAmoled -> AmoledDarkColorScheme
        effectiveDark -> DarkColorScheme
        else -> LightColorScheme
    }
    val colorScheme = when {
        usesWallpaper || namedPalette != null || accentColor == AppAccentColor.DEFAULT -> baseColorScheme
        else -> remember(baseColorScheme, accentColor, effectiveDark, usesAmoled) {
            baseColorScheme.withAccentColor(accentColor, effectiveDark, usesAmoled)
        }
    }

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as Activity).window
            // Use surface color for status bar (less jarring than primary)
            window.statusBarColor = colorScheme.surface.toArgb()
            window.navigationBarColor = colorScheme.surface.toArgb()
            val insetsController = WindowCompat.getInsetsController(window, view)
            insetsController.isAppearanceLightStatusBars = !effectiveDark
            insetsController.isAppearanceLightNavigationBars = !effectiveDark
        }
    }

    CompositionLocalProvider(
        LocalAmoledTheme provides usesAmoled,
        LocalThemeBase provides ThemeBase(
            colors = baseColorScheme,
            dark = effectiveDark,
            standaloneAccentBase = when {
                namedPalette == null -> baseColorScheme
                darkTheme -> DarkColorScheme
                else -> LightColorScheme
            },
            standaloneAccentDark = darkTheme,
        ),
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = Typography,
            content = content
        )
    }
}
