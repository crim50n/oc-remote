package dev.minios.ocremote

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.data.api.GenerationFiles
import dev.minios.ocremote.data.api.MessageImageCache
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocol
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.di.NetworkModule
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.ui.screens.server.GenerationViewModel
import dev.minios.ocremote.ui.screens.server.LegacyDiagnosticsViewModel
import dev.minios.ocremote.ui.screens.server.SavedPermissionsViewModel
import dev.minios.ocremote.ui.screens.server.ServerEnvironmentViewModel
import dev.minios.ocremote.ui.screens.server.ServerExtensionsViewModel
import dev.minios.ocremote.ui.screens.server.ServerSettingsCapabilitiesViewModel
import dev.minios.ocremote.ui.screens.server.ServerSettingsScreen
import dev.minios.ocremote.ui.screens.server.WebSearchViewModel
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngineBase
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.callContext
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import io.ktor.util.date.GMTDate
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/** Real screen/VM admission and lifetime; only persistence and HTTP peers are fixtures. */
class AdditionalApiSettingsTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun text(id: Int) = compose.onNodeWithText(context.getString(id))

    @Test fun defaultOffV2KeepsCoreNavigationWithoutVoiceSettings() = withFixture { fixture ->
        show(fixture)
        assertExtrasAbsent()
        text(R.string.voice_title).assertDoesNotExist()
        listOf(R.string.server_environment_title, R.string.extensions_title,
            R.string.server_settings_providers, R.string.server_settings_models,
            R.string.server_settings_mcp).forEach { text(it).performScrollTo().assertIsEnabled() }
        compose.onNode(hasText("Usage limits") or hasText("Ограничения использования")).assertDoesNotExist()
        compose.onNode(isToggleable()).assertIsOff()
        captureServerSettings()
        assertEquals(listOf("/api/info"), fixture.requests.toList())
    }

    @Test fun v1ToggleExposesOnlyItsExtrasAndDoesNotProbeThem() = withFixture(ServerProtocol.V1) { fixture ->
        show(fixture)
        text(R.string.legacy_diagnostics_title).assertDoesNotExist()
        text(R.string.server_environment_title).assertDoesNotExist()
        text(R.string.voice_title).assertDoesNotExist()
        compose.onNode(isToggleable()).performClick().assertIsOn()
        text(R.string.legacy_diagnostics_title).performScrollTo().assertIsEnabled()
        text(R.string.server_environment_title).performScrollTo().assertIsEnabled()
        text(R.string.generation_title).assertDoesNotExist()
        text(R.string.websearch_title).assertDoesNotExist()
        compose.onNode(isToggleable()).performClick().assertIsOff()
        text(R.string.legacy_diagnostics_title).assertDoesNotExist()
        text(R.string.server_environment_title).assertDoesNotExist()
        assertEquals(listOf("/api/info", "/global/health"), fixture.requests.toList())
    }

    @Test fun disablingWhileSearchIsPendingKeepsDialogDraftAndCompletedResultThenBlocksReentry() =
        withFixture(online = true) { fixture ->
            show(fixture)
            assertExtrasAbsent()
            compose.onNode(isToggleable()).performClick().assertIsOn()
            text(R.string.generation_title).assertExists()
            text(R.string.saved_permissions_title).assertExists()
            text(R.string.server_settings_providers).assertIsEnabled()
            text(R.string.websearch_title).performScrollTo().performClick()
            compose.waitUntil(10_000) { fixture.search.state.value.providersLoaded }
            text(R.string.websearch_query).performScrollTo().performTextInput("Keep this pending question")
            text(R.string.websearch_search).performScrollTo().performClick()
            runBlocking { withTimeout(10_000) { fixture.searchEntered.await() } }
            // Models another Settings window changing the shared installation preference while
            // this modal owns touch/focus. Do not dismiss/recreate the workflow to toggle it.
            fixture.enabled(false)
            compose.waitUntil(10_000) { !fixture.capabilities.additionalApiFeatures.value }
            compose.onNodeWithText("Keep this pending question").assertExists()
            assertTrue(fixture.search.state.value.visible)
            assertTrue(fixture.search.state.value.busy)
            fixture.releaseSearch.complete(Unit)
            compose.waitUntil(10_000) { fixture.search.state.value.response != null }
            compose.onNodeWithText("Retained fixture result").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Keep this pending question").performScrollTo().assertExists()
            text(R.string.close).assertIsDisplayed().performClick()
            assertExtrasAbsent()
            compose.runOnIdle { fixture.search.controller.open() }
            assertFalse(fixture.search.state.value.visible)
            compose.onNode(isToggleable()).performClick().assertIsOn()
            text(R.string.websearch_title).performScrollTo().performClick()
            compose.onNodeWithText("Keep this pending question").assertExists()
            assertEquals(1, fixture.requests.count { it == "/api/websearch" })
            assertTrue(fixture.requests.all {
                it in setOf("/api/info", "/api/websearch/provider", "/api/websearch")
            })
        }

    private fun assertExtrasAbsent() {
        listOf(R.string.generation_title, R.string.websearch_title, R.string.saved_permissions_title,
            R.string.legacy_diagnostics_title).forEach {
            text(it).assertDoesNotExist()
        }
    }

    private fun captureServerSettings() {
        if (InstrumentationRegistry.getArguments().getString("captureServerSettings") != "true") return
        text(R.string.extensions_title).performScrollTo().assertIsDisplayed()
        compose.waitForIdle()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val screenshot = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(instrumentation.targetContext.cacheDir, "server-settings-without-usage.png")
                .outputStream().use { check(screenshot.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            screenshot.recycle()
        }
    }

    private fun show(fixture: Fixture) {
        compose.setContent {
            val amoled = InstrumentationRegistry.getArguments().getString("verifyAmoled") == "true"
            OpenCodeTheme(darkTheme = amoled, amoledDark = amoled) {
                if (fixture.render.value) CompositionLocalProvider(LocalViewModelStoreOwner provides fixture) {
                    Column {
                        // Small settings preference UI fixture, sharing the actual repository with
                        // every production VM. No test-only gate or controller canOpen override.
                        val enabled by fixture.capabilities.additionalApiFeatures.collectAsState()
                        val scope = rememberCoroutineScope()
                        ListItem(
                            headlineContent = { Text(stringResource(R.string.settings_additional_api_features)) },
                            trailingContent = { Switch(enabled, { value ->
                                scope.launch { fixture.settings.setAdditionalApiFeatures(value) }
                            }) },
                        )
                        Box(Modifier.weight(1f)) {
                            ServerSettingsScreen({}, {}, {}, {}, isServerConnected = fixture.online,
                                extensionsViewModel = fixture.extensions, environmentViewModel = fixture.environment,
                                capabilitiesViewModel = fixture.capabilities)
                        }
                    }
                }
            }
        }
    }

    private fun withFixture(
        protocol: ServerProtocol = ServerProtocol.V2,
        online: Boolean = false,
        test: (Fixture) -> Unit,
    ) {
        val fixture = Fixture(protocol, online)
        try { test(fixture) } finally {
            compose.runOnIdle { fixture.render.value = false }
            compose.waitForIdle()
            fixture.close()
        }
    }

    private class Fixture(val protocol: ServerProtocol, val online: Boolean) : ViewModelStoreOwner {
        override val viewModelStore = ViewModelStore()
        val render = mutableStateOf(true)
        val requests = CopyOnWriteArrayList<String>()
        val searchEntered = CompletableDeferred<Unit>()
        val releaseSearch = CompletableDeferred<Unit>()
        private val base = InstrumentationRegistry.getInstrumentation().targetContext
        private val root = File(base.cacheDir, "additional-api-${UUID.randomUUID()}").apply { check(mkdirs()) }
        private val context = object : ContextWrapper(base) {
            override fun getCacheDir() = root
        }
        private val json = NetworkModule.provideJson()
        private val store = object : DataStore<Preferences> {
            private val mutex = Mutex()
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences) = mutex.withLock {
                transform(data.value).also { data.value = it }
            }
        }
        val settings = SettingsRepository(store, json, context)
        // In-process engine: no DNS, real servers, provider calls, or model execution.
        private val engine = object : HttpClientEngineBase("additional-api-ui") {
            override val config = HttpClientEngineConfig()
            override val dispatcher = Dispatchers.IO
            @OptIn(io.ktor.util.InternalAPI::class)
            override suspend fun execute(data: HttpRequestData): HttpResponseData {
                val path = data.url.encodedPath
                requests += path
                val body = when (path) {
                    "/api/info" -> if (protocol == ServerProtocol.V2) """{"version":"2.2.5"}""" else "{}"
                    "/global/health" -> """{"healthy":true,"version":"1.19.5"}"""
                    "/api/websearch/provider" -> """{"data":[{"id":"fixture","name":"Fixture"}]}"""
                    "/api/websearch" -> {
                        searchEntered.complete(Unit)
                        releaseSearch.await()
                        """{"data":{"providerID":"fixture","results":[{"url":"https://fixture.invalid/result","title":"Retained fixture result","content":"Fixture answer","time":{}}]}}"""
                    }
                    else -> error("Unexpected fixture request: $path")
                }
                return HttpResponseData(if (path == "/api/info" && protocol == ServerProtocol.V1)
                    HttpStatusCode.NotFound else HttpStatusCode.OK, GMTDate(),
                    headersOf(HttpHeaders.ContentType, "application/json"), HttpProtocolVersion.HTTP_1_1,
                    ByteReadChannel(body), callContext())
            }
        }
        private val client = HttpClient(engine) { install(ContentNegotiation) { json(json) } }
        private val api = OpenCodeApi(client, json, settings, MessageImageCache(context))
        private val server = ServerConfig(id = UUID.randomUUID().toString(), url = "https://${UUID.randomUUID()}.invalid")
        private val conn = ServerConnection.from(server.url, server.username, server.password)
        private val connections = ServerConnectionStateRepository().apply {
            updateConfigurations(listOf(server))
        }
        private fun handle() = SavedStateHandle(mapOf("serverId" to server.id, "serverUrl" to server.url))
        lateinit var capabilities: ServerSettingsCapabilitiesViewModel
        lateinit var extensions: ServerExtensionsViewModel
        lateinit var environment: ServerEnvironmentViewModel
        lateinit var search: WebSearchViewModel

        init {
            runBlocking { withTimeout(10_000) { api.serverProtocol(conn) } }
            runBlocking(Dispatchers.Main.immediate) {
                // Protocol is cached before construction so each fixture resolves the intended UI.
                capabilities = keep(ServerSettingsCapabilitiesViewModel(handle(), api, connections, settings))
                extensions = keep(ServerExtensionsViewModel(handle(), api, connections))
                environment = keep(ServerEnvironmentViewModel(handle(), api, connections, settings))
                if (protocol == ServerProtocol.V2) {
                    keep(SavedPermissionsViewModel(handle(), api, connections, settings))
                    keep(GenerationViewModel(handle(), api, GenerationFiles(context), connections, settings))
                    search = keep(WebSearchViewModel(client, json, api, connections, handle(), settings))
                } else keep(LegacyDiagnosticsViewModel(handle(), api, connections, settings))
                if (online) connections.updateConnectedServerIds(setOf(server.id))
            }
        }

        private fun <T : ViewModel> keep(vm: T): T = vm.also {
            viewModelStore.put("androidx.lifecycle.ViewModelProvider.DefaultKey:${vm.javaClass.canonicalName}", vm)
        }

        fun enabled(value: Boolean) = runBlocking { settings.setAdditionalApiFeatures(value) }
        fun close() = runBlocking {
            releaseSearch.complete(Unit)
            withContext(Dispatchers.Main.immediate) { viewModelStore.clear() }
            client.close()
            withTimeout(10_000) { client.coroutineContext[Job]!!.join() }
            check(root.deleteRecursively())
        }
    }
}
