package dev.minios.ocremote.data.repository

import android.content.ContextWrapper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import dev.minios.ocremote.BuildConfig
import dev.minios.ocremote.data.api.fixtureClient
import dev.minios.ocremote.data.api.FixtureEngine
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.MessageImageCache
import dev.minios.ocremote.domain.model.LocalServerChannel
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

// Preference/data retention is shared even when Play blocks local-runtime execution.
class LocalRuntimePreferencesTest {
    @get:Rule val temporary = TemporaryFolder()
    private val context = object : ContextWrapper(null) {
        override fun getCacheDir(): java.io.File = temporary.root
    }

    @Test fun `absent or invalid preference migrates to v1 without claiming installation and choices persist`(): Unit = runBlocking {
        val file = temporary.root.resolve("settings.preferences_pb")
        suspend fun open(restoredChannel: String? = null, block: suspend (SettingsRepository) -> Unit) {
            val owner = SupervisorJob()
            val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(owner + Dispatchers.IO)) { file }
            try {
                restoredChannel?.let { channel -> store.edit { it[SettingsRepository.LOCAL_SERVER_CHANNEL_KEY] = channel } }
                block(SettingsRepository(store, Json, context))
            } finally { owner.cancelAndJoin() }
        }
        open { settings ->
            assertEquals(LocalServerChannel.V1, settings.localServerChannel.first())
            settings.setLocalSetupCompleted(true)
            assertEquals(LocalServerChannel.V1, settings.localServerChannel.first())
        }
        for (channel in listOf(LocalServerChannel.V2, LocalServerChannel.V1, LocalServerChannel.V2)) {
            open { it.setLocalServerChannel(channel) }
            open {
                // Full can select a runtime; Play's setter cannot enable or change it.
                assertEquals(if (BuildConfig.IS_PLAY) LocalServerChannel.V1 else channel, it.localServerChannel.first())
                assertTrue(it.localSetupCompleted.first())
            }
        }
        open(restoredChannel = "v2") { settings ->
            // A restored value is retained as data, not treated as permission to run a runtime.
            settings.setLocalServerChannel(LocalServerChannel.V1)
            assertEquals(if (BuildConfig.IS_PLAY) LocalServerChannel.V2 else LocalServerChannel.V1,
                settings.localServerChannel.first())
        }
        assertEquals(LocalServerChannel.V1, LocalServerChannel.fromPreference("v3"))
        assertNull(LocalServerChannel.fromVersion(null))
    }

    @Test fun `branch choices and automatic local ensure retain existing server identity credentials and user settings`(): Unit = runBlocking {
        val owner = SupervisorJob()
        val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(owner + Dispatchers.IO)) { temporary.root.resolve("retained.preferences_pb") }
        val client = fixtureClient(FixtureEngine { error("No HTTP request expected") }, Json)
        try {
            val settings = SettingsRepository(store, Json, context)
            val api = OpenCodeApi(client, Json, settings, MessageImageCache(context))
            val servers = ServerRepository(store, api, Json)
            val id = servers.addServer("http://127.0.0.1:4096/", "retained-user", "retained-password", "My server", false).id
            val before = servers.getServer(id)
            settings.setLocalProxyEnabled(true)
            settings.setLocalProxyUrl("http://proxy.test:8080")
            for (channel in listOf(LocalServerChannel.V1, LocalServerChannel.V2, LocalServerChannel.V1)) {
                settings.setLocalServerChannel(channel)
                val result = servers.upsertLocalServer(LocalServerManager.LOCAL_SERVER_URL, "different", "different-secret", "Local", preserveExisting = true)
                assertEquals(before, result.server)
                assertEquals(before, servers.getServer(id))
                assertTrue(result.removedServerIds.isEmpty())
                assertEquals(1, servers.getAllServers().first().size)
                assertTrue(settings.localProxyEnabled.first())
                assertEquals("http://proxy.test:8080", settings.localProxyUrl.first())
            }
            store.edit { it[SettingsRepository.LOCAL_SERVER_CHANNEL_KEY] = "$(exit 1)" }
            assertEquals(LocalServerChannel.V1, settings.localServerChannel.first())
            assertEquals(before, servers.getServer(id))
        } finally { client.close(); owner.cancelAndJoin() }
    }
    @Test fun `launch options persist atomically without changing the selected branch`(): Unit = runBlocking {
        var writes = 0
        val store = object : androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences> {
            override val data = kotlinx.coroutines.flow.MutableStateFlow(androidx.datastore.preferences.core.emptyPreferences())
            override suspend fun updateData(transform: suspend (androidx.datastore.preferences.core.Preferences) -> androidx.datastore.preferences.core.Preferences): androidx.datastore.preferences.core.Preferences {
                writes++
                return transform(data.value).also { data.value = it }
            }
        }
        val settings = SettingsRepository(store, Json, context)
        val before = settings.localRuntimeLaunchConfiguration.first()
        settings.setLocalLaunchOptions(before.copy(channel = LocalServerChannel.V2, proxyEnabled = true,
            proxyUrl = " http://proxy.test:8080 ", noProxy = " localhost, 127.0.0.1, ", allowLan = true,
            username = " local-user ", password = " fixture-password ", background = false, timeoutSec = 999), autoStart = true)
        val after = settings.localRuntimeLaunchConfiguration.first()
        if (BuildConfig.IS_PLAY) {
            assertEquals(0, writes)
            assertEquals(before, after)
        } else {
            assertEquals(1, writes)
            assertEquals(LocalServerChannel.V1, after.channel)
            assertTrue(after.proxyEnabled)
            assertTrue(after.allowLan)
            assertEquals("http://proxy.test:8080", after.proxyUrl)
            assertEquals("localhost,127.0.0.1", after.noProxy)
            assertEquals("local-user", after.username)
            assertEquals("fixture-password", after.password)
            assertFalse(after.background)
            assertFalse(settings.localServerAutoStart.first())
            assertEquals(120, after.timeoutSec)
        }
    }

    @Test fun v2PasswordIsCreatedOnceAndPreservesExistingSettings(): Unit = runBlocking {
        val owner = SupervisorJob()
        val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(owner + Dispatchers.IO)) {
            temporary.root.resolve("v2-password.preferences_pb")
        }
        try {
            val settings = SettingsRepository(store, Json, context)
            if (BuildConfig.IS_PLAY) {
                assertTrue(runCatching { settings.ensureLocalV2Password() }.isFailure)
                assertEquals("", settings.localServerPassword.first())
                return@runBlocking
            }
            settings.setLocalServerUsername("retained-v1-user")
            settings.setLocalProxyUrl("http://proxy.test:8080")
            val passwords = coroutineScope {
                List(3) { async(Dispatchers.IO) { settings.ensureLocalV2Password() } }.awaitAll()
            }
            assertEquals(1, passwords.distinct().size)
            assertTrue(passwords.first().length >= 32)
            assertEquals(passwords.first(), settings.localServerPassword.first())
            assertEquals("retained-v1-user", settings.localServerUsername.first())
            assertEquals("http://proxy.test:8080", settings.localProxyUrl.first())
            settings.setLocalServerPassword("existing-fixture-password")
            assertEquals("existing-fixture-password", settings.ensureLocalV2Password())
        } finally { owner.cancelAndJoin() }
    }

}
