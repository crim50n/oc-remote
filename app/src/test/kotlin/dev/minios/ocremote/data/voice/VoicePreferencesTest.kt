package dev.minios.ocremote.data.voice

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VoicePreferencesTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun sourceAndSeparateModelsSurviveReentryWithoutPersistingAnyCallTargetOrKey(): Unit = runBlocking {
        val file = temporary.root.resolve("voice.preferences_pb")
        suspend fun open(block: suspend (VoicePreferences) -> Unit) {
            val owner = SupervisorJob()
            val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(owner + Dispatchers.IO)) { file }
            try {
                block(VoicePreferences(store))
                assertTrue(store.data.first().asMap().keys.all { it.name in setOf("source", "server_model", "phone_model") })
            } finally { owner.cancelAndJoin() }
        }
        open { assertEquals(VoicePreferenceSelection(), it.read()) }
        open {
            it.model(VoiceCredentialSource.SERVER_BROKER, "gpt-live")
            it.source(VoiceCredentialSource.PHONE_OPENAI_KEY)
            it.model(VoiceCredentialSource.PHONE_OPENAI_KEY, "gpt-realtime")
        }
        open {
            val restored = it.read()
            assertEquals(VoiceCredentialSource.PHONE_OPENAI_KEY, restored.source)
            assertEquals("gpt-live", restored.model(VoiceCredentialSource.SERVER_BROKER))
            assertEquals("gpt-realtime", restored.model(VoiceCredentialSource.PHONE_OPENAI_KEY))
            it.source(VoiceCredentialSource.SERVER_BROKER)
        }
        open {
            assertEquals(VoiceCredentialSource.SERVER_BROKER, it.read().source)
            assertEquals("gpt-realtime", it.read().phoneModel)
        }
    }

    @Test fun missingAndLegacySessionSourcesRequireAnExplicitChoice(): Unit = runBlocking {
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
            assertFalse(dev.minios.ocremote.ui.screens.server.voiceReasoningSelectionReady(migrated,
                dev.minios.ocremote.ui.screens.server.VoiceReasoningModels(loaded = true),
                dev.minios.ocremote.ui.screens.server.VoicePhoneAccessState()))
            assertTrue(store.data.first().asMap().keys.none { it.name.contains("key") || it.name.contains("token") })
        } finally { owner.cancelAndJoin() }
    }

    @Test fun futureSourceDoesNotSilentlyActivatePhoneCredentials(): Unit = runBlocking {
        val owner = SupervisorJob()
        val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(owner + Dispatchers.IO)) {
            temporary.root.resolve("future.preferences_pb")
        }
        try {
            store.edit { it[stringPreferencesKey("source")] = "FUTURE_ACCOUNT" }
            assertEquals(VoiceCredentialSource.SERVER_BROKER, VoicePreferences(store).read().source)
            assertTrue(VoicePreferences(store).read().requiresSourceChoice)
        } finally { owner.cancelAndJoin() }
    }

    @Test fun reasoningChoiceAndModelsAreRememberedIndependentlyWithoutAnySecretOrTarget(): Unit = runBlocking {
        val owner = SupervisorJob()
        val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(owner + Dispatchers.IO)) {
            temporary.root.resolve("reasoning.preferences_pb")
        }
        try {
            val preferences = VoicePreferences(store)
            preferences.source(VoiceCredentialSource.SERVER_BROKER)
            preferences.model(VoiceCredentialSource.SERVER_BROKER, "gpt-live")
            val selected = VoiceReasoningSelection(VoiceReasoningSource.PHONE_RESPONSES, "server-model",
                "explicit-phone-model", "subscription-route")
            preferences.reasoning(selected)
            assertEquals(selected, VoicePreferences(store).reasoning())
            assertEquals("gpt-live", preferences.read().serverModel)
            assertEquals(VoiceCredentialSource.SERVER_BROKER, preferences.read().source)
            assertEquals(setOf("source", "server_model", "reasoning_source", "reasoning_server_model",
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
            preferences.source(VoiceCredentialSource.SERVER_BROKER)
            preferences.model(VoiceCredentialSource.SERVER_BROKER, "gpt-live")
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
            assertEquals(VoiceCredentialSource.SERVER_BROKER, preferences.read().source)
            assertEquals("gpt-live", preferences.read().serverModel)
            assertTrue(store.data.first().asMap().keys.none {
                it.name.contains("token") || it.name.contains("client_id") || it.name.contains("subject") || it.name.contains("host")
            })
        } finally { owner.cancelAndJoin() }
    }
}
