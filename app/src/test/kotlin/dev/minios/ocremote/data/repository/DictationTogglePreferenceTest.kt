package dev.minios.ocremote.data.repository

import android.content.ContextWrapper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DictationTogglePreferenceTest {
    @get:Rule val temporary = TemporaryFolder()
    private val context = object : ContextWrapper(null) {}

    @Test fun missingPreferencePreservesHoldAndToggleSurvivesDataStoreReopen(): Unit = runBlocking {
        val file = temporary.newFolder().resolve("settings.preferences_pb")
        suspend fun open(block: suspend (SettingsRepository) -> Unit) {
            val owner = SupervisorJob()
            val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(owner + Dispatchers.IO)) { file }
            try {
                block(SettingsRepository(store, Json, context))
            } finally {
                owner.cancelAndJoin()
            }
        }
        open { settings ->
            assertFalse(settings.dictationToggleMode.first())
            settings.setConfirmBeforeSend(true)
        }
        open { settings ->
            assertFalse(settings.dictationToggleMode.first())
            settings.setDictationToggleMode(true)
        }
        open { settings ->
            assertTrue(settings.dictationToggleMode.first())
            settings.setConfirmBeforeSend(false)
        }
        open { settings ->
            assertTrue(settings.dictationToggleMode.first())
            settings.setDictationToggleMode(false)
        }
        open { settings -> assertFalse(settings.dictationToggleMode.first()) }
    }
}
