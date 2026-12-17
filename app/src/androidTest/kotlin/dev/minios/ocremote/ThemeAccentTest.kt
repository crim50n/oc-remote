package dev.minios.ocremote

import android.content.res.Configuration
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.view.WindowCompat
import androidx.test.filters.SdkSuppress
import dev.minios.ocremote.domain.model.AppAccentColor
import dev.minios.ocremote.domain.model.AppPalette
import dev.minios.ocremote.domain.model.CustomTheme
import dev.minios.ocremote.domain.model.CustomThemeColors
import dev.minios.ocremote.domain.model.ThemeRgb
import dev.minios.ocremote.ui.components.appDialogContainerColor
import dev.minios.ocremote.ui.components.appSelectedItemColor
import dev.minios.ocremote.ui.components.isAmoledTheme
import dev.minios.ocremote.ui.screens.chat.ContextUsageDetails
import dev.minios.ocremote.ui.screens.chat.ContextUsageDialog
import dev.minios.ocremote.ui.screens.chat.conversationBubbleColor
import dev.minios.ocremote.ui.screens.chat.conversationBubbleTextColor
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import dev.minios.ocremote.ui.theme.accentSwatchColor
import dev.minios.ocremote.ui.theme.appThemeUsesDarkColors
import dev.minios.ocremote.ui.theme.baseThemeColors
import dev.minios.ocremote.ui.theme.classicControlColors
import dev.minios.ocremote.ui.theme.isAppDarkTheme
import dev.minios.ocremote.ui.theme.paletteSwatchColor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ThemeAccentTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun customCanvasAndBubblesFollowLightDarkWhileStopAndOverridesKeepTheirSemantics() {
        val custom = CustomTheme(
            CustomThemeColors(ThemeRgb(0x170039), ThemeRgb(0xFFF9F1), ThemeRgb(0x5D076A), ThemeRgb(0xF5AE23)),
            CustomThemeColors(ThemeRgb(0xFFA755), ThemeRgb(0x120915), ThemeRgb(0xE0D3FF), ThemeRgb(0x2A3F19)),
        )
        val dark = mutableStateOf(false)
        val amoled = mutableStateOf(false)
        val dynamic = mutableStateOf(false)
        var observed = emptyList<Color>()
        compose.setContent {
            OpenCodeTheme(darkTheme = dark.value, dynamicColor = dynamic.value, amoledDark = amoled.value,
                palette = AppPalette.CUSTOM, customTheme = custom) {
                val values = listOf(
                    MaterialTheme.colorScheme.surface,
                    conversationBubbleColor(true), conversationBubbleColor(false),
                    conversationBubbleTextColor(true), conversationBubbleTextColor(false),
                    classicControlColors().primary,
                )
                SideEffect { observed = values }
            }
        }
        compose.runOnIdle {
            assertEquals(listOf(Color(0xFFFFF9F1), Color(0xFF5D076A), Color(0xFFF5AE23),
                Color.White, Color.Black, Color(0xFF4F52B8)), observed)
            dark.value = true
        }
        compose.runOnIdle {
            assertEquals(listOf(Color(0xFF120915), Color(0xFFE0D3FF), Color(0xFF2A3F19),
                Color.Black, Color.White, Color(0xFF9DA3FF)), observed)
            amoled.value = true
        }
        compose.runOnIdle {
            assertEquals(listOf(Color.Black, Color.Black, Color.Black, Color.White, Color.White,
                Color(0xFF9DA3FF)), observed)
            amoled.value = false
            dynamic.value = true
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) compose.runOnIdle {
            val wallpaper = dynamicDarkColorScheme(compose.activity)
            assertEquals(wallpaper.surface, observed[0])
            assertEquals(wallpaper.primaryContainer, observed[1])
            assertEquals(wallpaper.surfaceVariant, observed[2])
            assertEquals(Color(0xFF9DA3FF), observed.last())
        }
    }

    @Test fun normalContextUsagePaintsTheSelectedAccentAndStillWarnsAtHighUsage() {
        val used = mutableStateOf(46)
        var expected = Color.Unspecified
        compose.setContent {
            OpenCodeTheme(darkTheme = true, palette = AppPalette.CLASSIC, accentColor = AppAccentColor.TEAL) {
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

    @Test
    fun mintAndClassicFollowExplicitAndSystemModeWithCorrectSwatchesAndAmoled() {
        val mode = mutableStateOf("system")
        val systemDark = mutableStateOf(false)
        val amoled = mutableStateOf(false)
        val showClassic = mutableStateOf(false)
        lateinit var observed: ThemeValues
        compose.setContent {
            val configuration = Configuration(LocalConfiguration.current).apply {
                val nightMode = if (systemDark.value) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
                uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or nightMode
            }
            CompositionLocalProvider(LocalConfiguration provides configuration) {
                val dark = appThemeUsesDarkColors(mode.value)
                val content: @Composable () -> Unit = {
                    val values = readThemeValues()
                    SideEffect { observed = values }
                }
                if (showClassic.value) {
                    OpenCodeTheme(
                        darkTheme = dark,
                        amoledDark = amoled.value,
                        palette = AppPalette.CLASSIC,
                        content = content,
                    )
                } else {
                    // The implicit palette must also reject a stale standalone accent.
                    OpenCodeTheme(
                        darkTheme = dark,
                        amoledDark = amoled.value,
                        accentColor = AppAccentColor.GREEN,
                        content = content,
                    )
                }
            }
        }

        for (requestedMode in listOf("system", "light", "dark")) {
            for (requestedSystemDark in listOf(false, true)) {
                val expectedDark = requestedMode == "dark" || (requestedMode == "system" && requestedSystemDark)
                val mintPrimary = if (expectedDark) Color(0xFF87EDD4) else Color(0xFF006454)
                val mintSurface = if (expectedDark) Color(0xFF07110F) else Color(0xFFF3F2EC)
                val classic = if (expectedDark) Mode.DARK else Mode.LIGHT
                compose.runOnIdle {
                    mode.value = requestedMode
                    systemDark.value = requestedSystemDark
                    showClassic.value = false
                }
                compose.runOnIdle {
                    assertEquals(expectedDark, observed.dark)
                    assertSystemBars(dark = expectedDark)
                    assertEquals(mintPrimary, observed.active.primary)
                    assertEquals(mintSurface, observed.active.surface)
                    assertEquals(mintSurface, observed.active.background)
                    assertEquals(schemeRoles(observed.base), schemeRoles(observed.active))
                    assertEquals(mintPrimary, observed.paletteSwatches[AppPalette.OC_MINT])
                    assertEquals(classic.defaultPrimary, observed.paletteSwatches[AppPalette.CLASSIC])
                    if (!expectedDark) {
                        assertEquals(Color(0xFFBCD6C9), observed.active.primaryContainer)
                        assertEquals(Color(0xFF07110F), observed.active.onPrimaryContainer)
                    }
                    assertNamedControlContrast(observed)
                }
                compose.runOnIdle { showClassic.value = true }
                compose.runOnIdle {
                    assertEquals(expectedDark, observed.dark)
                    assertSystemBars(dark = expectedDark)
                    assertEquals(classic.defaultPrimary, observed.active.primary)
                    assertEquals(classic.defaultSurface, observed.active.surface)
                    assertEquals(mintPrimary, observed.paletteSwatches[AppPalette.OC_MINT])
                }
            }
        }

        compose.runOnIdle { amoled.value = true }
        compose.runOnIdle { assertBlackCanvas(observed) }
        compose.runOnIdle { showClassic.value = false }
        compose.runOnIdle {
            assertBlackCanvas(observed)
            assertEquals(Color(0xFF87EDD4), observed.active.primary)
            assertNamedControlContrast(observed)
        }
        compose.runOnIdle { mode.value = "light" }
        compose.runOnIdle {
            assertEquals(false, observed.amoled)
            assertEquals(Color(0xFFF3F2EC), observed.active.surface)
        }
    }

    @Test
    fun mintMonoFollowsModeWithoutLosingMessageSurfaces() {
        val dark = mutableStateOf(false)
        lateinit var observed: ThemeValues
        compose.setContent {
            OpenCodeTheme(darkTheme = dark.value, palette = AppPalette.OC_MINT_MONO) {
                val values = readThemeValues()
                SideEffect { observed = values }
            }
        }
        for (night in listOf(false, true)) {
            compose.runOnIdle { dark.value = night }
            compose.runOnIdle {
                assertEquals(if (night) Color.Black else Color.White, observed.active.background)
                assertEquals(observed.active.background, observed.active.surface)
                assertTrue(observed.active.surfaceVariant != observed.active.background)
                assertTrue(observed.active.primaryContainer != observed.active.surfaceVariant)
                assertNamedControlContrast(observed)
            }
        }
    }

    @Test
    fun namedPalettesKeepTheirOriginalColorsAndIgnoreStandaloneAccentChoices() {
        val dark = mutableStateOf(false)
        val amoled = mutableStateOf(false)
        val palette = mutableStateOf(AppPalette.CLASSIC)
        val accent = mutableStateOf(AppAccentColor.DEFAULT)
        lateinit var observed: ThemeValues
        compose.setContent {
            OpenCodeTheme(
                darkTheme = dark.value,
                amoledDark = amoled.value,
                palette = palette.value,
                accentColor = accent.value,
            ) {
                val values = readThemeValues()
                SideEffect { observed = values }
            }
        }

        for (flavor in NamedFlavor.entries) {
            compose.runOnIdle {
                palette.value = AppPalette.CLASSIC
                dark.value = flavor.dark
                amoled.value = false
                accent.value = AppAccentColor.DEFAULT
            }
            val standaloneSwatches = compose.runOnIdle { observed.swatches }
            compose.runOnIdle { palette.value = flavor.palette }
            val baseline = compose.runOnIdle {
                assertSystemBars(dark = flavor.dark)
                observed
            }
            assertEquals(flavor.dark, baseline.dark)
            assertEquals(flavor.base, baseline.active.surface)
            assertEquals(flavor.base, baseline.active.background)
            assertEquals(flavor.text, baseline.active.onSurface)
            assertEquals(flavor.accent, baseline.active.surfaceTint)
            if (flavor.canonicalPrimary) {
                assertEquals(flavor.accent, baseline.active.primary)
            } else {
                assertAccentHue(AppAccentColor.BLUE, baseline.active.primary)
            }
            assertEquals(baseline.active.primary, baseline.paletteSwatches[flavor.palette])
            assertEquals(standaloneSwatches, baseline.swatches)
            assertEquals(baseline.swatches[AppAccentColor.DEFAULT], baseline.paletteSwatches[AppPalette.CLASSIC])
            assertEquals(schemeRoles(baseline.active), schemeRoles(baseline.base))
            assertNamedControlContrast(baseline)

            for (choice in listOf(AppAccentColor.GREEN, AppAccentColor.PURPLE)) {
                compose.runOnIdle { accent.value = choice }
                val themed = compose.runOnIdle { observed }
                assertEquals(schemeRoles(baseline.base), schemeRoles(themed.base))
                assertEquals(schemeRoles(baseline.active), schemeRoles(themed.active))
                assertEquals(standaloneSwatches, themed.swatches)
                assertEquals(baseline.paletteSwatches, themed.paletteSwatches)
                assertNotEquals(themed.swatches[choice], themed.active.primary)
                assertEquals(themed.active.primary, themed.textSelectionHandle)
            }

            // Same palette, opposite mode; the swatch and status bar follow it.
            compose.runOnIdle { dark.value = !flavor.dark }
            compose.runOnIdle {
                assertEquals(!flavor.dark, observed.dark)
                assertSystemBars(dark = !flavor.dark)
                assertNotEquals(baseline.active.surface, observed.active.surface)
                assertEquals(observed.active.primary, observed.paletteSwatches[flavor.palette])
                assertNotEquals(standaloneSwatches, observed.swatches)
                assertNamedControlContrast(observed)
            }
            compose.runOnIdle { dark.value = true }
            val darkBaseline = compose.runOnIdle { observed }
            compose.runOnIdle { amoled.value = true }
            val withAmoled = compose.runOnIdle {
                assertSystemBars(dark = true)
                observed
            }
            assertTrue(withAmoled.amoled)
            assertEquals(darkBaseline.active.primary, withAmoled.base.primary)
            assertEquals(darkBaseline.active.primary, withAmoled.active.primary)
            assertEquals(darkBaseline.active.onSurface, withAmoled.active.onSurface)
            assertEquals(withAmoled.base.error, withAmoled.active.error)
            assertEquals(withAmoled.base.tertiary, withAmoled.active.tertiary)
            assertBlackCanvas(withAmoled)
            assertEquals(Color.Black, withAmoled.active.surfaceDim)
            assertLuminanceIncreases(listOf(
                withAmoled.active.surface,
                withAmoled.active.surfaceContainerLow,
                withAmoled.active.surfaceContainer,
                withAmoled.active.surfaceContainerHigh,
                withAmoled.active.surfaceContainerHighest,
            ))
            assertNamedControlContrast(withAmoled)
        }

        compose.runOnIdle {
            palette.value = AppPalette.CLASSIC
            dark.value = false
            accent.value = AppAccentColor.GREEN
        }
        compose.runOnIdle {
            assertEquals(observed.swatches[AppAccentColor.GREEN], observed.active.primary)
            assertEquals(Mode.LIGHT.defaultSurface, observed.base.surface)
        }
        compose.runOnIdle { accent.value = AppAccentColor.DEFAULT }
        compose.runOnIdle {
            assertSystemBars(dark = false)
            assertEquals(Mode.LIGHT.defaultSurface, observed.active.surface)
            assertEquals(Mode.LIGHT.defaultPrimary, observed.active.primary)
        }
    }

    @Test
    fun everyPaletteFollowsExplicitAndSystemModeChangesWithoutChangingTheSelection() {
        val mode = mutableStateOf("system")
        val systemDark = mutableStateOf(false)
        val amoled = mutableStateOf(false)
        val palette = mutableStateOf(AppPalette.OC_MINT)
        val custom = CustomTheme(
            CustomThemeColors(ThemeRgb(0x170039), ThemeRgb(0xFFF9F1), ThemeRgb(0x5D076A), ThemeRgb(0xF5AE23)),
            CustomThemeColors(ThemeRgb(0xFFA755), ThemeRgb(0x120915), ThemeRgb(0xE0D3FF), ThemeRgb(0x2A3F19)),
        )
        val surfaces = mapOf(
            AppPalette.OC_MINT to (0xFFF3F2EC to 0xFF07110F),
            AppPalette.OC_MINT_MONO to (0xFFFFFFFF to 0xFF000000),
            AppPalette.CUSTOM to (0xFFFFF9F1 to 0xFF120915),
            AppPalette.CLASSIC to (0xFFFCF8FF to 0xFF121218),
            AppPalette.CATPPUCCIN_LATTE to (0xFFEFF1F5 to 0xFF1E1E2E),
            AppPalette.CATPPUCCIN_FRAPPE to (0xFFEFF1F5 to 0xFF303446),
            AppPalette.CATPPUCCIN_MACCHIATO to (0xFFEFF1F5 to 0xFF24273A),
            AppPalette.CATPPUCCIN_MOCHA to (0xFFEFF1F5 to 0xFF1E1E2E),
            AppPalette.DRACULA to (0xFFF9F9F4 to 0xFF282A36),
            AppPalette.NORD to (0xFFECEFF4 to 0xFF2E3440),
            AppPalette.SOLARIZED_LIGHT to (0xFFFDF6E3 to 0xFF002B36),
            AppPalette.SOLARIZED_DARK to (0xFFFDF6E3 to 0xFF002B36),
            AppPalette.GRUVBOX_DARK to (0xFFFBF1C7 to 0xFF282828),
        )
        lateinit var observed: ThemeValues
        var pickerSwatch = Color.Unspecified
        compose.setContent {
            val configuration = Configuration(LocalConfiguration.current).apply {
                val nightMode = if (systemDark.value) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
                uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or nightMode
            }
            CompositionLocalProvider(LocalConfiguration provides configuration) {
                val selected = palette.value
                val savedTheme = custom.takeIf { selected == AppPalette.CUSTOM }
                OpenCodeTheme(
                    darkTheme = appThemeUsesDarkColors(mode.value),
                    amoledDark = amoled.value,
                    palette = selected,
                    customTheme = savedTheme,
                ) {
                    val values = readThemeValues()
                    val swatch = paletteSwatchColor(selected, savedTheme, amoled.value)
                    SideEffect {
                        observed = values
                        pickerSwatch = swatch
                    }
                }
            }
        }

        for (selected in AppPalette.entries) {
            compose.runOnIdle { palette.value = selected }
            val (lightSurface, darkSurface) = surfaces.getValue(selected)
            for ((preference, systemNight, effectiveNight) in listOf(
                Triple("system", false, false),
                Triple("system", true, true),
                Triple("light", true, false),
                Triple("dark", false, true),
            )) {
                for (enableAmoled in listOf(false, true)) {
                    compose.runOnIdle {
                        mode.value = preference
                        systemDark.value = systemNight
                        amoled.value = enableAmoled
                    }
                    compose.runOnIdle {
                        val black = enableAmoled && effectiveNight
                        val surface = if (black) Color.Black else Color(if (effectiveNight) darkSurface else lightSurface)
                        assertEquals("$selected in $preference", effectiveNight, observed.dark)
                        assertSystemBars(dark = effectiveNight)
                        assertEquals(black, observed.amoled)
                        assertEquals(surface, observed.active.surface)
                        assertEquals(observed.active.primary, pickerSwatch)
                        if (black) assertBlackCanvas(observed)
                    }
                }
            }
        }
    }

    @Test
    fun materialYouOverridesManualColorsButKeepsTheRequestedMode() {
        val wallpaper = mutableStateOf(false)
        lateinit var observed: ThemeValues
        compose.setContent {
            OpenCodeTheme(
                darkTheme = false,
                amoledDark = true,
                dynamicColor = wallpaper.value,
                palette = AppPalette.CATPPUCCIN_MOCHA,
                accentColor = AppAccentColor.GREEN,
            ) {
                val values = readThemeValues()
                SideEffect { observed = values }
            }
        }
        val manual = compose.runOnIdle {
            assertSystemBars(dark = false)
            assertEquals(false, observed.amoled)
            assertEquals(NamedFlavor.LATTE.base, observed.active.surface)
            observed
        }

        compose.runOnIdle { wallpaper.value = true }
        compose.runOnIdle {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val expected = dynamicLightColorScheme(compose.activity)
                assertSystemBars(dark = false)
                assertEquals(false, observed.dark)
                assertEquals(false, observed.amoled)
                assertEquals(schemeRoles(expected), schemeRoles(observed.base))
                assertEquals(schemeRoles(expected), schemeRoles(observed.active))
                assertEquals(expected.primary, observed.swatches[AppAccentColor.DEFAULT])
            } else {
                assertSystemBars(dark = false)
                assertEquals(false, observed.amoled)
                assertEquals(schemeRoles(manual.active), schemeRoles(observed.active))
                assertEquals(schemeRoles(manual.base), schemeRoles(observed.base))
            }
        }

        compose.runOnIdle { wallpaper.value = false }
        compose.runOnIdle {
            assertSystemBars(dark = false)
            assertEquals(false, observed.dark)
            assertEquals(false, observed.amoled)
            assertEquals(schemeRoles(manual.active), schemeRoles(observed.active))
            assertEquals(schemeRoles(manual.base), schemeRoles(observed.base))
        }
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
                palette = AppPalette.CLASSIC,
            ) {
                val values = readThemeValues()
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

    private fun assertNamedControlContrast(themed: ThemeValues) = with(themed.active) {
        val selectedPanel = themed.selected.compositeOver(themed.dialog)
        assertContrast(primary, selectedPanel)
        assertContrast(onSurface, selectedPanel)
        assertContrast(onPrimary, primary)
        assertContrast(onPrimaryContainer, primaryContainer)
        assertContrast(onSecondary, secondary)
        assertContrast(onSecondaryContainer, secondaryContainer)
        assertContrast(onTertiary, tertiary)
        assertContrast(onTertiaryContainer, tertiaryContainer)
        assertContrast(onError, error)
        assertContrast(onErrorContainer, errorContainer)
        assertContrast(inversePrimary, inverseSurface)
        assertContrast(inverseOnSurface, inverseSurface)
        assertContrast(outline, surfaceContainerHighest, minimum = 3f)
        for (panel in listOf(surface, surfaceContainerHighest, themed.dialog)) {
            assertContrast(primary, panel)
            assertContrast(secondary, panel)
            assertContrast(tertiary, panel)
            assertContrast(error, panel)
            assertContrast(onSurface, panel)
            assertContrast(onSurfaceVariant, panel)
        }
        if (themed.amoled) {
            assertContrast(outlineVariant.copy(alpha = 0.8f).compositeOver(Color.Black), Color.Black, minimum = 3f)
        }
    }

    private fun assertSystemBars(dark: Boolean) {
        val window = compose.activity.window
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        assertEquals(!dark, controller.isAppearanceLightStatusBars)
        assertEquals(!dark, controller.isAppearanceLightNavigationBars)
    }

    private fun assertAccentHue(accent: AppAccentColor, color: Color) {
        val matches = with(color) {
            when (accent) {
                AppAccentColor.BLUE -> blue > green && green > red
                AppAccentColor.TEAL -> green >= blue && blue > red
                AppAccentColor.ROSE -> red > blue && blue > green
                AppAccentColor.AMBER -> red > green && green > blue
                AppAccentColor.PURPLE -> blue > red && red > green
                AppAccentColor.GREEN -> green > red && red > blue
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

    private enum class NamedFlavor(
        val palette: AppPalette,
        val dark: Boolean,
        val base: Color,
        val text: Color,
        val accent: Color,
        val canonicalPrimary: Boolean = true,
    ) {
        LATTE(AppPalette.CATPPUCCIN_LATTE, false, Color(0xFFEFF1F5), Color(0xFF4C4F69), Color(0xFF8839EF)),
        FRAPPE(AppPalette.CATPPUCCIN_FRAPPE, true, Color(0xFF303446), Color(0xFFC6D0F5), Color(0xFFCA9EE6)),
        MACCHIATO(AppPalette.CATPPUCCIN_MACCHIATO, true, Color(0xFF24273A), Color(0xFFCAD3F5), Color(0xFFC6A0F6)),
        MOCHA(AppPalette.CATPPUCCIN_MOCHA, true, Color(0xFF1E1E2E), Color(0xFFCDD6F4), Color(0xFFCBA6F7)),
        DRACULA(AppPalette.DRACULA, true, Color(0xFF282A36), Color(0xFFF8F8F2), Color(0xFFBD93F9)),
        NORD(AppPalette.NORD, true, Color(0xFF2E3440), Color(0xFFECEFF4), Color(0xFF88C0D0)),
        SOLARIZED_LIGHT(
            AppPalette.SOLARIZED_LIGHT, false, Color(0xFFFDF6E3), Color(0xFF586E75), Color(0xFF268BD2),
            canonicalPrimary = false,
        ),
        SOLARIZED_DARK(
            AppPalette.SOLARIZED_DARK, true, Color(0xFF002B36), Color(0xFF93A1A1), Color(0xFF268BD2),
            canonicalPrimary = false,
        ),
        GRUVBOX_DARK(AppPalette.GRUVBOX_DARK, true, Color(0xFF282828), Color(0xFFEBDBB2), Color(0xFFFE8019)),
    }

    @Composable
    private fun readThemeValues(): ThemeValues = ThemeValues(
        base = baseThemeColors(),
        active = MaterialTheme.colorScheme,
        swatches = AppAccentColor.entries.associateWith { accentSwatchColor(it) },
        paletteSwatches = AppPalette.entries.associateWith { paletteSwatchColor(it) },
        textSelectionHandle = LocalTextSelectionColors.current.handleColor,
        dialog = appDialogContainerColor(),
        selected = appSelectedItemColor(),
        amoled = isAmoledTheme(),
        dark = isAppDarkTheme(),
    )

    private data class ThemeValues(
        val base: ColorScheme,
        val active: ColorScheme,
        val swatches: Map<AppAccentColor, Color>,
        val paletteSwatches: Map<AppPalette, Color>,
        val textSelectionHandle: Color,
        val dialog: Color,
        val selected: Color,
        val amoled: Boolean,
        val dark: Boolean,
    )
}
