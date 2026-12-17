package dev.minios.ocremote.voice

import android.content.ContextWrapper
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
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
import dev.minios.ocremote.data.voice.DEFAULT_PHONE_LIVE_MODEL
import dev.minios.ocremote.data.voice.OpenAiPhoneVoiceApi
import dev.minios.ocremote.data.voice.PhoneVoiceKey
import dev.minios.ocremote.data.voice.PhoneVoiceKeyStore
import dev.minios.ocremote.data.voice.VoicePreferences
import dev.minios.ocremote.di.NetworkModule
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

/** Actual VoiceScreen, ViewModel, and key store. Any provider request is refused by the fixture. */
@RunWith(AndroidJUnit4::class)
class VoiceLifecycleRegressionTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun unsupportedSavedAliasNeverBecomesTheWireModelAndSetupNeedsNoProviderRequest() =
        withFixture(savedModel = "gpt-live") { fixture ->
            fixture.assertHttpHealthy("before-voice")
            show(fixture)
            awaitReady(fixture)
            assertNull(fixture.vm.setup.value.preferredModel)
            val done = compose.onNodeWithTag("voiceSetupDone")
            done.assertIsEnabled()
            compose.onNodeWithText(DEFAULT_PHONE_LIVE_MODEL).performScrollTo().performClick()
            compose.onNode(hasText(DEFAULT_PHONE_LIVE_MODEL) and hasAnyAncestor(hasTestTag("voiceSettingsChoices")))
                .assertIsDisplayed().assertIsEnabled()
            compose.onNode(hasText("gpt-live") and hasAnyAncestor(hasTestTag("voiceSettingsChoices")))
                .assertDoesNotExist()
            compose.onNode(hasContentDescription(compose.activity.getString(R.string.close)) and
                hasAnyAncestor(hasTestTag("voiceSettingsDialog"))).performClick()
            compose.runOnIdle {
                fixture.vm.selectModel("gpt-live")
                assertEquals(DEFAULT_PHONE_LIVE_MODEL, fixture.vm.controller.state.value.selected)
            }

            done.performClick()
            compose.onNodeWithTag("voiceCompactEnd").assertIsDisplayed().assertIsEnabled()
            compose.runOnIdle {
                assertEquals(DEFAULT_PHONE_LIVE_MODEL, fixture.vm.setup.value.preferredModel)
                assertTrue(fixture.vm.canStart())
            }

            compose.onNodeWithTag("voiceCompactClose").performClick()
            compose.onNodeWithTag("voiceCallControls").assertDoesNotExist()
            compose.runOnIdle { assertFalse(fixture.vm.controller.state.value.visible) }
            fixture.assertHttpHealthy("after-dialog-dismiss")
            clearViewModel(fixture)
            fixture.assertHttpHealthy("after-dismiss-and-clear")
        }

    @Test
    fun androidStopInvalidatesPermissionAndResumeRestoresReadinessWithoutProviderRequests() =
        withFixture { fixture ->
            fixture.assertHttpHealthy("before-background")
            show(fixture)
            awaitReady(fixture)
            val permissionToken = compose.runOnIdle {
                var token: Long? = null
                fixture.vm.requestStart { token = it }
                requireNotNull(token)
            }

            // Real Activity ON_STOP, not a synthetic LifecycleRegistry.
            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            runBlocking {
                withTimeout(TIMEOUT_MS) {
                    fixture.vm.controller.state.first { it.phase == VoicePhase.IDLE && !it.credentialReady }
                }
            }
            val stopped = fixture.vm.controller.state.value
            assertTrue(stopped.visible)
            assertNull(stopped.error)
            fixture.assertHttpHealthy("after-android-stop")

            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            awaitReady(fixture)
            compose.runOnIdle {
                fixture.vm.permissionResult(permissionToken, true)
                assertEquals(VoicePhase.IDLE, fixture.vm.controller.state.value.phase)
                assertTrue(fixture.vm.canStart())
                fixture.vm.changeSetup()
            }
            compose.onNodeWithTag("voiceSetupRefresh").assertIsDisplayed().assertIsEnabled().performClick()
            awaitReady(fixture)
            compose.onNodeWithTag("voiceSetupDone").assertIsEnabled()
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

    private fun awaitReady(fixture: Fixture) {
        compose.waitUntil(TIMEOUT_MS) {
            val state = fixture.vm.controller.state.value
            state.loaded && state.credentialReady && state.phase == VoicePhase.IDLE
        }
        fixture.endpoint.assertHealthy()
        compose.runOnIdle {
            val state = fixture.vm.controller.state.value
            assertNull(state.error)
            assertEquals(DEFAULT_PHONE_LIVE_MODEL, state.selected)
            assertTrue(state.models.any { it.model == DEFAULT_PHONE_LIVE_MODEL && it.available })
            assertTrue(state.canStart)
        }
    }

    private fun clearViewModel(fixture: Fixture) {
        compose.runOnIdle { fixture.render.value = false }
        compose.waitForIdle()
        fixture.clearViewModel()
    }

    private fun withFixture(savedModel: String = DEFAULT_PHONE_LIVE_MODEL, test: (Fixture) -> Unit) {
        Fixture(savedModel).use { fixture ->
            try {
                test(fixture)
                fixture.endpoint.assertHealthy()
                assertEquals("Setup or resume must not access the provider", 0, fixture.providerRequests.get())
            } finally {
                // Resume before asking Compose to settle; stopped activities do not produce frames.
                compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
                clearViewModel(fixture)
            }
        }
    }

    private class Fixture(savedModel: String) : AutoCloseable {
        val endpoint = VoiceLoopbackCatalog()
        val providerRequests = java.util.concurrent.atomic.AtomicInteger()
        val render = mutableStateOf(true)
        private val json = NetworkModule.provideJson()
        private val shared = NetworkModule.provideHttpClient(json)
        private val sharedEngineJob = requireNotNull(shared.engine.coroutineContext[Job])
        private val providerEngine = CompletableDeferred<HttpClientEngine>()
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
            preferences.model(savedModel)
            PhoneVoiceKey.fromUserInput(VoiceLoopbackCatalog.KEY.toCharArray()).use { PhoneVoiceKeyStore(context).save(it) }
            withContext(Dispatchers.Main.immediate) {
                VoiceViewModel(json, ServerConnectionStateRepository(), SavedStateHandle(), context,
                    preferences = preferences).also { vm ->
                    // Fail closed on any provider request, while the app HTTP client goes to loopback.
                    val owner = VoiceViewModel::class.java.getDeclaredField("owner").apply { isAccessible = true }.get(vm)
                    val field = VoiceSessionOwner::class.java.getDeclaredField("phoneApi").apply { isAccessible = true }
                    (field.get(owner) as OpenAiPhoneVoiceApi).close()
                    field.set(owner, OpenAiPhoneVoiceApi(json, isolatedEngineFactory()))
                    store.put("voice", vm)
                }
            }
        }
        private val vmJob = requireNotNull(vm.viewModelScope.coroutineContext[Job])

        private fun isolatedEngineFactory() = object : HttpClientEngineFactory<OkHttpConfig> {
            override fun create(block: OkHttpConfig.() -> Unit): HttpClientEngine = OkHttp.create {
                block()
                config {
                    proxy(Proxy.NO_PROXY)
                    addInterceptor {
                        providerRequests.incrementAndGet()
                        throw IOException("Unexpected provider request in voice lifecycle fixture")
                    }
                }
            }.also { check(providerEngine.complete(it)) }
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
                if (providerEngine.isCompleted) {
                    val engine = providerEngine.await()
                    assertNotSame("Provider must own a separate native engine", shared.engine, engine)
                    val engineJob = requireNotNull(engine.coroutineContext[Job])
                    engineJob.join()
                    assertFalse("VM.onCleared must close the provider engine", engineJob.isActive)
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
    }
}
