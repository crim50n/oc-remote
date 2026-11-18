package dev.minios.ocremote.data.repository

import android.content.ContextWrapper
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import dev.minios.ocremote.data.api.ServerProtocol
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

class AdditionalApiFeaturesTest {
    @get:Rule val temporary = TemporaryFolder()
    private val context = object : ContextWrapper(null) {}

    @Test fun missingKeyOnFreshAndExistingInstallIsFalseAndExplicitChoiceSurvivesRestart(): Unit = runBlocking {
        val file = temporary.newFolder().resolve("settings.preferences_pb")
        suspend fun open(block: suspend (SettingsRepository) -> Unit) {
            val owner = SupervisorJob()
            val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(owner + Dispatchers.IO)) { file }
            try { block(SettingsRepository(store, Json, context)) }
            finally { owner.cancelAndJoin() }
        }
        open { settings ->
            assertFalse(settings.additionalApiFeatures.first())
            // Existing settings do not infer opt-in from older terminal/workflow preferences.
            settings.setDesktopFullWidthChat(true)
            settings.setTabsEnabled(true)
            assertFalse(settings.additionalApiFeatures.first())
        }
        open { settings ->
            assertFalse(settings.additionalApiFeatures.first())
            settings.setAdditionalApiFeatures(true)
        }
        open { settings ->
            assertTrue(settings.additionalApiFeatures.first())
            // Sync of older app settings cannot enable, disable, or erase this local preference.
            val imported = mutablePreferencesOf(SettingsRepository.ADDITIONAL_API_FEATURES_KEY to true)
            settings.applySyncSettingsTo(imported, settings.syncSettingsSnapshot(), emptyList())
            assertTrue(SettingsRepository.additionalApiFeaturesEnabled(imported))
            assertTrue(settings.additionalApiFeatures.first())
            settings.setAdditionalApiFeatures(false)
        }
        open { settings -> assertFalse(settings.additionalApiFeatures.first()) }
    }

    @Test fun everyExtraRequiresOptInAndConfirmedCompatibleProtocol() {
        for (feature in AdditionalApiFeature.entries) {
            for (protocol in listOf(null, ServerProtocol.V1, ServerProtocol.V2)) {
                assertFalse("off: $feature/$protocol", additionalApiFeatureAllowed(false, protocol, feature))
                assertEquals("on: $feature/$protocol",
                    protocol != null && (feature.protocol == null || feature.protocol == protocol),
                    additionalApiFeatureAllowed(true, protocol, feature))
            }
        }
    }
}
