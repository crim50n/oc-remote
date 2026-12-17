package dev.minios.ocremote.data.voice

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VoicePreferencesTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun assistantModelConfigurationObservesOnlySupportedAudioPreferenceWithoutMigrating(): Unit = runBlocking {
        val owner = SupervisorJob()
        val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(owner + Dispatchers.IO)) {
            temporary.root.resolve("audio-configuration.preferences_pb")
        }
        val legacyModel = stringPreferencesKey("server_model")
        val audioModel = stringPreferencesKey("phone_model")
        try {
            withTimeout(5000) {
                store.edit { it[legacyModel] = "gpt-live-1" }
                val values = Channel<Boolean>()
                val observation = launch { VoicePreferences(store).hasAudioModel.collect { values.send(it) } }
                try {
                    assertFalse(values.receive())
                    assertEquals("gpt-live-1", store.data.first()[legacyModel])
                    store.edit { it[audioModel] = "gpt-live-1.1" }
                    assertTrue(values.receive())
                    store.edit { it[audioModel] = "gpt-realtime" }
                    assertFalse(values.receive())
                    assertEquals("gpt-live-1", store.data.first()[legacyModel])
                } finally {
                    observation.cancelAndJoin()
                }
            }
        } finally {
            owner.cancelAndJoin()
        }
    }

    @Test fun apiModelSurvivesReentryWithoutPersistingAnySourceTargetOrKey(): Unit = runBlocking {
        val file = temporary.root.resolve("voice.preferences_pb")
        suspend fun open(block: suspend (VoicePreferences) -> Unit) {
            val owner = SupervisorJob()
            val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(owner + Dispatchers.IO)) { file }
            try {
                block(VoicePreferences(store))
                assertTrue(store.data.first().asMap().keys.all { it.name == "phone_model" })
            } finally { owner.cancelAndJoin() }
        }
        open { assertEquals(VoicePreferenceSelection(), it.read()) }
        open { it.model("gpt-live-1") }
        open { assertEquals("gpt-live-1", it.read().phoneModel) }
    }

    @Test fun legacyAudioSourcesAreRetiredAndOnlyTheApiModelIsPreserved(): Unit = runBlocking {
        for (source in listOf("SERVER_BROKER", "PHONE_OPENAI_KEY", "FUTURE_ACCOUNT")) {
            val owner = SupervisorJob()
            val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(owner + Dispatchers.IO)) {
                temporary.root.resolve("$source.preferences_pb")
            }
            try {
                store.edit {
                    it[stringPreferencesKey("source")] = source
                    it[stringPreferencesKey("server_model")] = "server-private-model"
                    it[stringPreferencesKey("phone_model")] = "gpt-live-1"
                }
                val preferences = VoicePreferences(store)
                assertEquals(VoicePreferenceSelection(phoneModel = "gpt-live-1"), preferences.read())
                assertEquals(setOf("phone_model"), store.data.first().asMap().keys.map { it.name }.toSet())
                assertEquals("gpt-live-1", preferences.read().phoneModel)
            } finally { owner.cancelAndJoin() }
        }
    }

    @Test fun voiceAndStandbySurviveStoreReentryWithoutReplacingTheApiModel(): Unit = runBlocking {
        val file = temporary.root.resolve("voice-options.preferences_pb")
        suspend fun open(block: suspend (VoicePreferences) -> Unit) {
            val owner = SupervisorJob()
            val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(owner + Dispatchers.IO)) { file }
            try { block(VoicePreferences(store)) } finally { owner.cancelAndJoin() }
        }
        val chosen = VoiceOptions(voice = "noeul", standbyEnabled = false, standbyIdleTimeoutSeconds = 60,
            responsesEnabled = false)
        open {
            assertEquals(VoiceOptions(), it.read().options)
            it.model("gpt-live-1")
            it.options(chosen)
        }
        open {
            assertEquals(VoicePreferenceSelection("gpt-live-1", chosen), it.read())
            it.model("gpt-live-1.1")
            assertEquals(chosen, it.read().options)
            it.options(chosen.copy(voice = "quartz", standbyEnabled = true))
        }
        open {
            assertEquals(VoicePreferenceSelection("gpt-live-1.1", chosen.copy(voice = "quartz", standbyEnabled = true)), it.read())
        }
    }

    @Test fun acceptingAStaleCatalogDefaultDoesNotRewriteSavedModelOrOutputOptions(): Unit = runBlocking {
        val owner = SupervisorJob()
        val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(owner + Dispatchers.IO)) {
            temporary.root.resolve("voice-default-onboarding.preferences_pb")
        }
        val options = VoiceOptions("noeul", false, 60)
        try {
            val settings = VoicePreferences(store)
            val assistant = VoicePreferences(store)
            assertNull(settings.read().phoneModel)
            assistant.options(options)
            assertEquals("gpt-live-1", settings.modelIfUnset("gpt-live-1"))
            assertEquals(VoicePreferenceSelection("gpt-live-1", options), settings.read())
            assistant.model("gpt-live-1.1")
            assertEquals("gpt-live-1.1", settings.modelIfUnset("gpt-live-1"))
            assertEquals(VoicePreferenceSelection("gpt-live-1.1", options), settings.read())
        } finally {
            owner.cancelAndJoin()
        }
    }

    @Test fun staleFamilyAliasesAndRetiredRoutesDoNotOverrideTheExactLiveModel(): Unit = runBlocking {
        val owner = SupervisorJob()
        val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(owner + Dispatchers.IO)) {
            temporary.root.resolve("voice-aliases.preferences_pb")
        }
        try {
            val settings = VoicePreferences(store)
            for (legacy in listOf("gpt-live", "gpt-realtime-2.1", "gpt-live-1.1-preview")) {
                settings.model(legacy)
                assertNull(settings.read().forPhoneLive().phoneModel)
                // Merely reading the Live settings never overwrites the original legacy value.
                assertEquals(legacy, settings.read().phoneModel)
                assertEquals("gpt-live-1.1", settings.modelIfUnset(DEFAULT_PHONE_LIVE_MODEL))
                assertEquals("gpt-live-1.1", settings.read().forPhoneLive().phoneModel)
            }
            settings.model("gpt-live-1")
            assertEquals("gpt-live-1", settings.modelIfUnset(DEFAULT_PHONE_LIVE_MODEL))
            assertEquals("gpt-live-1", settings.read().forPhoneLive().phoneModel)
        } finally {
            owner.cancelAndJoin()
        }
    }

    @Test fun retiringLegacyAudioRoutingPreservesAllThreeVoiceOptions(): Unit = runBlocking {
        val owner = SupervisorJob()
        val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(owner + Dispatchers.IO)) {
            temporary.root.resolve("voice-options-migration.preferences_pb")
        }
        try {
            store.edit {
                it[stringPreferencesKey("source")] = "SERVER_BROKER"
                it[stringPreferencesKey("server_model")] = "old-server-model"
                it[stringPreferencesKey("phone_model")] = "gpt-live-1.1"
                it[stringPreferencesKey("voice")] = "sillage"
                it[booleanPreferencesKey("standby_enabled")] = false
                it[intPreferencesKey("standby_idle_timeout_seconds")] = 5
            }
            assertEquals(VoicePreferenceSelection("gpt-live-1.1", VoiceOptions("sillage", false, 5)), VoicePreferences(store).read())
            assertEquals(setOf("phone_model", "voice", "standby_enabled", "standby_idle_timeout_seconds"),
                store.data.first().asMap().keys.map { it.name }.toSet())
        } finally { owner.cancelAndJoin() }
    }

    @Test fun unknownStoredVoiceAndInvalidIdleTimeoutUseDefaultsWithoutEnablingStandby(): Unit = runBlocking {
        val owner = SupervisorJob()
        val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(owner + Dispatchers.IO)) {
            temporary.root.resolve("voice-options-invalid.preferences_pb")
        }
        try {
            val preferences = VoicePreferences(store)
            preferences.model("gpt-live-1.1")
            for (idle in listOf(4, 61, Int.MIN_VALUE)) {
                store.edit {
                    it[stringPreferencesKey("voice")] = "unknown-future-voice"
                    it[booleanPreferencesKey("standby_enabled")] = false
                    it[intPreferencesKey("standby_idle_timeout_seconds")] = idle
                }
                assertEquals(VoicePreferenceSelection("gpt-live-1.1", VoiceOptions(standbyEnabled = false)), preferences.read())
            }
        } finally { owner.cancelAndJoin() }
    }

    @Test fun missingAndLegacySessionSourcesReadAsUnselectedWithoutMutatingStoredData(): Unit = runBlocking {
        val owner = SupervisorJob()
        val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(owner + Dispatchers.IO)) {
            temporary.root.resolve("legacy-reasoning.preferences_pb")
        }
        try {
            val preferences = VoicePreferences(store)
            assertEquals(VoiceReasoningSource.UNSELECTED, preferences.reasoning().source)
            store.edit {
                it[stringPreferencesKey("reasoning_source")] = "SESSION_MODEL"
                it[stringPreferencesKey("reasoning_server_model")] = "old-session-model"
            }
            val migrated = preferences.reasoning()
            assertEquals(VoiceReasoningSource.UNSELECTED, migrated.source)
            assertEquals("old-session-model", migrated.serverModel)
            assertEquals("SESSION_MODEL", store.data.first()[stringPreferencesKey("reasoning_source")])
            assertTrue(store.data.first().asMap().keys.none { it.name.contains("key") || it.name.contains("token") })
        } finally { owner.cancelAndJoin() }
    }

    @Test fun legacyServerModelNeverBecomesAnApiModel(): Unit = runBlocking {
        val owner = SupervisorJob()
        val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(owner + Dispatchers.IO)) {
            temporary.root.resolve("server-only.preferences_pb")
        }
        try {
            store.edit {
                it[stringPreferencesKey("source")] = "SERVER_BROKER"
                it[stringPreferencesKey("server_model")] = "server-private-model"
            }
            assertEquals(VoicePreferenceSelection(), VoicePreferences(store).read())
            assertTrue(store.data.first().asMap().isEmpty())
        } finally { owner.cancelAndJoin() }
    }

    @Test fun reasoningChoiceAndModelsAreRememberedIndependentlyWithoutAnySecretOrTarget(): Unit = runBlocking {
        val owner = SupervisorJob()
        val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(owner + Dispatchers.IO)) {
            temporary.root.resolve("reasoning.preferences_pb")
        }
        try {
            val preferences = VoicePreferences(store)
            preferences.model("gpt-live-1")
            val selected = VoiceReasoningSelection(VoiceReasoningSource.PHONE_RESPONSES, "server-model",
                "explicit-phone-model", "subscription-route")
            preferences.reasoning(selected)
            assertEquals(selected, VoicePreferences(store).reasoning())
            assertEquals("gpt-live-1", preferences.read().phoneModel)
            assertEquals(setOf("phone_model", "reasoning_source", "reasoning_server_model",
                "reasoning_phone_model", "reasoning_server_provider", "reasoning_subscription_account"),
                store.data.first().asMap().keys.map { it.name }.toSet())
            store.edit { it[stringPreferencesKey("reasoning_source")] = "FUTURE_AUTH" }
            try { preferences.reasoning(); fail("Must require explicit reselection") }
            catch (_: IllegalStateException) { }
        } finally { owner.cancelAndJoin() }
    }

    @Test fun subscriptionAccountsKeepSeparateModelSlugsWithoutSwitchingAudioOrExistingServerAndKeyChoices(): Unit = runBlocking {
        val owner = SupervisorJob()
        val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(owner + Dispatchers.IO)) {
            temporary.root.resolve("subscription.preferences_pb")
        }
        try {
            val preferences = VoicePreferences(store)
            preferences.model("gpt-live-1")
            val original = VoiceReasoningSelection(VoiceReasoningSource.SERVER_MODEL,
                serverProvider = "original-provider", serverModel = "original-server", phoneModel = "original-key-model")
            preferences.reasoning(original)
            assertEquals(original, preferences.reasoning())
            val optedIn = original.copy(source = VoiceReasoningSource.PHONE_SUBSCRIPTION,
                subscriptionAccount = "account-one", subscriptionModels = mapOf("account-one" to "slug-one", "account-two" to "slug-two"))
            preferences.reasoning(optedIn)
            val restored = preferences.reasoning()
            assertEquals(optedIn, restored)
            assertEquals("slug-two", restored.copy(subscriptionAccount = "account-two").subscriptionModel)
            preferences.reasoning(restored.copy(source = VoiceReasoningSource.SERVER_MODEL))
            val server = preferences.reasoning()
            assertEquals("original-server", server.serverModel)
            assertEquals("original-provider", server.serverProvider)
            assertEquals("original-key-model", server.phoneModel)
            assertEquals("slug-one", server.subscriptionModel)
            assertEquals("gpt-live-1", preferences.read().phoneModel)
            assertTrue(store.data.first().asMap().keys.none {
                it.name.contains("token") || it.name.contains("client_id") || it.name.contains("subject") || it.name.contains("host")
            })
        } finally { owner.cancelAndJoin() }
    }
}
