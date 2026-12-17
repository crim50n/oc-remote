package dev.minios.ocremote.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import dev.minios.ocremote.domain.model.AppPalette
import dev.minios.ocremote.domain.model.CustomTheme
import dev.minios.ocremote.domain.model.CustomThemeColors
import dev.minios.ocremote.domain.model.ThemeRgb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class CustomPaletteTest {
    @Test
    fun presetsUseTheBuiltInCanvasesAndSeparateBubblesInBothModes() {
        val mint = customThemePreset(AppPalette.OC_MINT)
        val mono = customThemePreset(AppPalette.OC_MINT_MONO)
        assertEquals(ThemeRgb(0xF3F2EC), mint.light.canvas)
        assertEquals(ThemeRgb(0x07110F), mint.dark.canvas)
        assertEquals(ThemeRgb(0xFFFFFF), mono.light.canvas)
        assertEquals(ThemeRgb(0x000000), mono.dark.canvas)
        for (colors in listOf(mint.light, mint.dark, mono.light, mono.dark)) {
            assertNotEquals(colors.canvas, colors.outgoing)
            assertNotEquals(colors.canvas, colors.assistant)
            assertNotEquals(colors.outgoing, colors.assistant)
            assertEquals(colors.accent.toColor(), colors.resolveCustomPalette().scheme.primary)
        }
    }

    @Test
    fun acceptsPastedHexButRejectsAlphaAndInvalidOrIncompleteStorage() {
        assertEquals(ThemeRgb(0xA0B1C2), ThemeRgb.parse(" #a0B1C2\n"))
        assertEquals(ThemeRgb(0x000ABC), ThemeRgb.parse("000abc"))
        for (invalid in listOf("", "#ABC", "##000000", "#FF001122", "#-0B1C2", "#12 345", "12345Z")) {
            assertNull(invalid, ThemeRgb.parse(invalid))
        }
        val theme = customThemePreset(AppPalette.OC_MINT_MONO)
        val encoded = theme.toStoredValue()
        assertEquals(theme, CustomTheme.fromStoredValue(encoded))
        assertNull(CustomTheme.fromStoredValue(encoded.substringBeforeLast(",")))
        assertNull(CustomTheme.fromStoredValue("$encoded,#112233"))
        assertNull(CustomTheme.fromStoredValue(encoded.replaceFirst("1,", "2,")))
        val spec = theme.paletteSpec()
        assertTrue(spec.contains("[light]\naccent = #006454\ncanvas = #FFFFFF"))
        assertTrue(spec.contains("[dark]\naccent = #87EDD4\ncanvas = #000000"))
        assertTrue(spec.endsWith("assistant = ${theme.dark.assistant.toHex()}"))
    }

    @Test
    fun keepsExactOpaqueBackgroundsAndReadableForegroundsForArbitraryColors() {
        val random = Random(231)
        fun rgb() = ThemeRgb(random.nextInt(0x1000000))
        val edgeCases = listOf(
            CustomThemeColors(ThemeRgb(0x777777), ThemeRgb(0x777777), ThemeRgb(0x111111), ThemeRgb(0xEEEEEE)),
            CustomThemeColors(ThemeRgb(0xFFFFFF), ThemeRgb(0xFFFFFF), ThemeRgb(0x7F7F00), ThemeRgb(0x808080)),
            CustomThemeColors(ThemeRgb(0x000000), ThemeRgb(0x000000), ThemeRgb(0xFFFFFF), ThemeRgb(0x000000)),
            CustomThemeColors(ThemeRgb(0x19EE64), ThemeRgb(0xDC364B), ThemeRgb(0xFFFFFF), ThemeRgb(0x000000)),
        )
        for (values in edgeCases + List(500) { CustomThemeColors(rgb(), rgb(), rgb(), rgb()) }) {
            val palette = values.resolveCustomPalette()
            val colors = palette.scheme
            assertEquals(values.canvas.toColor(), colors.surface)
            assertEquals(values.canvas.toColor(), colors.background)
            assertEquals(values.outgoing.toColor(), palette.outgoing.background)
            assertEquals(values.assistant.toColor(), palette.assistant.background)
            assertReadable(colors.primary, colors.onPrimary)
            assertReadable(colors.primaryContainer, colors.onPrimaryContainer)
            assertReadable(colors.errorContainer, colors.onErrorContainer)
            assertReadable(colors.tertiaryContainer, colors.onTertiaryContainer)
            val surfaces = listOf(colors.surface, colors.surfaceContainerLow, colors.surfaceContainer,
                colors.surfaceContainerHigh, colors.surfaceContainerHighest)
            for (surface in surfaces) {
                for (foreground in listOf(colors.onSurface, colors.onSurfaceVariant, colors.primary, colors.error)) {
                    assertReadable(surface, foreground)
                }
                assertReadable(colors.primaryContainer.copy(alpha = 0.5f).compositeOver(surface), colors.primary)
            }
            for (bubble in listOf(palette.outgoing, palette.assistant)) {
                for (foreground in listOfNotNull(bubble.foreground, bubble.muted, bubble.link, bubble.warning, bubble.error)) {
                    assertReadable(bubble.background, foreground)
                }
            }
        }
    }

    @Test
    fun amoledUsesBlackWithoutChangingStoredValues() {
        val dark = customThemePreset(AppPalette.OC_MINT).dark
        val palette = dark.resolveCustomPalette(amoled = true)
        assertEquals(Color.Black, palette.scheme.surface)
        assertEquals(Color.Black, palette.outgoing.background)
        assertEquals(Color.Black, palette.assistant.background)
        assertReadable(Color.Black, palette.scheme.primary)
        assertNotEquals(Color.Black, dark.resolveCustomPalette().assistant.background)
    }

    private fun assertReadable(background: Color, foreground: Color) {
        val contrast = foreground.contrastAgainst(background)
        assertTrue("${foreground.toThemeRgb()} on ${background.toThemeRgb()} has contrast $contrast", contrast >= 4.5f)
    }
}
