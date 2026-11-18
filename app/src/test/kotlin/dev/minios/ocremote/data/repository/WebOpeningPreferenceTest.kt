package dev.minios.ocremote.data.repository

import android.content.ContextWrapper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import dev.minios.ocremote.domain.model.WebOpeningPreference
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

class WebOpeningPreferenceTest {
    @get:Rule val temporary = TemporaryFolder()
    private val context = object : ContextWrapper(null) {}

    @Test fun freshAndUpgradedInstallsAskAndEveryExplicitChoiceSurvivesRestart(): Unit = runBlocking {
        val file = temporary.newFolder().resolve("settings.preferences_pb")
        suspend fun open(block: suspend (SettingsRepository) -> Unit) {
            val owner = SupervisorJob()
            val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(owner + Dispatchers.IO)) { file }
            try { block(SettingsRepository(store, Json, context)) }
            finally { owner.cancelAndJoin() }
        }
        open { settings ->
            assertEquals(WebOpeningPreference.ASK, settings.webOpeningPreference.first())
            settings.setDesktopFullWidthChat(true)
            settings.setAdditionalApiFeatures(true)
        }
        open { settings -> assertEquals(WebOpeningPreference.ASK, settings.webOpeningPreference.first()) }
        for (choice in listOf(WebOpeningPreference.IN_APP, WebOpeningPreference.EXTERNAL_BROWSER, WebOpeningPreference.ASK)) {
            open { settings -> settings.setWebOpeningPreference(choice) }
            open { settings -> assertEquals(choice, settings.webOpeningPreference.first()) }
        }
    }

    @Test fun unknownStoredValueFailsClosedAndChangingOtherSettingsPreservesChoice(): Unit = runBlocking {
        val owner = SupervisorJob()
        val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(owner + Dispatchers.IO)) {
            temporary.root.resolve("unknown.preferences_pb")
        }
        try {
            val settings = SettingsRepository(store, Json, context)
            for (value in listOf("", "external", "1", "FUTURE_BROWSER", "in_app")) {
                store.edit { it[SettingsRepository.WEB_OPENING_PREFERENCE_KEY] = value }
                assertEquals(WebOpeningPreference.ASK, settings.webOpeningPreference.first())
            }
            settings.setWebOpeningPreference(WebOpeningPreference.EXTERNAL_BROWSER)
            settings.setAdditionalApiFeatures(false)
            settings.setTabsEnabled(false)
            assertEquals(WebOpeningPreference.EXTERNAL_BROWSER, settings.webOpeningPreference.first())
            assertEquals("EXTERNAL_BROWSER", store.data.first()[SettingsRepository.WEB_OPENING_PREFERENCE_KEY])
        } finally { owner.cancelAndJoin() }
    }
}
