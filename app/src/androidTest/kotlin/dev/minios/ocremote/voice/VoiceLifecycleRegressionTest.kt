package dev.minios.ocremote.voice

import android.content.ContextWrapper
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.data.voice.OPENAI_TEXT_ENDPOINT
import dev.minios.ocremote.data.voice.PhoneModelDiscovery
import dev.minios.ocremote.data.voice.PhoneVoiceKey
import dev.minios.ocremote.data.voice.PhoneVoiceKeyStore
import dev.minios.ocremote.data.voice.VoicePreferences
import dev.minios.ocremote.di.NetworkModule
import dev.minios.ocremote.distribution.DistributionPolicy
import dev.minios.ocremote.ui.screens.server.VoicePhase
import dev.minios.ocremote.ui.screens.server.VoiceScreen
import dev.minios.ocremote.ui.screens.server.VoiceSessionOwner
import dev.minios.ocremote.ui.screens.server.VoiceViewModel
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.engine.okhttp.OkHttpConfig
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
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
import java.io.File
import java.io.IOException
import java.net.Proxy
import java.util.UUID

/** Actual VoiceScreen, ViewModel, key store, and OkHttp. Only the phone catalog host is a fixture. */
@RunWith(AndroidJUnit4::class)
class VoiceLifecycleRegressionTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun unavailableModelCannotBeSelectedOrStartedAndDismissedViewModelLeavesHttpHealthy() = withFixture { fixture ->
        fixture.assertHttpHealthy("before-voice")
        fixture.endpoint.pauseModelResponse().use {
            show(fixture)
            awaitKeyDuringCatalog(fixture)
        }
        awaitCatalog(fixture)
        assertEquals("Initial open must load the saved-key catalog once", 1, fixture.catalogRequests)

        compose.onNodeWithTag("voiceSavedModelUnavailable").performScrollTo().assertIsDisplayed()
        val done = compose.onNodeWithTag("voiceSetupDone")
        done.assertIsNotEnabled().performTouchInput { click() }
        compose.onNodeWithText(SAVED_MODEL).performScrollTo().performClick()
        compose.onNodeWithText(VoiceLoopbackCatalog.MODEL).assertIsDisplayed().assertIsEnabled()
        // The saved ID remains visible on the field, but cannot be picked from this catalog.
        compose.onNode(hasText(SAVED_MODEL) and hasAnyAncestor(hasTestTag("voiceSettingsChoices")))
            .assertDoesNotExist()
        compose.onNode(hasContentDescription(compose.activity.getString(R.string.close)) and
            hasAnyAncestor(hasTestTag("voiceSettingsDialog"))).performClick()
        compose.runOnIdle {
            fixture.vm.selectModel(SAVED_MODEL)
            fixture.vm.requestStart { throw AssertionError("An unavailable model cannot request microphone permission") }
            assertEquals(VoicePhase.IDLE, fixture.vm.controller.state.value.phase)
            assertFalse(fixture.vm.canStart())
            assertFalse(fixture.vm.controller.state.value.permissionDenied)
        }

        compose.onNodeWithText(SAVED_MODEL).performScrollTo().performClick()
        compose.onNodeWithText(VoiceLoopbackCatalog.MODEL).performClick()
        // Initial setup closes automatically when the selected model becomes usable.
        done.assertDoesNotExist()
        compose.onNodeWithTag("voiceCompactEnd").assertIsDisplayed().assertIsEnabled()
        compose.runOnIdle {
            assertEquals(VoiceLoopbackCatalog.MODEL, fixture.vm.controller.state.value.selected)
            fixture.vm.selectModel(SAVED_MODEL)
            assertEquals(VoiceLoopbackCatalog.MODEL, fixture.vm.controller.state.value.selected)
        }

