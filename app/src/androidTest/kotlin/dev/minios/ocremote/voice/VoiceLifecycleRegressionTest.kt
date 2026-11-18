package dev.minios.ocremote.voice

import androidx.activity.ComponentActivity
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.data.repository.ServerRepository
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.MessageImageCache
import dev.minios.ocremote.data.voice.VoiceApi
import dev.minios.ocremote.data.voice.VoicePreferences
import dev.minios.ocremote.di.NetworkModule
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.ui.screens.server.VoiceDialog
import dev.minios.ocremote.ui.screens.server.VoicePhase
import dev.minios.ocremote.ui.screens.server.VoiceViewModel
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/**
 * Actual Android VoiceDialog, VoiceViewModel, Main dispatcher and production OkHttp clients.
 * Only the broker is a fixture. No account, provider session, permission grant or audio capture.
 * NetworkModule creates the application-configured, factory-owned client (not HttpClient(engine),
 * which masks the historical copied-client engine-ownership bug); it is isolated from installed
 * app state and kept alive across both stop and ViewModelStore.clear().
 */
@RunWith(AndroidJUnit4::class)
class VoiceLifecycleRegressionTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun unavailableModelCannotBeSelectedOrStartedAndDismissedViewModelLeavesHttpHealthy() = withFixture { fixture ->
        fixture.assertHttpHealthy("before-voice")
        show(fixture)
        awaitCatalog(fixture)

        compose.onNodeWithText(label(R.string.voice_no_models)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(label(R.string.voice_start)).performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText(label(R.string.voice_select_model)).performScrollTo().performClick()
        compose.onNodeWithText(VoiceLoopbackBroker.MODEL).assertIsNotEnabled()
            .performTouchInput { click() }
        compose.onNodeWithText(label(R.string.voice_credentials_missing, VoiceLoopbackBroker.PROVIDER))
            .assertIsDisplayed()
        compose.runOnIdle { assertNull(fixture.vm.controller.state.value.selected) }
        // Send Back to the focused popup; Espresso's default root can select the obscured Activity.
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        compose.onNodeWithText(label(R.string.voice_start)).performScrollTo().assertIsNotEnabled()
            .performTouchInput { click() }
        compose.runOnIdle {
            assertEquals(VoicePhase.IDLE, fixture.vm.controller.state.value.phase)
            assertFalse(fixture.vm.controller.state.value.canStart)
            assertFalse(fixture.vm.controller.state.value.permissionDenied)
        }

        compose.onNodeWithText(label(R.string.close)).performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText(label(R.string.voice_title)).assertDoesNotExist()
        compose.runOnIdle { assertFalse(fixture.vm.controller.state.value.visible) }
        fixture.assertHttpHealthy("after-dialog-dismiss")
        clearViewModel(fixture)
        fixture.assertHttpHealthy("after-dismiss-and-clear")
        assertEquals(1, fixture.broker.requests.count { it == "GET ${VoiceLoopbackBroker.MODELS_PATH}" })
    }

    @Test
    fun androidStopCancelsInFlightCatalogAndResumeNeedsRefreshWhileSharedHttpSurvivesDispose() = withFixture { fixture ->
        fixture.assertHttpHealthy("before-background")
        fixture.broker.holdNextModels.set(true)
        show(fixture)
        fixture.broker.awaitHeldRequest()
        compose.onNodeWithText(label(R.string.voice_loading)).performScrollTo().assertIsDisplayed()

        // Real Activity ON_STOP; do not replace LocalLifecycleOwner with a synthetic registry.
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        runBlocking {
            withTimeout(TIMEOUT_MS) { fixture.vm.controller.state.first { it.phase == VoicePhase.IDLE } }
        }
        fixture.broker.awaitCancellation()
        val stopped = fixture.vm.controller.state.value
        assertTrue(stopped.visible)
        assertFalse(stopped.loaded)
        assertTrue(stopped.models.isEmpty())
        assertNull(stopped.error)
        fixture.assertHttpHealthy("after-android-stop")

        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitForIdle()
        compose.onNodeWithText(label(R.string.voice_start)).performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText(label(R.string.voice_refresh)).performScrollTo().assertIsEnabled()
        assertEquals("Resume must not silently restart voice/catalog IO", 1,
            fixture.broker.requests.count { it == "GET ${VoiceLoopbackBroker.MODELS_PATH}" })
        compose.onNodeWithText(label(R.string.voice_refresh)).performClick()
        awaitCatalog(fixture)
        compose.onNodeWithText(label(R.string.voice_start)).performScrollTo().assertIsNotEnabled()
        clearViewModel(fixture) // Also runs VoiceDialog's real onDispose, then VM.onCleared.
        fixture.assertHttpHealthy("after-background-and-clear")
        assertEquals(2, fixture.broker.requests.count { it == "GET ${VoiceLoopbackBroker.MODELS_PATH}" })
    }

    private fun show(fixture: Fixture) {
        compose.setContent {
            MaterialTheme {
                if (fixture.render.value) {
                    val state by fixture.vm.controller.state.collectAsState()
                    val connected by fixture.vm.connected.collectAsState()
                    if (state.visible) VoiceDialog(state, fixture.vm.controller, connected)
                }
            }
        }
        compose.runOnIdle { fixture.vm.controller.open() }
    }

