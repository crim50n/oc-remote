package dev.minios.ocremote.ui.screens.server

import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import dev.minios.ocremote.data.api.FixtureEngine
import dev.minios.ocremote.data.api.FixtureResponse
import dev.minios.ocremote.data.api.MessageImageCache
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocolRegistry
import dev.minios.ocremote.data.api.fixtureClient
import dev.minios.ocremote.data.repository.SettingsRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ServerExtensionsProtocolTest {
    @get:Rule val temporary = TemporaryFolder()
    private val json = Json { ignoreUnknownKeys = true }
    private val conn = ServerConnection("https://extensions-settings.example", null)

    private suspend fun fixture(v2: Boolean, block: suspend CoroutineScope.(OpenCodeApi, FixtureEngine, CompletableDeferred<Unit>) -> Unit) = coroutineScope {
        ServerProtocolRegistry.clear()
        val release = CompletableDeferred<Unit>()
        val context = object : ContextWrapper(null) { override fun getCacheDir() = temporary.root }
        val store = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
                transform(data.value).also { data.value = it }
        }
        val engine = FixtureEngine { request ->
            when (request.url.encodedPath) {
                "/api/info" -> {
                    release.await()
                    if (v2) FixtureResponse("""{"version":"2.2.5"}""") else FixtureResponse("{}", 404)
                }
                "/global/health" -> FixtureResponse("""{"healthy":true,"version":"1.19.5"}""")
                "/skill" -> FixtureResponse("""[{"name":"review","location":"/skills/review","content":"Review"}]""")
                "/api/skill" -> FixtureResponse("""{"data":[{"id":"skill-id","name":"review","path":"/skills/review","content":"Review"}]}""")
                "/api/plugin" -> {
                    assertTrue("V1 must never read plugins", v2)
                    FixtureResponse("""{"data":[]}""")
                }
                else -> error("Unexpected request ${request.url}")
            }
        }
        try {
            fixtureClient(engine, json).use { client ->
                block(OpenCodeApi(client, json, SettingsRepository(store, json, context), MessageImageCache(context)), engine, release)
            }
        } finally { ServerProtocolRegistry.clear() }
    }

    @Test fun legacySkillsStayAvailableAndPluginSelectionIsRejectedBeforeAndAfterDetection() = runBlocking {
        fixture(false) { api, engine, release ->
            val controller = ServerExtensionsController(this, api, conn, { true })
            controller.open()
            controller.setCatalog(ExtensionCatalog.PLUGINS)
            assertEquals(ExtensionCatalog.SKILLS, controller.state.value.catalog)
            release.complete(Unit)
            val skills = withTimeout(5000) { controller.state.first { it.loaded && !it.loading } }
            assertTrue(skills.visible)
            assertFalse(skills.v2)
            assertEquals("review", skills.skills.single().name)
            controller.setCatalog(ExtensionCatalog.PLUGINS)
            controller.checkUpdates()
            assertEquals(ExtensionCatalog.SKILLS, controller.state.value.catalog)
            assertFalse(engine.requests.any { "/plugin" in it.url.encodedPath })
            controller.close()
        }
    }

    @Test fun modernProtocolAddsPluginsWithoutRemovingSkills() = runBlocking {
        fixture(true) { api, engine, release ->
            val controller = ServerExtensionsController(this, api, conn, { true })
            release.complete(Unit)
            controller.open()
            val skills = withTimeout(5000) { controller.state.first { it.loaded && !it.loading } }
            assertTrue(skills.v2)
            assertEquals("review", skills.skills.single().name)
            controller.setCatalog(ExtensionCatalog.PLUGINS)
            withTimeout(5000) { controller.state.first { it.loaded && !it.loading } }
            assertEquals(ExtensionCatalog.PLUGINS, controller.state.value.catalog)
            assertEquals(1, engine.requests.count { it.url.encodedPath == "/api/plugin" })
            controller.close()
        }
    }

    @Test fun offlineExtensionsRetainConfirmedMatchingProtocolWithoutNetworkReads() = runBlocking {
        fixture(true) { api, engine, release ->
            release.complete(Unit)
            var online = true
            var matching = true
            val controller = ServerExtensionsController(this, api, conn, { online },
                knownProtocol = { ServerProtocolRegistry.knownProtocol(conn).takeIf { matching } })
            controller.open()
            withTimeout(5000) { controller.state.first { it.loaded && !it.loading } }
            controller.close()
            online = false
            val reads = engine.requests.size
            controller.open()
            controller.connectionChanged(false)
            assertTrue(controller.state.value.v2)
            controller.setCatalog(ExtensionCatalog.PLUGINS)
            assertEquals(ExtensionCatalog.PLUGINS, controller.state.value.catalog)
            assertEquals(reads, engine.requests.size)
            matching = false
            controller.connectionChanged(false)
            assertFalse(controller.state.value.v2)
            assertEquals(ExtensionCatalog.SKILLS, controller.state.value.catalog)
            controller.close()
        }
    }
}