        compose.onNodeWithTag("voiceCompactClose").performClick()
        compose.onNodeWithTag("voiceCallControls").assertDoesNotExist()
        compose.runOnIdle { assertFalse(fixture.vm.controller.state.value.visible) }
        fixture.assertHttpHealthy("after-dialog-dismiss")
        clearViewModel(fixture)
        fixture.assertHttpHealthy("after-dismiss-and-clear")
        assertEquals("Selecting a model and dismissing must not issue another catalog GET", 1, fixture.catalogRequests)
    }

    @Test
    fun androidStopCancelsInFlightCatalogAndResumeRestartsOnlyCatalogWhileSharedHttpSurvivesDispose() =
        withFixture { fixture ->
            fixture.assertHttpHealthy("before-background")
            fixture.endpoint.holdNextModels.set(true)
            // An ordinary launch with a saved key can show the call panel while loading.
            // Open explicit setup to exercise its refresh action throughout the lifecycle.
            runBlocking(Dispatchers.Main.immediate) { fixture.vm.changeSetup() }
            show(fixture)
            fixture.endpoint.awaitHeldRequest()
            awaitKeyDuringCatalog(fixture)
            val refresh = compose.onNodeWithTag("voiceSetupRefresh")
            refresh.performScrollTo().assertIsDisplayed().assertIsNotEnabled()

            // Real Activity ON_STOP, not a synthetic LifecycleRegistry.
            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            runBlocking {
                withTimeout(TIMEOUT_MS) {
                    fixture.vm.controller.state.first { it.phase == VoicePhase.IDLE && !it.credentialReady }
                }
            }
            fixture.endpoint.awaitCancellation()
            val stopped = fixture.vm.controller.state.value
            assertTrue(stopped.visible)
            assertFalse(stopped.loaded)
            assertTrue(stopped.models.isEmpty())
            assertNull(stopped.error)
            assertEquals("No catalog retry while the Activity is stopped", 1, fixture.catalogRequests)
            fixture.assertHttpHealthy("after-android-stop")

            fixture.endpoint.pauseModelResponse().use {
                compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
                awaitKeyDuringCatalog(fixture)
            }
            awaitCatalog(fixture, requestCount = 2)
            assertEquals("Resume retries the canceled catalog once", 2, fixture.catalogRequests)
            compose.onNodeWithTag("voiceSetupDone").assertIsNotEnabled()
            refresh.performScrollTo().assertIsDisplayed().assertIsEnabled().performClick()
            awaitCatalog(fixture, requestCount = 3)
            assertEquals(3, fixture.catalogRequests)
            compose.onNodeWithTag("voiceSetupDone").assertIsNotEnabled()
            clearViewModel(fixture)
            fixture.assertHttpHealthy("after-background-and-clear")
        }

    private fun show(fixture: Fixture) {
        compose.setContent {
            MaterialTheme {
                if (fixture.render.value) {
                    VoiceScreen(onNavigateBack = { fixture.render.value = false }, onOpenSession = { false },
                        viewModel = fixture.vm)
                }
            }
        }
    }

    // Hold the response until the owner's independent key inspection has notified the controller.
    // Otherwise an unusually fast loopback reply can beat readiness and trigger a second refresh.
    private fun awaitKeyDuringCatalog(fixture: Fixture) = runBlocking {
        withTimeout(TIMEOUT_MS) {
            fixture.vm.controller.state.first { it.phase == VoicePhase.LOADING && it.credentialReady }
        }
    }

    private fun awaitCatalog(fixture: Fixture, requestCount: Int = 1) {
        compose.waitUntil(TIMEOUT_MS) {
            val state = fixture.vm.controller.state.value
            fixture.catalogRequests >= requestCount && state.loaded && state.credentialReady && state.phase == VoicePhase.IDLE
        }
        fixture.endpoint.assertHealthy()
        fixture.assertCatalogEngineActive()
        compose.runOnIdle {
            val state = fixture.vm.controller.state.value
            assertNull(state.error)
            assertEquals(SAVED_MODEL, state.selected)
            assertEquals(VoiceLoopbackCatalog.MODEL, state.models.single().model)
            assertTrue(state.models.single().available)
            assertFalse(state.canStart)
        }
    }

    private fun clearViewModel(fixture: Fixture) {
        compose.runOnIdle { fixture.render.value = false }
        compose.waitForIdle()
        fixture.clearViewModel()
    }

    private fun withFixture(test: (Fixture) -> Unit) {
        Fixture().use { fixture ->
            try {
                test(fixture)
                fixture.endpoint.assertHealthy()
                assertTrue("Setup or resume must never start provider audio",
                    fixture.endpoint.requests.none { it.startsWith("POST ") })
            } finally {
                // Resume before asking Compose to settle; stopped activities do not produce frames.
                compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
                clearViewModel(fixture)
            }
        }
    }

    private class Fixture : AutoCloseable {
        val endpoint = VoiceLoopbackCatalog()
        val catalogRequests get() = endpoint.requests.count { it == "GET ${VoiceLoopbackCatalog.MODELS_PATH}" }
        val render = mutableStateOf(true)
        private val json = NetworkModule.provideJson()
        private val shared = NetworkModule.provideHttpClient(json)
        private val sharedEngineJob = requireNotNull(shared.engine.coroutineContext[Job])
        private val catalogEngine = CompletableDeferred<HttpClientEngine>()
        private val privateFiles = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
            "voice-lifecycle-${UUID.randomUUID()}").apply { mkdirs() }
        private val context = object : ContextWrapper(InstrumentationRegistry.getInstrumentation().targetContext) {
            override fun getNoBackupFilesDir() = privateFiles
        }
        private val preferences = VoicePreferences(object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
                transform(data.value).also { data.value = it }
        })
        private val store = ViewModelStore()
        val vm = runBlocking {
            preferences.model(SAVED_MODEL)
            PhoneVoiceKey.fromUserInput(VoiceLoopbackCatalog.KEY.toCharArray()).use { PhoneVoiceKeyStore(context).save(it) }
            withContext(Dispatchers.Main.immediate) {
                VoiceViewModel(json, ServerConnectionStateRepository(), SavedStateHandle(), context,
                    preferences = preferences).also { vm ->
                    // Keep the owner's real discovery, HTTP stack and disposal path. Replace the
                    // adapter before opening UI so the sole provider GET is sent only to loopback.
                    val owner = VoiceViewModel::class.java.getDeclaredField("owner").apply { isAccessible = true }.get(vm)
                    val field = VoiceSessionOwner::class.java.getDeclaredField("modelDiscovery").apply { isAccessible = true }
                    (field.get(owner) as PhoneModelDiscovery).close()
                    field.set(owner, PhoneModelDiscovery(json, loopbackEngineFactory()))
                    store.put("voice", vm)
                }
            }
        }
        private val vmJob = requireNotNull(vm.viewModelScope.coroutineContext[Job])

        private fun loopbackEngineFactory() = object : HttpClientEngineFactory<OkHttpConfig> {
            override fun create(block: OkHttpConfig.() -> Unit): HttpClientEngine = OkHttp.create {
                block()
                config {
                    proxy(Proxy.NO_PROXY)
                    addInterceptor { chain ->
                        val request = chain.request()
                        if (request.method != "GET" || request.url.toString() != "$OPENAI_TEXT_ENDPOINT/models") {
                            throw IOException("Unexpected provider request in voice lifecycle fixture")
                        }
                        // Keep the official HTTPS URL for Ktor's transport guard. OkHttp's
                        // Play guards also accept the exact numeric loopback destination.
                        val loopback = "${endpoint.url}${VoiceLoopbackCatalog.MODELS_PATH}"
                        check(DistributionPolicy.allowsTransport(loopback))
                        chain.proceed(request.newBuilder().url(loopback).build())
                    }
                }
            }.also { check(catalogEngine.complete(it)) }
        }

        fun assertCatalogEngineActive() = runBlocking {
            val engine = withTimeout(TIMEOUT_MS) { catalogEngine.await() }
            assertNotSame("Catalog must own a separate native engine", shared.engine, engine)
            assertTrue(requireNotNull(engine.coroutineContext[Job]).isActive)
        }

        fun assertHttpHealthy(stage: String) = runBlocking {
            val nonce = "$stage-${UUID.randomUUID()}"
            assertTrue("Voice cleanup must not close the application-configured engine", sharedEngineJob.isActive)
            assertEquals(nonce, withTimeout(TIMEOUT_MS) {
                // Connection: close and a unique response prove fresh transport IO, not cached state.
                shared.get("${endpoint.url}/shared-health/$nonce").bodyAsText()
            })
            assertTrue(endpoint.requests.contains("GET /shared-health/$nonce"))
            endpoint.assertHealthy()
        }

        fun clearViewModel() = runBlocking {
            withContext(Dispatchers.Main.immediate) { store.clear() }
            assertTrue("ViewModelStore.clear must cancel the real voice scope", vmJob.isCancelled)
            withTimeout(TIMEOUT_MS) {
                vmJob.join()
                if (catalogEngine.isCompleted) {
                    val engineJob = requireNotNull(catalogEngine.await().coroutineContext[Job])
                    engineJob.join()
                    assertFalse("VM.onCleared must close the catalog engine", engineJob.isActive)
                }
            }
        }

        override fun close() {
            try {
                clearViewModel()
            } finally {
                try {
                    shared.close()
                    runBlocking { withTimeout(TIMEOUT_MS) { sharedEngineJob.join() } }
                } finally {
                    privateFiles.deleteRecursively()
                    endpoint.close()
                }
            }
        }
    }

    private companion object {
        const val TIMEOUT_MS = 5_000L
        const val SAVED_MODEL = "gpt-live-1.1"
    }
}
