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
                val scheme = MaterialTheme.colorScheme
                val color = when (used.value) {
                    46 -> scheme.primary
                    75 -> scheme.tertiary
                    else -> scheme.error
                }
                SideEffect { expected = color }
                ContextUsageDialog(ContextUsageDetails(input = used.value), 100, {})
            }
        }
        for (percent in listOf(46, 75, 95)) {
            compose.runOnIdle { used.value = percent }
            val bar = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo))
                .captureToImage().toPixelMap()
            assertEquals(expected.toArgb(), bar[bar.width / 5, bar.height / 2].toArgb())
        }
    }

    @Test
    fun everyAccentPreservesNeutralAndSemanticRolesAndHasReadableCompanions() {
        verifySchemes(dynamic = false)
    }

    @Test
    @SdkSuppress(minSdkVersion = 31)
    fun wallpaperOwnsAllAccentRolesRegardlessOfSavedManualChoice() {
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
                    defaultSwatch = accentSwatchColor(AppAccentColor.DEFAULT),
                    currentSwatch = accentSwatchColor(accent.value),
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
            if (dynamic) {
                val system = if (variant.dark) dynamicDarkColorScheme(compose.activity)
                else dynamicLightColorScheme(compose.activity)
                assertEquals(system.primary, original.active.primary)
                assertEquals(system.onSurface, original.active.onSurface)
                if (!variant.amoled) assertEquals(neutralAndSemantic(system), neutralAndSemantic(original.active))
            }
            if (variant.amoled) {
                assertEquals(Color.Black, original.active.background)
                assertEquals(Color.Black, original.active.surface)
                assertEquals(Color.Black, original.dialog)
            }

            val primaryColors = mutableSetOf<Color>()
            for (custom in AppAccentColor.entries.filter { it != AppAccentColor.DEFAULT }) {
                compose.runOnIdle { accent.value = custom }
                val themed = compose.runOnIdle { observed }
                val current = themed.active
                assertEquals(neutralAndSemantic(original.active), neutralAndSemantic(current))
                assertEquals(original.active.primary, themed.base.primary)
                assertEquals(original.active.primary, themed.defaultSwatch)
                assertEquals(original.dialog, themed.dialog)
                assertEquals(variant.amoled, themed.amoled)
                assertEquals(current.primary, themed.textSelectionHandle)
                if (dynamic) {
                    assertEquals(accentRoles(original.active), accentRoles(current))
                } else {
                    assertEquals(current.primary, themed.currentSwatch)
                    assertNotEquals(original.active.primary, current.primary)
                    assertTrue(primaryColors.add(current.primary))
                }
                assertContrast(current.primary, current.onPrimary)
                assertContrast(current.primaryContainer, current.onPrimaryContainer)
                assertContrast(current.primary, current.surface)
                assertContrast(current.primary, current.surfaceContainerHighest)
                assertContrast(current.primary, themed.selected.compositeOver(themed.dialog))
                assertContrast(current.inversePrimary, current.inverseSurface)
            }

            compose.runOnIdle { accent.value = AppAccentColor.DEFAULT }
            val restored = compose.runOnIdle { observed }
            assertEquals(accentRoles(original.active), accentRoles(restored.active))
        }
    }

    private fun neutralAndSemantic(scheme: ColorScheme): List<Color> = with(scheme) {
        listOf(
            background, onBackground, surface, onSurface, surfaceVariant, onSurfaceVariant,
            surfaceTint, inverseSurface, inverseOnSurface, outline, outlineVariant, scrim,
            surfaceBright, surfaceDim, surfaceContainer, surfaceContainerHigh, surfaceContainerHighest,
            surfaceContainerLow, surfaceContainerLowest,
            secondary, onSecondary, secondaryContainer, onSecondaryContainer,
            tertiary, onTertiary, tertiaryContainer, onTertiaryContainer,
            error, onError, errorContainer, onErrorContainer,
        )
    }

    private fun accentRoles(scheme: ColorScheme): List<Color> = with(scheme) {
        listOf(primary, onPrimary, primaryContainer, onPrimaryContainer, inversePrimary)
    }

    private fun assertContrast(foreground: Color, background: Color) {
        val lighter = maxOf(foreground.luminance(), background.luminance())
        val darker = minOf(foreground.luminance(), background.luminance())
        val ratio = (lighter + 0.05f) / (darker + 0.05f)
        assertTrue("Contrast $ratio: $foreground on $background", ratio >= 4.5f)
    }

    private enum class Mode(val dark: Boolean, val amoled: Boolean) {
        LIGHT(false, false), DARK(true, false), AMOLED(true, true),
    }

    private data class ThemeValues(
        val base: ColorScheme,
        val active: ColorScheme,
        val defaultSwatch: Color,
        val currentSwatch: Color,
        val textSelectionHandle: Color,
        val dialog: Color,
        val selected: Color,
        val amoled: Boolean,
    )
}
