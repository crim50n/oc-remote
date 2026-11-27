package dev.minios.ocremote

import androidx.activity.ComponentActivity
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.filters.SdkSuppress
import dev.minios.ocremote.domain.model.AppAccentColor
import dev.minios.ocremote.ui.components.appDialogContainerColor
import dev.minios.ocremote.ui.components.appSelectedItemColor
import dev.minios.ocremote.ui.components.isAmoledTheme
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import dev.minios.ocremote.ui.theme.accentSwatchColor
import dev.minios.ocremote.ui.theme.baseThemeColors
import dev.minios.ocremote.ui.screens.chat.ContextUsageDetails
import dev.minios.ocremote.ui.screens.chat.ContextUsageDialog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ThemeAccentTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun normalContextUsagePaintsTheSelectedAccentAndStillWarnsAtHighUsage() {
        val used = mutableStateOf(46)
        var expected = Color.Unspecified
        compose.setContent {
            OpenCodeTheme(darkTheme = true, accentColor = AppAccentColor.TEAL) {
                val base = baseThemeColors()
                val color = when (used.value) {
                    46 -> MaterialTheme.colorScheme.primary
                    75 -> base.tertiary
                    else -> base.error
                }
                SideEffect { expected = color }
                ContextUsageDialog(ContextUsageDetails(input = used.value), 100, {})
            }
        }
        for (percent in listOf(46, 75, 95)) {
            compose.runOnIdle { used.value = percent }
            val bar = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo))
                .captureToImage().toPixelMap()
            val rtl = compose.activity.resources.configuration.layoutDirection == android.view.View.LAYOUT_DIRECTION_RTL
            val x = if (rtl) bar.width - 1 - bar.width / 5 else bar.width / 5
            assertEquals(expected.toArgb(), bar[x, bar.height / 2].toArgb())
        }
    }

    @Test
    fun manualAccentsHarmonizeSurfacesAndPreserveContrastAndSemanticRoles() {
        verifySchemes(dynamic = false)
    }

    @Test
    @SdkSuppress(minSdkVersion = 31)
    fun wallpaperOwnsTheSchemeRegardlessOfSavedManualChoice() {
        verifySchemes(dynamic = true)
    }

    private fun verifySchemes(dynamic: Boolean) {
        val mode = mutableStateOf(Mode.LIGHT)
        val accent = mutableStateOf(AppAccentColor.DEFAULT)
        lateinit var observed: ThemeValues
        compose.setContent {
            OpenCodeTheme(
                darkTheme = mode.value.dark,
                amoledDark = mode.value.amoled,
                dynamicColor = dynamic,
                accentColor = accent.value,
            ) {
                val values = ThemeValues(
                    base = baseThemeColors(),
                    active = MaterialTheme.colorScheme,
                    swatches = AppAccentColor.entries.associateWith { accentSwatchColor(it) },
                    textSelectionHandle = LocalTextSelectionColors.current.handleColor,
                    dialog = appDialogContainerColor(),
                    selected = appSelectedItemColor(),
                    amoled = isAmoledTheme(),
                )
                SideEffect { observed = values }
            }
        }

        for (variant in Mode.entries) {
            compose.runOnIdle {
                mode.value = variant
                accent.value = AppAccentColor.DEFAULT
            }
            val original = compose.runOnIdle { observed }
            assertEquals(schemeRoles(original.base), schemeRoles(original.active))
            assertEquals(original.active.primary, original.swatches[AppAccentColor.DEFAULT])
            if (dynamic) {
                val system = if (variant.dark) dynamicDarkColorScheme(compose.activity)
                else dynamicLightColorScheme(compose.activity)
                val expected = if (variant.amoled) system.copy(
                    background = Color.Black,
                    surface = Color.Black,
                    surfaceVariant = Color(0xFF1A1A22),
                    surfaceContainer = Color(0xFF0D0D12),
                    surfaceContainerLow = Color(0xFF080810),
                    surfaceContainerLowest = Color.Black,
                    surfaceContainerHigh = Color(0xFF141419),
                    surfaceContainerHighest = Color(0xFF1C1C24),
                ) else system
                assertEquals(schemeRoles(expected), schemeRoles(original.active))
            } else {
                assertEquals(variant.defaultPrimary, original.active.primary)
                assertEquals(variant.defaultSurface, original.active.surface)
            }
            if (variant.amoled) assertBlackCanvas(original)

            for (custom in AppAccentColor.entries - AppAccentColor.DEFAULT) {
                compose.runOnIdle { accent.value = custom }
                val themed = compose.runOnIdle { observed }
                val current = themed.active
                assertEquals(schemeRoles(original.active), schemeRoles(themed.base))
                assertEquals(original.swatches, themed.swatches)
                assertEquals(protectedRoles(original.active), protectedRoles(current))
                assertEquals(variant.amoled, themed.amoled)
                assertEquals(current.primary, themed.textSelectionHandle)
                if (dynamic) {
                    assertEquals(schemeRoles(original.active), schemeRoles(current))
                    assertEquals(original.dialog, themed.dialog)
                } else {
                    assertEquals(current.primary, themed.swatches[custom])
                    assertNotEquals(original.active.primary, current.primary)
                    assertManualPalette(custom, variant, original, themed)
                }
                if (variant.amoled) assertBlackCanvas(themed)

                assertContrast(current.primary, current.onPrimary)
                assertContrast(current.primaryContainer, current.onPrimaryContainer)
                assertContrast(current.primary, current.surface)
                assertContrast(current.primary, current.surfaceContainerHighest)
                assertContrast(current.primary, themed.selected.compositeOver(themed.dialog))
                assertContrast(current.inversePrimary, current.inverseSurface)
            }

            compose.runOnIdle { accent.value = AppAccentColor.DEFAULT }
            val restored = compose.runOnIdle { observed }
            assertEquals(schemeRoles(original.active), schemeRoles(restored.active))
            assertEquals(original.dialog, restored.dialog)
        }
    }

    private fun assertManualPalette(
        accent: AppAccentColor,
        mode: Mode,
        original: ThemeValues,
        themed: ThemeValues,
    ) = with(themed.active) {
        assertEquals(primary, surfaceTint)
        if (mode.amoled) {
            assertEquals(Color.Black, surfaceDim)
        } else {
            assertNotEquals(original.active.background, background)
            assertNotEquals(original.dialog, themed.dialog)
            assertAccentHue(accent, background)
            assertAccentHue(accent, surface)
            assertAccentHue(accent, themed.dialog)
        }
        assertNotEquals(original.active.surfaceContainer, surfaceContainer)
        listOf(
            primary, secondary, secondaryContainer, onSecondaryContainer, onSurface, onSurfaceVariant,
            surfaceVariant, surfaceBright, surfaceContainerLow, surfaceContainer, surfaceContainerHigh,
            surfaceContainerHighest, outline, outlineVariant, inverseSurface, inverseOnSurface, inversePrimary,
        ).forEach { assertAccentHue(accent, it) }

        val containerTiers = listOf(
            surfaceContainerLowest, surfaceContainerLow, surfaceContainer, surfaceContainerHigh, surfaceContainerHighest,
        )
        assertLuminanceIncreases(if (mode.dark) containerTiers else containerTiers.reversed())
        when (mode) {
            Mode.LIGHT -> assertLuminanceIncreases(listOf(
                surfaceDim, surfaceContainerHighest, surfaceContainerLow, surface, surfaceBright, surfaceContainerLowest,
            ))
            Mode.DARK -> assertLuminanceIncreases(listOf(
                surfaceContainerLowest, surfaceDim, surface, surfaceContainerLow, surfaceContainerHighest, surfaceBright,
            ))
            Mode.AMOLED -> assertLuminanceIncreases(listOf(surface, surfaceContainerLow, surfaceContainerHighest, surfaceBright))
        }

        assertContrast(onBackground, background)
        assertContrast(onSecondary, secondary)
        assertContrast(onSecondaryContainer, secondaryContainer)
        assertContrast(inverseOnSurface, inverseSurface)
        assertContrast(onSurfaceVariant, surfaceVariant)
        for (panel in containerTiers + listOf(surface, surfaceDim, surfaceBright)) {
            assertContrast(onSurface, panel)
            assertContrast(onSurfaceVariant, panel)
            assertContrast(secondary, panel)
            assertContrast(tertiary, panel)
            assertContrast(error, panel)
            assertContrast(outline, panel, minimum = 3f)
        }
    }

    private fun assertBlackCanvas(themed: ThemeValues) {
        assertEquals(Color.Black, themed.active.background)
        assertEquals(Color.Black, themed.active.surface)
        assertEquals(Color.Black, themed.active.surfaceContainerLowest)
        assertEquals(Color.Black, themed.dialog)
    }

    private fun assertAccentHue(accent: AppAccentColor, color: Color) {
        val matches = with(color) {
            when (accent) {
                AppAccentColor.BLUE -> blue > green && green > red
                AppAccentColor.TEAL -> green >= blue && blue > red
                AppAccentColor.ROSE -> red > blue && blue > green
                AppAccentColor.AMBER -> red > green && green > blue
                AppAccentColor.DEFAULT -> false
            }
        }
        assertTrue("$color should visibly lean toward $accent", matches)
    }

    private fun assertLuminanceIncreases(colors: List<Color>) {
        for ((darker, lighter) in colors.zipWithNext()) {
            assertTrue("$lighter should be lighter than $darker", darker.luminance() < lighter.luminance())
        }
    }

    private fun schemeRoles(scheme: ColorScheme): List<Color> = with(scheme) {
        listOf(
            primary, onPrimary, primaryContainer, onPrimaryContainer, inversePrimary,
            secondary, onSecondary, secondaryContainer, onSecondaryContainer,
            background, onBackground, surface, onSurface, surfaceVariant, onSurfaceVariant,
            surfaceTint, inverseSurface, inverseOnSurface, outline, outlineVariant,
            surfaceBright, surfaceDim, surfaceContainer, surfaceContainerHigh, surfaceContainerHighest,
            surfaceContainerLow, surfaceContainerLowest,
        ) + protectedRoles(this)
    }

    private fun protectedRoles(scheme: ColorScheme): List<Color> = with(scheme) {
        listOf(
            tertiary, onTertiary, tertiaryContainer, onTertiaryContainer,
            error, onError, errorContainer, onErrorContainer, scrim,
        )
    }

    private fun assertContrast(foreground: Color, background: Color, minimum: Float = 4.5f) {
        val lighter = maxOf(foreground.luminance(), background.luminance())
        val darker = minOf(foreground.luminance(), background.luminance())
        val ratio = (lighter + 0.05f) / (darker + 0.05f)
        assertTrue("Contrast $ratio: $foreground on $background (minimum $minimum)", ratio >= minimum)
    }

    private enum class Mode(val dark: Boolean, val amoled: Boolean, val defaultPrimary: Color, val defaultSurface: Color) {
        LIGHT(false, false, Color(0xFF4F52B8), Color(0xFFFCF8FF)),
        DARK(true, false, Color(0xFF9DA3FF), Color(0xFF121218)),
        AMOLED(true, true, Color(0xFF9DA3FF), Color.Black),
    }

    private data class ThemeValues(
        val base: ColorScheme,
        val active: ColorScheme,
        val swatches: Map<AppAccentColor, Color>,
        val textSelectionHandle: Color,
        val dialog: Color,
        val selected: Color,
        val amoled: Boolean,
    )
}
