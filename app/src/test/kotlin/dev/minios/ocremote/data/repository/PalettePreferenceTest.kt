package dev.minios.ocremote.data.repository

import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import dev.minios.ocremote.di.NetworkModule
import dev.minios.ocremote.domain.model.AppAccentColor
import dev.minios.ocremote.domain.model.AppPalette
import dev.minios.ocremote.domain.model.CustomTheme
import dev.minios.ocremote.domain.model.CustomThemeColors
import dev.minios.ocremote.domain.model.InterfaceColors
import dev.minios.ocremote.domain.model.ThemeColorRole
import dev.minios.ocremote.domain.model.ThemeRgb
import dev.minios.ocremote.ui.theme.interfaceThemeTemplate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PalettePreferenceTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun usesMonoWhenNoColorWasChosenAndPreservesLegacyAccentWithoutWritingOnRead() = runBlocking {
        val file = temporary.root.resolve("palette.preferences_pb")
        withStore(file) { settings, store ->
            assertEquals(InterfaceColors(AppPalette.OC_MINT_MONO), settings.interfaceColors.first())
            assertNull(store.data.first()[SettingsRepository.PALETTE_KEY])
            // An upgraded installation had only an accent preference.
            store.edit { it[SettingsRepository.ACCENT_COLOR_KEY] = AppAccentColor.TEAL.id }
        }
        withStore(file) { settings, store ->
            assertEquals(InterfaceColors(AppPalette.CLASSIC, AppAccentColor.TEAL), settings.interfaceColors.first())
            assertNull(store.data.first()[SettingsRepository.PALETTE_KEY])
            store.edit { it[SettingsRepository.PALETTE_KEY] = "future-palette" }
        }
        withStore(file) { settings, store ->
            assertEquals(InterfaceColors(AppPalette.CLASSIC, AppAccentColor.TEAL), settings.interfaceColors.first())
            assertEquals("future-palette", store.data.first()[SettingsRepository.PALETTE_KEY])
            store.edit { it[SettingsRepository.ACCENT_COLOR_KEY] = "unknown-accent" }
            assertEquals(InterfaceColors(AppPalette.OC_MINT_MONO), settings.interfaceColors.first())
            assertEquals("future-palette", store.data.first()[SettingsRepository.PALETTE_KEY])
        }
    }

    @Test
    fun explicitOldDefaultRemainsClassicAndOnlyClassicUsesAStoredAccent() = runBlocking {
        withStore(temporary.root.resolve("stored-interface-colors.preferences_pb")) { settings, store ->
            store.edit { it[SettingsRepository.PALETTE_KEY] = "default" }
            assertEquals(InterfaceColors(AppPalette.CLASSIC), settings.interfaceColors.first())

            store.edit {
                it[SettingsRepository.ACCENT_COLOR_KEY] = AppAccentColor.TEAL.id
            }
            assertEquals(InterfaceColors(AppPalette.CLASSIC, AppAccentColor.TEAL), settings.interfaceColors.first())

            store.edit { it[SettingsRepository.PALETTE_KEY] = AppPalette.CATPPUCCIN_LATTE.id }
            assertEquals(InterfaceColors(AppPalette.CATPPUCCIN_LATTE), settings.interfaceColors.first())

            for (mintId in listOf("oc_mint", "oc_mint_light")) {
                store.edit { it[SettingsRepository.PALETTE_KEY] = mintId }
                assertEquals(InterfaceColors(AppPalette.OC_MINT), settings.interfaceColors.first())
            }
            assertEquals(AppAccentColor.TEAL.id, store.data.first()[SettingsRepository.ACCENT_COLOR_KEY])
        }
    }

    @Test
    fun persistsEveryPaletteAfterReopenWithoutChangingOtherAppearanceSettings() = runBlocking {
        val file = temporary.root.resolve("appearance.preferences_pb")
        withStore(file) { settings, _ ->
            settings.setAppTheme("dark")
            settings.setDynamicColor(true)
            settings.setAmoledDark(true)
        }
        for (palette in AppPalette.entries - AppPalette.CUSTOM) {
            withStore(file) { settings, _ -> settings.setInterfaceColors(palette, AppAccentColor.DEFAULT) }
            withStore(file) { settings, store ->
                assertEquals(InterfaceColors(palette), settings.interfaceColors.first())
                assertEquals(palette.id, store.data.first()[SettingsRepository.PALETTE_KEY])
                assertEquals("dark", settings.appTheme.first())
                assertEquals(true, settings.dynamicColor.first())
                assertEquals(true, settings.amoledDark.first())
            }
        }
    }

    @Test
    fun keepsLegacyPaletteIdsAndTheIndependentModePreference() = runBlocking {
        val savedIds = mapOf(
            "oc_mint" to AppPalette.OC_MINT,
            "oc_mint_white" to AppPalette.OC_MINT_MONO,
            "default" to AppPalette.CLASSIC,
            "catppuccin_latte" to AppPalette.CATPPUCCIN_LATTE,
            "catppuccin_frappe" to AppPalette.CATPPUCCIN_FRAPPE,
            "catppuccin_macchiato" to AppPalette.CATPPUCCIN_MACCHIATO,
            "catppuccin_mocha" to AppPalette.CATPPUCCIN_MOCHA,
            "dracula" to AppPalette.DRACULA,
            "nord" to AppPalette.NORD,
            "solarized_light" to AppPalette.SOLARIZED_LIGHT,
            "solarized_dark" to AppPalette.SOLARIZED_DARK,
            "gruvbox_dark" to AppPalette.GRUVBOX_DARK,
        )
        withStore(temporary.root.resolve("legacy-palette-modes.preferences_pb")) { settings, store ->
            for ((id, palette) in savedIds) {
                store.edit { it[SettingsRepository.PALETTE_KEY] = id }
                for (mode in listOf("light", "dark", "system")) {
                    settings.setAppTheme(mode)
                    assertEquals(InterfaceColors(palette), settings.interfaceColors.first())
                    assertEquals(id, store.data.first()[SettingsRepository.PALETTE_KEY])
                    assertEquals(mode, settings.appTheme.first())
                }
            }
        }
    }

    @Test
    fun switchesBetweenManualAccentAndNamedPaletteWithoutPersistingBoth() = runBlocking {
        val file = temporary.root.resolve("interface-colors.preferences_pb")
        withStore(file) { settings, _ ->
            settings.setAccentColor(AppAccentColor.TEAL)
        }
        withStore(file) { settings, _ ->
            assertEquals(InterfaceColors(AppPalette.CLASSIC, AppAccentColor.TEAL), settings.interfaceColors.first())
            settings.setInterfaceColors(AppPalette.CATPPUCCIN_MOCHA, AppAccentColor.TEAL)
        }
        withStore(file) { settings, store ->
            assertEquals(InterfaceColors(AppPalette.CATPPUCCIN_MOCHA), settings.interfaceColors.first())
            val saved = store.data.first()
            assertEquals(AppPalette.CATPPUCCIN_MOCHA.id, saved[SettingsRepository.PALETTE_KEY])
            assertEquals(AppAccentColor.DEFAULT.id, saved[SettingsRepository.ACCENT_COLOR_KEY])
            settings.setInterfaceColors(AppPalette.CLASSIC, AppAccentColor.ROSE)
        }
        withStore(file) { settings, store ->
            assertEquals(InterfaceColors(AppPalette.CLASSIC, AppAccentColor.ROSE), settings.interfaceColors.first())
            val saved = store.data.first()
            assertEquals("default", saved[SettingsRepository.PALETTE_KEY])
            assertEquals(AppAccentColor.ROSE.id, saved[SettingsRepository.ACCENT_COLOR_KEY])
            settings.setPalette(AppPalette.OC_MINT)
        }
        withStore(file) { settings, store ->
            assertEquals(InterfaceColors(AppPalette.OC_MINT), settings.interfaceColors.first())
            assertEquals("oc_mint", store.data.first()[SettingsRepository.PALETTE_KEY])
            assertEquals(AppAccentColor.DEFAULT.id, store.data.first()[SettingsRepository.ACCENT_COLOR_KEY])
        }
    }

    @Test
    fun interfaceColorsAreExcludedFromTheSyncSnapshotAndPreservedWhenSettingsAreApplied() = runBlocking {
        withStore(temporary.root.resolve("sync-palette.preferences_pb")) { settings, store ->
            settings.setAppTheme("dark")
            settings.setDynamicColor(true)
            settings.setAmoledDark(true)
            val snapshotBeforeColors = settings.syncSettingsSnapshot()

            val received = snapshotBeforeColors.copy(appTheme = "light", dynamicColor = false, amoledDark = false)
            val colors = listOf(
                InterfaceColors(AppPalette.OC_MINT),
                InterfaceColors(AppPalette.CLASSIC),
                InterfaceColors(AppPalette.CLASSIC, AppAccentColor.TEAL),
                InterfaceColors(AppPalette.CATPPUCCIN_FRAPPE),
            )
            for (choice in colors) {
                store.edit { settings.applySyncSettingsTo(it, snapshotBeforeColors, emptyList()) }
                settings.setInterfaceColors(choice.palette, choice.accentColor)
                assertEquals(snapshotBeforeColors, settings.syncSettingsSnapshot())
                store.edit { settings.applySyncSettingsTo(it, received, emptyList()) }
                assertEquals("light", settings.appTheme.first())
                assertEquals(false, settings.dynamicColor.first())
                assertEquals(false, settings.amoledDark.first())
                assertEquals(choice, settings.interfaceColors.first())
            }
        }
    }

    @Test
    fun customColorsSurviveReopenAndPaletteSwitchingWithoutParticipatingInSync() = runBlocking {
        val file = temporary.root.resolve("custom-theme.preferences_pb")
        val theme = CustomTheme(
            CustomThemeColors(ThemeRgb(0x781D70), ThemeRgb(0xFFFFF0), ThemeRgb(0xFFE0FF), ThemeRgb(0xE0FFFF)),
            CustomThemeColors(ThemeRgb(0xE3A0D3), ThemeRgb(0x0C1215), ThemeRgb(0x1B2737), ThemeRgb(0x3D0C22)),
        )
        val customChoice = InterfaceColors(AppPalette.CUSTOM, customTheme = theme)
        withStore(file) { settings, store ->
            settings.setAppTheme("dark")
            settings.setDynamicColor(true)
            settings.setAmoledDark(true)
            settings.setAccentColor(AppAccentColor.TEAL)
            val before = settings.syncSettingsSnapshot()
            settings.saveCustomTheme(theme)
            assertEquals(customChoice, settings.interfaceColors.first())
            assertEquals(AppAccentColor.DEFAULT.id, store.data.first()[SettingsRepository.ACCENT_COLOR_KEY])
            assertEquals(before, settings.syncSettingsSnapshot())
            store.edit { settings.applySyncSettingsTo(it, before.copy(appTheme = "light"), emptyList()) }
            assertEquals(customChoice, settings.interfaceColors.first())
            assertEquals("light", settings.appTheme.first())
            assertEquals(true, settings.dynamicColor.first())
            assertEquals(true, settings.amoledDark.first())
        }
        withStore(file) { settings, _ ->
            assertEquals(customChoice, settings.interfaceColors.first())
            settings.setPalette(AppPalette.OC_MINT_MONO)
        }
        withStore(file) { settings, store ->
            assertEquals(InterfaceColors(AppPalette.OC_MINT_MONO), settings.interfaceColors.first())
            assertEquals("oc_mint_white", store.data.first()[SettingsRepository.PALETTE_KEY])
            assertEquals(theme, settings.savedCustomTheme.first())
            settings.setPalette(AppPalette.CUSTOM)
            assertEquals(customChoice, settings.interfaceColors.first())
        }
    }

    @Test
    fun malformedCustomPreferencesFallBackToMintWithoutRewritingTheStore() = runBlocking {
        withStore(temporary.root.resolve("malformed-theme.preferences_pb")) { settings, store ->
            store.edit {
                it[SettingsRepository.PALETTE_KEY] = AppPalette.CUSTOM.id
                it[SettingsRepository.CUSTOM_THEME_KEY] = "2,#123456"
            }
            assertEquals(InterfaceColors(), settings.interfaceColors.first())
            assertNull(settings.savedCustomTheme.first())
            assertEquals("2,#123456", store.data.first()[SettingsRepository.CUSTOM_THEME_KEY])
            assertEquals(AppPalette.CUSTOM.id, store.data.first()[SettingsRepository.PALETTE_KEY])
        }
    }

    @Test
    fun savesTheAdvancedRoleAndUnchangedSnapshotsAfterReopeningDataStore() = runBlocking {
        val file = temporary.root.resolve("full-custom-theme.preferences_pb")
        val draft = interfaceThemeTemplate(InterfaceColors(AppPalette.CLASSIC, AppAccentColor.ROSE)).completeTheme()
        val edited = draft.copy(dark = draft.dark.withColor(ThemeColorRole.ON_SECONDARY_CONTAINER, ThemeRgb(0xBBDDEE)))
        withStore(file) { settings, _ ->
            settings.setDynamicColor(true)
            settings.saveCustomTheme(edited, replaceWallpaper = true)
        }
        withStore(file) { settings, store ->
            assertEquals(InterfaceColors(AppPalette.CUSTOM, customTheme = edited), settings.interfaceColors.first())
            assertEquals(draft.light, settings.savedCustomTheme.first()?.light)
            assertEquals(draft.amoled, settings.savedCustomTheme.first()?.amoled)
            assertEquals(ThemeRgb(0xBBDDEE), settings.savedCustomTheme.first()?.dark?.roles?.get(ThemeColorRole.ON_SECONDARY_CONTAINER))
            assertEquals(edited.paletteSpec(), store.data.first()[SettingsRepository.CUSTOM_THEME_KEY])
            assertEquals(false, settings.dynamicColor.first())
        }
    }

    private suspend fun withStore(
        file: File,
        block: suspend (SettingsRepository, DataStore<Preferences>) -> Unit,
    ) {
        val owner = SupervisorJob()
        val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(owner + Dispatchers.IO)) { file }
        val settings = SettingsRepository(store, NetworkModule.provideJson(), ContextWrapper(null))
        try {
            block(settings, store)
        } finally {
            owner.cancelAndJoin()
        }
    }
}
