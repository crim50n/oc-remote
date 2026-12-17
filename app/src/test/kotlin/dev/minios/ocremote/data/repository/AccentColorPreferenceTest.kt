package dev.minios.ocremote.data.repository

import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import dev.minios.ocremote.di.NetworkModule
import dev.minios.ocremote.domain.model.AppAccentColor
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

class AccentColorPreferenceTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun defaultsForMissingAndUnknownIdsAndPersistsStableChoicesAfterReopen() = runBlocking {
        val file = temporary.root.resolve("accent.preferences_pb")
        withStore(file) { settings, store ->
            assertEquals(AppAccentColor.DEFAULT, settings.interfaceColors.first().accentColor)
            store.edit { it[SettingsRepository.ACCENT_COLOR_KEY] = "future-accent" }
        }
        withStore(file) { settings, _ ->
            assertEquals(AppAccentColor.DEFAULT, settings.interfaceColors.first().accentColor)
        }

        for (accent in AppAccentColor.entries) {
            withStore(file) { settings, _ -> settings.setAccentColor(accent) }
            withStore(file) { settings, store ->
                assertEquals(accent, settings.interfaceColors.first().accentColor)
                assertEquals(accent.id, store.data.first()[SettingsRepository.ACCENT_COLOR_KEY])
            }
        }
    }

    @Test
    fun accentDoesNotChangeTheSyncSnapshotAndApplyingSyncDoesNotChangeTheAccent() = runBlocking {
        withStore(temporary.root.resolve("sync-accent.preferences_pb")) { settings, store ->
            settings.setAppTheme("dark")
            settings.setDynamicColor(true)
            settings.setAmoledDark(true)
            val snapshotBeforeAccent = settings.syncSettingsSnapshot()

            settings.setAccentColor(AppAccentColor.TEAL)
            assertEquals(snapshotBeforeAccent, settings.syncSettingsSnapshot())

            val received = snapshotBeforeAccent.copy(appTheme = "light", dynamicColor = false, amoledDark = false)
            store.edit { settings.applySyncSettingsTo(it, received, emptyList()) }

            assertEquals("light", settings.appTheme.first())
            assertEquals(false, settings.dynamicColor.first())
            assertEquals(false, settings.amoledDark.first())
            assertEquals(AppAccentColor.TEAL, settings.interfaceColors.first().accentColor)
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
