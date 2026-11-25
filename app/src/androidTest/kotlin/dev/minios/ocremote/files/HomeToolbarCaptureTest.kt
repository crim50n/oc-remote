package dev.minios.ocremote.files

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.content.res.Configuration
import android.graphics.Bitmap
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.data.api.MessageImageCache
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.repository.DiagnosticLogRepository
import dev.minios.ocremote.data.repository.LocalServerManager
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.data.repository.ServerEventStore
import dev.minios.ocremote.data.repository.ServerRepository
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.data.update.UpdateRepository
import dev.minios.ocremote.di.NetworkModule
import dev.minios.ocremote.ui.components.GlobalFileTransfers
import dev.minios.ocremote.ui.screens.home.HomeScreen
import dev.minios.ocremote.ui.screens.home.HomeViewModel
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.Locale

class HomeToolbarCaptureTest {
    @get:Rule val compose = createComposeRule()

    @Test fun mobileHomeOverflowOpensDownloadsWithoutStartingTransfer() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val locale = Locale.forLanguageTag("ru-RU")
        fun russian(config: Configuration) = Configuration(config).apply {
            setLocale(locale)
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_YES
        }
        val labels = context.createConfigurationContext(russian(context.resources.configuration))
        val files = File(context.cacheDir, "home-toolbar-capture").apply { mkdirs() }
        val isolated = object : ContextWrapper(context) {
            override fun getFilesDir() = File(files, "files").apply { mkdirs() }
            override fun getCacheDir() = File(files, "cache").apply { mkdirs() }
            override fun getNoBackupFilesDir() = File(files, "no-backup").apply { mkdirs() }
        }
        val app = object : Application() {
            init { attachBaseContext(context) }
            override fun bindService(service: Intent, conn: ServiceConnection, flags: Int) = false
            override fun unbindService(conn: ServiceConnection) = Unit
        }
        val preferences = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
                transform(data.value).also { data.value = it }
        }
        val json = NetworkModule.provideJson()
        val client = NetworkModule.provideHttpClient(json)
        val settings = SettingsRepository(preferences, json, isolated)
        val api = OpenCodeApi(client, json, settings, MessageImageCache(isolated))
        val repository = ServerRepository(preferences, api, json)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val manager = fixtureFileTransfers(isolated, api, ServerConnectionStateRepository(), scope)
        val store = ViewModelStore()
        var openedTabs = 0
        var openedVoice = 0
        fun text(id: Int) = compose.onNodeWithText(labels.getString(id))
        fun capture(name: String) {
            if (InstrumentationRegistry.getArguments().getString("viewerIdentity") != "true") return
            compose.waitForIdle()
            val frame = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
            try {
                File(context.cacheDir, "viewer-capture/$name.png").apply { parentFile!!.mkdirs() }
                    .outputStream().use { check(frame.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally { frame.recycle() }
        }
        try {
            runBlocking {
                settings.setShowLocalRuntime(false)
                repository.addServer("http://127.0.0.1:1", name = "OpenCode")
            }
            lateinit var model: HomeViewModel
            compose.runOnIdle {
                model = HomeViewModel(app, repository, api, LocalServerManager(isolated, json), settings,
                    DiagnosticLogRepository(preferences, json, isolated), UpdateRepository(isolated, client, json, preferences),
                    ServerEventStore(scope))
                store.put("home-toolbar", model)
            }
            compose.setContent {
                val host = LocalContext.current
                val config = LocalConfiguration.current
                val registry = checkNotNull(LocalActivityResultRegistryOwner.current)
                val localized = remember(host, config) { host.createConfigurationContext(russian(config)) }
                CompositionLocalProvider(
                    LocalContext provides localized,
                    LocalConfiguration provides localized.resources.configuration,
                    LocalActivityResultRegistryOwner provides registry,
                ) {
                    OpenCodeTheme(darkTheme = true) {
                        GlobalFileTransfers(manager, false, {}) {
                            HomeScreen(
                                openTabCount = 12,
                                onOpenTabs = { openedTabs++ },
                                onOpenVoice = { openedVoice++ },
                                viewModel = model,
                            )
                        }
                    }
                }
            }
            compose.waitUntil(5_000) { !model.uiState.value.isLoading && manager.localFilesReady.value }
            text(R.string.sync_conflict_area_servers).assertIsDisplayed()
            compose.onNodeWithContentDescription(labels.getString(R.string.session_tabs_count, 12))
                .assertIsDisplayed().performClick()
            compose.runOnIdle { assertEquals(1, openedTabs) }
            capture("04-home-toolbar-ru-dark")
            val toolbarOverflow = compose.onAllNodesWithContentDescription(labels.getString(R.string.more_options))
                .fetchSemanticsNodes().minBy { it.boundsInRoot.top }
            compose.onNode(SemanticsMatcher("mobile toolbar overflow") { it.id == toolbarOverflow.id }).performClick()
            val popup = hasAnyAncestor(isPopup())
            listOf(R.string.home_add_server, R.string.downloads_title, R.string.voice_transcript_assistant,
                R.string.settings_title, R.string.about_title)
                .forEach { compose.onNode(hasText(labels.getString(it)) and popup).assertIsDisplayed() }
            capture("05-home-overflow-ru-dark")
            compose.onNode(hasText(labels.getString(R.string.voice_transcript_assistant)) and popup).performClick()
            compose.runOnIdle { assertEquals(1, openedVoice) }
            compose.onNode(SemanticsMatcher("mobile toolbar overflow") { it.id == toolbarOverflow.id }).performClick()
            compose.onNode(hasText(labels.getString(R.string.downloads_title)) and popup).performClick()
            text(R.string.downloads_title).assertIsDisplayed()
            text(R.string.global_transfers_empty).assertIsDisplayed()
            compose.onNodeWithTag("activeTransferBar").assertDoesNotExist()
            compose.runOnIdle {
                assertTrue(manager.transfers.value.isEmpty())
                assertTrue(manager.openRequests.value.isEmpty())
            }
            capture("06-home-downloads-empty-ru-dark")
        } finally {
            compose.runOnIdle { store.clear() }
            scope.cancel()
            client.close()
        }
    }
}