    private fun awaitCatalog(fixture: Fixture) {
        compose.waitUntil(TIMEOUT_MS) { fixture.vm.controller.state.value.loaded }
        fixture.broker.assertHealthy()
        compose.runOnIdle {
            val state = fixture.vm.controller.state.value
            assertEquals(VoicePhase.IDLE, state.phase)
            assertNull(state.error)
            assertEquals(1, state.models.size)
            assertEquals(VoiceLoopbackBroker.MODEL, state.models.single().model)
            assertFalse(state.models.single().available)
        }
    }

    private fun clearViewModel(fixture: Fixture) {
        compose.runOnIdle { fixture.render.value = false }
        compose.waitForIdle()
        fixture.clearViewModel()
    }

    private fun withFixture(test: (Fixture) -> Unit) {
        val fixture = Fixture()
        try {
            test(fixture)
            fixture.broker.assertHealthy()
            assertTrue("Unavailable voice must never request a broker session",
                fixture.broker.requests.none { it.startsWith("POST ") })
        } finally {
            try {
                // Resume before asking Compose to settle; stopped activities do not produce frames.
                compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
                clearViewModel(fixture)
            } finally {
                fixture.close()
            }
        }
    }

    private fun label(id: Int, vararg arguments: Any) =
        compose.activity.getString(id, *arguments)

    private class Fixture : AutoCloseable {
        val broker = VoiceLoopbackBroker()
        val render = mutableStateOf(true)
        private val json = NetworkModule.provideJson()
        private val shared = NetworkModule.provideHttpClient(json)
        private val preferences = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
                transform(data.value).also { data.value = it }
        }
        private val context = InstrumentationRegistry.getInstrumentation().targetContext
        private val settings = SettingsRepository(preferences, json, context)
        private val repository = ServerRepository(preferences,
            OpenCodeApi(shared, json, settings, MessageImageCache(context)), json)
        private val sharedEngineJob = requireNotNull(shared.engine.coroutineContext[Job])
        private val store = ViewModelStore()
        val vm: VoiceViewModel
        private val vmJob: Job
        private val voiceEngineJob: Job

        init {
            val server = runBlocking { repository.addServer(broker.url, username = "") }
            val connections = ServerConnectionStateRepository().apply {
                updateConfigurations(listOf(server))
                updateConnectedServerIds(setOf(server.id))
            }
            vm = runBlocking(Dispatchers.Main.immediate) {
                VoiceViewModel(json, connections, SavedStateHandle(mapOf(
                    "serverId" to server.id, "sessionId" to "ses_fixture", "directory" to "/fixture",
                    "configurationRevision" to connections.configurationRevision(server.id), "locationRevision" to 0L,
                )), context, repository, preferences = VoicePreferences(preferences)).also { store.put("voice", it) }
            }
            vmJob = requireNotNull(vm.viewModelScope.coroutineContext[Job])
            // Read-only ownership inspection: do not replace the private API/client. Awaiting its
            // engine shutdown makes a missing api.close() fail, rather than vacuously proving that
            // an independently healthy application client survived a no-op disposal.
            val owner = VoiceViewModel::class.java.getDeclaredField("owner").apply { isAccessible = true }.get(vm)
            val api = owner.javaClass.getDeclaredField("api").apply { isAccessible = true }.get(owner)
            val brokerClient = VoiceApi::class.java.getDeclaredField("broker").apply { isAccessible = true }
                .get(api) as HttpClient
            assertNotSame("Voice must own a separate native HTTP engine", shared.engine, brokerClient.engine)
            voiceEngineJob = requireNotNull(brokerClient.engine.coroutineContext[Job])
            assertTrue(voiceEngineJob.isActive)
        }

        fun assertHttpHealthy(stage: String) = runBlocking {
            val nonce = "$stage-${UUID.randomUUID()}"
            assertTrue("Voice cleanup must not close the application-configured engine", sharedEngineJob.isActive)
            assertEquals(nonce, withTimeout(TIMEOUT_MS) {
                // Connection: close and a unique response prove fresh transport IO, not cached state.
                shared.get("${broker.url}/shared-health/$nonce").bodyAsText()
            })
            assertTrue(broker.requests.contains("GET /shared-health/$nonce"))
            broker.assertHealthy()
        }

        fun clearViewModel() = runBlocking {
            withContext(Dispatchers.Main.immediate) { store.clear() }
            withTimeout(TIMEOUT_MS) {
                vmJob.join()
                voiceEngineJob.join()
            }
            assertTrue("ViewModelStore.clear must cancel the real voice scope", vmJob.isCancelled)
            assertFalse("VM.onCleared must close its own broker engine", voiceEngineJob.isActive)
        }

        override fun close() {
            try {
                clearViewModel()
            } finally {
                try {
                    shared.close()
                    runBlocking { withTimeout(TIMEOUT_MS) { sharedEngineJob.join() } }
                } finally {
                    broker.close()
                }
            }
        }
    }

    private companion object {
        const val TIMEOUT_MS = 5_000L
    }
}
