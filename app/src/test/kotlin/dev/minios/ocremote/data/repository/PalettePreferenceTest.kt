package dev.minios.ocremote.data.repository

import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import dev.minios.ocremote.di.NetworkModule
import dev.minios.ocremote.domain.model.AppAccentColor
import dev.minios.ocremote.domain.model.AppPalette
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PalettePreferenceTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun defaultsForMissingAndUnknownIdsWithoutChangingExistingPreferences() = runBlocking {
        val file = temporary.root.resolve("palette.preferences_pb")
        withStore(file) { settings, store ->
            assertEquals(AppPalette.DEFAULT, settings.palette.first())
            // An upgraded installation had only an accent preference.
            store.edit { it[SettingsRepository.ACCENT_COLOR_KEY] = AppAccentColor.TEAL.id }
        }
        withStore(file) { settings, store ->
            assertEquals(AppPalette.DEFAULT, settings.palette.first())
            assertEquals(AppAccentColor.TEAL, settings.accentColor.first())
            store.edit { it[SettingsRepository.PALETTE_KEY] = "future-palette" }
        }
        withStore(file) { settings, store ->
            assertEquals(AppPalette.DEFAULT, settings.palette.first())
            assertEquals(AppAccentColor.TEAL, settings.accentColor.first())
            assertEquals("future-palette", store.data.first()[SettingsRepository.PALETTE_KEY])
        }
    }

    @Test
    fun ignoresAStoredManualAccentOnlyWhileANamedPaletteIsActive() = runBlocking {
        withStore(temporary.root.resolve("stored-interface-colors.preferences_pb")) { settings, store ->
            store.edit {
                it[SettingsRepository.PALETTE_KEY] = AppPalette.CATPPUCCIN_LATTE.id
                it[SettingsRepository.ACCENT_COLOR_KEY] = AppAccentColor.TEAL.id
            }
            assertEquals(AppAccentColor.DEFAULT, settings.accentColor.first())

            store.edit { it[SettingsRepository.PALETTE_KEY] = AppPalette.DEFAULT.id }
            assertEquals(AppAccentColor.TEAL, settings.accentColor.first())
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
        for (palette in AppPalette.entries) {
            withStore(file) { settings, _ -> settings.setInterfaceColors(palette, AppAccentColor.DEFAULT) }
            withStore(file) { settings, store ->
                assertEquals(palette, settings.palette.first())
                assertEquals(palette.id, store.data.first()[SettingsRepository.PALETTE_KEY])
                assertEquals("dark", settings.appTheme.first())
                assertEquals(true, settings.dynamicColor.first())
                assertEquals(true, settings.amoledDark.first())
                assertEquals(AppAccentColor.DEFAULT, settings.accentColor.first())
            }
        }
    }

    @Test
    fun switchesBetweenManualAccentAndNamedPaletteWithoutPersistingBoth() = runBlocking {
        val file = temporary.root.resolve("interface-colors.preferences_pb")
        withStore(file) { settings, _ ->
            settings.setInterfaceColors(AppPalette.DEFAULT, AppAccentColor.TEAL)
        }
        withStore(file) { settings, _ ->
            assertEquals(AppPalette.DEFAULT, settings.palette.first())
            assertEquals(AppAccentColor.TEAL, settings.accentColor.first())
            settings.setInterfaceColors(AppPalette.CATPPUCCIN_MOCHA, AppAccentColor.TEAL)
        }
        withStore(file) { settings, store ->
            assertEquals(AppPalette.CATPPUCCIN_MOCHA, settings.palette.first())
            assertEquals(AppAccentColor.DEFAULT, settings.accentColor.first())
            val saved = store.data.first()
            assertEquals(AppPalette.CATPPUCCIN_MOCHA.id, saved[SettingsRepository.PALETTE_KEY])
            assertEquals(AppAccentColor.DEFAULT.id, saved[SettingsRepository.ACCENT_COLOR_KEY])
            settings.setInterfaceColors(AppPalette.DEFAULT, AppAccentColor.ROSE)
        }
        withStore(file) { settings, store ->
            assertEquals(AppPalette.DEFAULT, settings.palette.first())
            assertEquals(AppAccentColor.ROSE, settings.accentColor.first())
            val saved = store.data.first()
            assertEquals(AppPalette.DEFAULT.id, saved[SettingsRepository.PALETTE_KEY])
            assertEquals(AppAccentColor.ROSE.id, saved[SettingsRepository.ACCENT_COLOR_KEY])
        }
    }

    @Test
    fun interfaceColorsAreExcludedFromTheSyncSnapshotAndPreservedWhenSettingsAreApplied() = runBlocking {
        withStore(temporary.root.resolve("sync-palette.preferences_pb")) { settings, store ->
            settings.setAppTheme("dark")
            settings.setDynamicColor(true)
            settings.setAmoledDark(true)
            val snapshotBeforeColors = settings.syncSettingsSnapshot()

            settings.setInterfaceColors(AppPalette.DEFAULT, AppAccentColor.TEAL)
            assertEquals(snapshotBeforeColors, settings.syncSettingsSnapshot())
            settings.setInterfaceColors(AppPalette.CATPPUCCIN_FRAPPE, AppAccentColor.DEFAULT)
            assertEquals(snapshotBeforeColors, settings.syncSettingsSnapshot())

            val received = snapshotBeforeColors.copy(appTheme = "light", dynamicColor = false, amoledDark = false)
            store.edit { settings.applySyncSettingsTo(it, received, emptyList()) }

            assertEquals("light", settings.appTheme.first())
            assertEquals(false, settings.dynamicColor.first())
            assertEquals(false, settings.amoledDark.first())
            assertEquals(AppPalette.CATPPUCCIN_FRAPPE, settings.palette.first())
            assertEquals(AppAccentColor.DEFAULT, settings.accentColor.first())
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
