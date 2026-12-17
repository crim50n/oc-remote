package dev.minios.ocremote.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import dev.minios.ocremote.domain.model.AppAccentColor
import dev.minios.ocremote.domain.model.AppPalette
import dev.minios.ocremote.domain.model.CustomTheme
import dev.minios.ocremote.domain.model.CustomThemeColors
import dev.minios.ocremote.domain.model.InterfaceColors
import dev.minios.ocremote.domain.model.ThemeColorRole
import dev.minios.ocremote.domain.model.ThemeRgb
import dev.minios.ocremote.ui.screens.settings.advancedThemeGroups
import dev.minios.ocremote.ui.screens.settings.commonThemeRoles
import dev.minios.ocremote.ui.screens.settings.interfaceColorChoices
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeTemplateTest {
    @Test
    fun exposesEveryMaterialSchemeColorAndEachEditorRoleExactlyOnce() {
        val schemeNames = ColorScheme::class.java.declaredMethods.mapNotNull { method ->
            if (method.returnType != Long::class.javaPrimitiveType) null
            else Regex("get(.*)-.*").matchEntire(method.name)?.groupValues?.get(1)?.lowercase()
        }.toSet()
        val captured = lightColorScheme().colorRoles().keys.map { it.id.replace("_", "") }.toSet()
        assertEquals(schemeNames, captured)
        val editor = commonThemeRoles + advancedThemeGroups.flatMap { it.roles }
        assertEquals(ThemeColorRole.entries.size, editor.size)
        assertEquals(ThemeColorRole.entries.toSet(), editor.map { it.role }.toSet())
    }

    @Test
    fun untouchedImportsPreserveRenderedRolesForTheWholePaletteInventory() {
        val savedTheme = interfaceThemeTemplate(InterfaceColors(AppPalette.DRACULA)).completeTheme()
        val choices = AppPalette.entries.map { palette ->
            InterfaceColors(palette, customTheme = savedTheme.takeIf { palette == AppPalette.CUSTOM })
        } + AppAccentColor.entries.map { InterfaceColors(AppPalette.CLASSIC, it) }
        for (choice in choices) {
            val template = interfaceThemeTemplate(choice)
            val draft = template.completeTheme()
            assertNotEquals(choice.palette.id, template.light.canvas, template.dark.canvas)
            for ((dark, amoled) in listOf(false to false, true to false, true to true)) {
                assertEquals(draft.colors(dark, amoled), template.colors(dark, amoled))
                verifyFidelity(resolveInterfacePalette(choice, dark, amoled), draft, dark, amoled)
            }
        }
    }

    @Test
    fun pickerOffersOneRowPerPalettePairAndKeepsLegacySelectionsExact() {
        val standard = interfaceColorChoices(savedTheme = null)
        val standardPaletteRows = standard.map { it.palette }.distinct()
        assertEquals(
            (AppPalette.entries - AppPalette.CUSTOM).map { it.representative }.toSet(),
            standardPaletteRows.toSet(),
        )
        for (alias in AppPalette.entries.filter { it != it.representative }) {
            val selected = InterfaceColors(alias)
            val representative = InterfaceColors(alias.representative)
            val withAlias = interfaceColorChoices(null, selected.palette)
            assertEquals(standard.map { if (it == representative) selected else it }, withAlias)
            assertEquals(interfaceThemeTemplate(representative), interfaceThemeTemplate(selected))
        }
    }

    @Test
    fun snapshotsBothWallpaperSchemesAndTheDarkAmoledOverride() {
        val light = lightColorScheme(primary = Color(0xFF701842), onPrimary = Color(0xFFEDF4F7))
            .copy(surfaceContainer = Color(0xFFD8B8D5), tertiaryContainer = Color(0xFFDDEA12))
        val dark = darkColorScheme(primary = Color(0xFF71AD76), surfaceVariant = Color(0xFF162022))
            .copy(surfaceContainer = Color(0xFF221223), outlineVariant = Color(0xFF385170))
        val draft = wallpaperThemeTemplate(light, dark).completeTheme()
        verifyFidelity(resolveInterfacePalette(InterfaceColors(), false, wallpaper = light), draft, false, false)
        verifyFidelity(resolveInterfacePalette(InterfaceColors(), true, wallpaper = dark), draft, true, false)
        verifyFidelity(resolveInterfacePalette(InterfaceColors(), true, true, wallpaper = dark), draft, true, true)
    }

    @Test
    fun fullSpecRoundTripsAnAdvancedEditWithoutChangingAnyOtherRoleOrMode() {
        val imported = interfaceThemeTemplate(InterfaceColors(AppPalette.NORD)).completeTheme()
        val draft = imported.copy(dark = imported.dark.withColor(ThemeColorRole.ON_ERROR_CONTAINER, ThemeRgb(0xABC123)))
        val spec = draft.paletteSpec()
        assertEquals(draft, CustomTheme.fromStoredValue(spec))
        assertEquals(draft, CustomTheme.fromStoredValue(draft.toStoredValue()))
        assertTrue(spec.contains("[amoled]"))
        assertTrue(spec.contains("on_error_container = #ABC123"))
        assertEquals(imported.light, draft.light)
        assertEquals(imported.amoled, draft.amoled)
        assertEquals(
            imported.dark.roles - ThemeColorRole.ON_ERROR_CONTAINER,
            draft.dark.roles - ThemeColorRole.ON_ERROR_CONTAINER,
        )
        assertNull(CustomTheme.fromStoredValue(spec.replaceFirst(Regex("outline = #[A-F0-9]{6}\n"), "")))
    }

    @Test
    fun legacyImportRetainsOriginalSeedAndTheExistingResolvedChatAppearance() {
        val legacy = CustomTheme(
            CustomThemeColors(ThemeRgb(0xFFFFFF), ThemeRgb(0xFFFFFF), ThemeRgb(0xAFEEDD), ThemeRgb(0x112211)),
            CustomThemeColors(ThemeRgb(0x000000), ThemeRgb(0x111111), ThemeRgb(0x121212), ThemeRgb(0x221033)),
        )
        val reopened = checkNotNull(CustomTheme.fromStoredValue(legacy.toStoredValue()))
        assertFalse(reopened.light.isFullPalette)
        val choice = InterfaceColors(AppPalette.CUSTOM, customTheme = reopened)
        val expanded = interfaceThemeTemplate(choice).completeTheme()
        assertEquals(legacy.light.accent, expanded.light.legacySourceAccent)
        assertNotEquals(expanded.light.accent, expanded.light.legacySourceAccent)
        assertEquals(legacy.dark.accent, expanded.dark.legacySourceAccent)
        for ((dark, amoled) in listOf(false to false, true to false, true to true)) {
            verifyFidelity(resolveInterfacePalette(choice, dark, amoled), expanded, dark, amoled)
        }
        assertEquals(expanded, CustomTheme.fromStoredValue(expanded.toStoredValue()))
    }

    private fun verifyFidelity(source: ResolvedInterfacePalette, draft: CustomTheme, dark: Boolean, amoled: Boolean) {
        val imported = resolveInterfacePalette(InterfaceColors(AppPalette.CUSTOM, customTheme = draft), dark, amoled)
        assertEquals(source.scheme.colorRoles(), imported.scheme.colorRoles())
        assertEquals(source.base.primary, imported.base.primary)
        assertEquals(source.base.tertiary, imported.base.tertiary)
        assertEquals(source.custom?.outgoing ?: source.standardBubbleColors(true), imported.custom?.outgoing)
        assertEquals(source.custom?.assistant ?: source.standardBubbleColors(false), imported.custom?.assistant)
    }
}
