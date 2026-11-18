package dev.minios.ocremote.distribution

import android.content.ContextWrapper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import dev.minios.ocremote.BuildConfig
import dev.minios.ocremote.data.repository.SettingsRepository
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DistributionPolicyTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun `flavor identity and capability defaults are consistent`() {
        val expected = "dev.minios.ocremote" + (if (BuildConfig.IS_PLAY) ".play" else "") +
            (if (BuildConfig.DEBUG) ".debug" else "")
        assertEquals(expected, BuildConfig.APPLICATION_ID)
        assertEquals(!BuildConfig.IS_PLAY, DistributionPolicy.LOCAL_RUNTIME)
        assertEquals(!BuildConfig.IS_PLAY, DistributionPolicy.APK_INSTALL)
        assertEquals(!BuildConfig.IS_PLAY, DistributionPolicy.SELF_UPDATE)
        assertEquals(!BuildConfig.IS_PLAY, DistributionPolicy.SERVER_GUI)
    }

    @Test fun `restored enabled preferences cannot grant local lifecycle in Play`(): Unit = runBlocking {
        val owner = SupervisorJob()
        val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(owner + Dispatchers.IO)) {
            temporary.root.resolve("restored.preferences_pb")
        }
        try {
            // Simulate a backup/sync/manual restoration, bypassing all public setters.
            store.edit {
                it[booleanPreferencesKey("show_local_runtime")] = true
                it[booleanPreferencesKey("local_server_auto_start")] = true
                it[booleanPreferencesKey("local_setup_completed")] = true
            }
            val settings = SettingsRepository(store, Json, ContextWrapper(null))
            assertEquals(!BuildConfig.IS_PLAY, settings.showLocalRuntime.first())
            assertEquals(!BuildConfig.IS_PLAY, settings.localServerAutoStart.first())
            settings.setShowLocalRuntime(true)
            settings.setLocalServerAutoStart(true)
            assertEquals(!BuildConfig.IS_PLAY, settings.showLocalRuntime.first())
            assertEquals(!BuildConfig.IS_PLAY, settings.localServerAutoStart.first())
            assertTrue("Do not destructively migrate the source preferences", settings.localSetupCompleted.first())
        } finally { owner.cancelAndJoin() }
    }

    @Test fun `Play transport is TLS or exact loopback only while full retains LAN`() {
        val allowed = listOf("https://server.test:8443/api", "wss://server.test/socket", "http://127.0.0.1:4096",
            "ws://localhost:4096/pty", "http://[::1]:4096")
        allowed.forEach { assertTrue(it, DistributionPolicy.allowsTransport(it, play = true)) }
        val blocked = listOf("http://server.test", "ws://192.168.1.2/pty", "http://127.1", "http://127.0.0.2",
            "http://localhost.evil.test", "http://localhost@evil.test", "http://127.0.0.1.evil.test", "http://2130706433",
            "https://user:password@server.test", "file:///etc/passwd", "data:text/html,hi", "javascript:alert(1)")
        blocked.forEach { assertFalse(it, DistributionPolicy.allowsTransport(it, play = true)) }
        assertTrue(DistributionPolicy.allowsTransport("http://192.168.1.2:4096", play = false))
        assertTrue(DistributionPolicy.allowsTransport("ws://server.test", play = false))
    }

    @Test fun `web credentials use exact scheme host port with no prefix or userinfo tricks`() {
        val base = "https://server.test/proxy"
        listOf("https://server.test:443/session/a", "https://SERVER.test/api").forEach {
            assertTrue(WebOriginPolicy.sameOrigin(base, it))
        }
        listOf("https://server.test.evil.test", "http://server.test", "https://server.test:444",
            "https://server.test@evil.test", "https://user@server.test", "//server.test/path").forEach {
            assertFalse(it, WebOriginPolicy.sameOrigin(base, it))
        }
    }
}
