package dev.minios.ocremote.data.repository

import android.content.ContextWrapper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WakeLockSettingsExportTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun unsetFreshAndExistingSettingsExportOffAndExplicitChoicesRoundTrip(): Unit = runBlocking {
        val owner = SupervisorJob()
        val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(owner + Dispatchers.IO)) {
            temporary.root.resolve("source.preferences_pb")
        }
        val destination = PreferenceDataStoreFactory.create(scope = CoroutineScope(owner + Dispatchers.IO)) {
            temporary.root.resolve("destination.preferences_pb")
        }
        val context = object : ContextWrapper(null) {}
        val source = SettingsRepository(store, Json, context)
        val target = SettingsRepository(destination, Json, context)
        try {
            assertFalse(source.backgroundWakeLock.first())
            assertFalse(source.syncSettingsSnapshot().backgroundWakeLock)
            source.setTabsEnabled(false) // An upgraded install with unrelated settings but no WakeLock key.
            assertFalse(source.syncSettingsSnapshot().backgroundWakeLock)
            target.setBackgroundWakeLock(true)
            val untouched = source.syncSettingsSnapshot()
            destination.edit { target.applySyncSettingsTo(it, untouched, emptyList()) }
            assertFalse(target.backgroundWakeLock.first())
            for (enabled in listOf(true, false)) {
                source.setBackgroundWakeLock(enabled)
                val exported = source.syncSettingsSnapshot()
                assertEquals(enabled, exported.backgroundWakeLock)
                destination.edit { target.applySyncSettingsTo(it, exported, emptyList()) }
                assertEquals(enabled, target.backgroundWakeLock.first())
            }
        } finally {
            owner.cancelAndJoin()
        }
    }
}
