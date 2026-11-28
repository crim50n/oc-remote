package dev.minios.ocremote.voice

import android.content.ContextWrapper
import androidx.compose.ui.geometry.Offset
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.data.api.MessageImageCache
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.data.repository.ServerEventStore
import dev.minios.ocremote.data.repository.ServerRepository
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.data.voice.VoiceAppLocationHub
import dev.minios.ocremote.data.voice.VoiceAppNavigation
import dev.minios.ocremote.data.voice.VoiceAppReadTools
import dev.minios.ocremote.data.voice.VoiceAppTools
import dev.minios.ocremote.data.voice.VoiceAudioLevels
import dev.minios.ocremote.data.voice.VoiceCallForeground
import dev.minios.ocremote.data.voice.VoiceCallRuntime
import dev.minios.ocremote.data.voice.VoiceModel
import dev.minios.ocremote.data.voice.VoiceModels
import dev.minios.ocremote.data.voice.VoicePreferences
import dev.minios.ocremote.data.voice.VoiceTranscriptUpdate
import dev.minios.ocremote.di.NetworkModule
import dev.minios.ocremote.ui.screens.server.VoiceController
import dev.minios.ocremote.ui.screens.server.VoiceOrbDragBounds
import dev.minios.ocremote.ui.screens.server.VoicePhase
import dev.minios.ocremote.ui.screens.server.VoiceSessionOwners
import dev.minios.ocremote.ui.screens.server.VoiceViewModel
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Real registry/ViewModel lifecycle; isolated missing credentials and fixture-only catalog/media I/O. */
@RunWith(AndroidJUnit4::class)
class VoiceIdlePresentationTest {
    @Test fun collapsedIdleAssistantReopensTheSameOwnerStateAndPlacementWithoutStartingACall() = runBlocking {
        val fixture = Fixture()
        try {
            val original = fixture.create()
            fixture.open(original)
            val selected = original.controller.state.value.selected
            val before = withContext(Dispatchers.Main.immediate) {
                original.controller.instructions("Retained idle instructions")
                original.controller.speaker(true) // Only a preference before Start, never an audio lease.
                val presentation = requireNotNull(fixture.registry.idlePresentation.value)
                presentation.presentation.orbPlacement.moveTo(
                    Offset(160f, 220f), VoiceOrbDragBounds(0f, 200f, 0f, 400f))
                assertTrue(fixture.registry.isCurrent(presentation))
                assertSame(original.controller.state, presentation.presentation.state)
                original.collapsePresentation()
                assertFalse(original.controller.state.value.visible)
                fixture.assertNoCall(original)
                presentation
            }
            fixture.detach(original)
            withContext(Dispatchers.Main.immediate) {
                val collapsed = requireNotNull(fixture.registry.idlePresentation.value)
                assertEquals(before.id, collapsed.id)
                assertTrue(fixture.registry.isCurrent(before))
                assertNull(collapsed.launch) // Global presentation, with no implicit coding target.
                assertEquals("Retained idle instructions", collapsed.presentation.state.value.instructions)
                assertEquals(Offset(0.8f, 0.55f), collapsed.presentation.orbPlacement.normalized)
            }

            val returned = fixture.create()
            assertSame(original.controller, returned.controller)
            assertSame(original.setup, returned.setup)
            assertSame(original.phoneState, returned.phoneState)
            fixture.open(returned)
            withContext(Dispatchers.Main.immediate) {
                val reopened = requireNotNull(fixture.registry.idlePresentation.value)
                assertEquals(before.id, reopened.id)
                assertSame(before.presentation.orbPlacement, reopened.presentation.orbPlacement)
                assertSame(before.presentation.audioLevels, reopened.presentation.audioLevels)
                assertEquals("Retained idle instructions", returned.controller.state.value.instructions)
                assertTrue(returned.controller.state.value.speaker)
                assertEquals(selected, returned.controller.state.value.selected)
                assertTrue(returned.controller.state.value.visible)
                assertEquals(VoicePhase.IDLE, returned.controller.state.value.phase)
                assertTrue(fixture.catalogCalls > 0)
                fixture.assertNoCall(returned)
            }
        } finally { fixture.close() }
    }

    @Test fun explicitDismissRetiresIdleOwnerAndStalePresentationCannotAffectItsReplacement() = runBlocking {
        val fixture = Fixture()
        try {
            val original = fixture.create()
            fixture.open(original)
            val retired = withContext(Dispatchers.Main.immediate) {
                original.controller.instructions("Retire this owner")
                val presentation = requireNotNull(fixture.registry.idlePresentation.value)
                original.closePresentation()
                assertNull(fixture.registry.idlePresentation.value)
                assertFalse(fixture.registry.isCurrent(presentation))
                fixture.assertNoCall(original)
                presentation
            }
            fixture.detach(original)

            val replacement = fixture.create()
            assertNotSame(original.controller, replacement.controller)
            assertNotSame(original.setup, replacement.setup)
            fixture.open(replacement)
            withContext(Dispatchers.Main.immediate) {
                val next = requireNotNull(fixture.registry.idlePresentation.value)
                assertNotEquals(retired.id, next.id)
                assertFalse(fixture.registry.isCurrent(retired))
                assertTrue(fixture.registry.isCurrent(next))
                assertEquals("", replacement.controller.state.value.instructions)
                // A retained callback from the disposed ViewModel cannot dismiss a newer entry at the same route.
                original.closePresentation()
                assertTrue(fixture.registry.isCurrent(next))
                assertEquals(next.id, fixture.registry.idlePresentation.value?.id)
                fixture.assertNoCall(replacement)
            }
        } finally { fixture.close() }
    }

    @Test fun settingsOnlyOpenNeverCreatesAnIdleOrbOrRetainsAnOwnerAfterDetach() = runBlocking {
        val fixture = Fixture()
        try {
            val settings = fixture.create()
            fixture.open(settings, settingsOnly = true)
            withContext(Dispatchers.Main.immediate) {
                assertTrue(settings.controller.state.value.visible)
                assertNull(fixture.registry.idlePresentation.value)
                fixture.assertNoCall(settings)
            }
            fixture.detach(settings)
            val returnedSettings = fixture.create()
            assertNotSame(settings.controller, returnedSettings.controller)
            fixture.open(returnedSettings, settingsOnly = true)
            withContext(Dispatchers.Main.immediate) {
                assertNull(fixture.registry.idlePresentation.value)
                assertEquals(VoicePhase.IDLE, returnedSettings.controller.state.value.phase)
                fixture.assertNoCall(returnedSettings)
            }
        } finally { fixture.close() }
    }

    private class MemoryPreferences : DataStore<Preferences> {
        override val data = MutableStateFlow(emptyPreferences())
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
            transform(data.value).also { data.value = it }
    }

    private class Fixture {
        private val appContext = InstrumentationRegistry.getInstrumentation().targetContext
        private val files = File(appContext.cacheDir, "voice-idle-" + UUID.randomUUID()).apply { mkdirs() }
        private val context = object : ContextWrapper(appContext) {
            override fun getNoBackupFilesDir() = files
            override fun getCacheDir() = files
        }
        private val json = NetworkModule.provideJson()
        private val data = MemoryPreferences()
        private val settings = SettingsRepository(data, json, context)
        private val client = NetworkModule.provideHttpClient(json)
        private val api = OpenCodeApi(client, json, settings, MessageImageCache(context))
        private val servers = ServerRepository(data, api, json)
        private val connections = ServerConnectionStateRepository()
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private val events = ServerEventStore(scope)
        private val preferences = VoicePreferences(MemoryPreferences())
        private val location = VoiceAppLocationHub()
        private val reads = VoiceAppReadTools(api, servers, events, connections)
        private val tools = VoiceAppTools(servers, events, settings, location, VoiceAppNavigation(), reads)
        private var foregroundStarts = 0
        private var foregroundAcks = 0
        private var foregroundFinishes = 0
        private var callIds = 0
        private var mediaCalls = 0
        var catalogCalls = 0
            private set
        private val foreground = object : VoiceCallForeground {
            override fun start(id: String) { foregroundStarts++ }
            override suspend fun awaitReady(id: String) { foregroundAcks++ }
            override fun finished(id: String) { foregroundFinishes++ }
        }
        private val runtime = VoiceCallRuntime(foreground, scope) {
            callIds++
            "unexpected-idle-call-$callIds"
        }
        val registry = VoiceSessionOwners(json, connections, context, servers, events,
            preferences, runtime, location, tools)
        private val stores = linkedMapOf<VoiceViewModel, ViewModelStore>()
        private val views = mutableListOf<VoiceViewModel>()

        suspend fun create(): VoiceViewModel = withContext(Dispatchers.Main.immediate) {
            VoiceViewModel(json, connections, SavedStateHandle(), context, servers, events,
                preferences, registry, settings).also { vm ->
                val catalog: suspend (() -> Boolean) -> VoiceModels = { current ->
                    check(current())
                    catalogCalls++
                    val model = VoiceModel("gpt-live-1.1", "openai", listOf("webrtc"), true)
                    VoiceModels(listOf(model), default = model.model)
                }
                val media: suspend (VoiceModel, String, String, Boolean, () -> Boolean, () -> Unit,
                    (VoiceTranscriptUpdate) -> Unit) -> Unit = { _, _, _, _, _, _, _ -> mediaCalls++ }
                VoiceController::class.java.getDeclaredField("models").apply { isAccessible = true }
                    .set(vm.controller, catalog)
                VoiceController::class.java.getDeclaredField("call").apply { isAccessible = true }
                    .set(vm.controller, media)
                stores[vm] = ViewModelStore().also { it.put("voice", vm) }
                views += vm
            }
        }

        suspend fun open(vm: VoiceViewModel, settingsOnly: Boolean = false) {
            withContext(Dispatchers.Main.immediate) {
                if (settingsOnly) {
                    vm.setupOwner.startSettings()
                    vm.setupOwner.openSettings()
                } else {
                    // Real dialog reentry delivers Lifecycle.ON_START before initialization resumes.
                    vm.foregroundStarted()
                    vm.open()
                }
            }
            withTimeout(5_000) {
                vm.setup.first { it.preferencesLoaded }
                vm.controller.state.first { it.visible && it.loaded && it.phase == VoicePhase.IDLE }
                vm.phoneState.first { !it.busy }
            }
        }

        suspend fun detach(vm: VoiceViewModel) = withContext(Dispatchers.Main.immediate) {
            requireNotNull(stores.remove(vm)).clear()
        }

        fun assertNoCall(vm: VoiceViewModel) {
            assertNull(runtime.state.value)
            assertFalse(runtime.hasForegroundLease)
            assertNull(vm.controller.activeCallIdentity())
            assertFalse(vm.controller.state.value.credentialReady)
            assertFalse(vm.canStart())
            assertEquals(VoiceAudioLevels(), vm.controller.audioLevels.value)
            assertEquals(0, foregroundStarts)
            assertEquals(0, foregroundAcks)
            assertEquals(0, foregroundFinishes)
            assertEquals(0, callIds)
            assertEquals(0, mediaCalls)
        }

        suspend fun close() {
            try {
                withContext(Dispatchers.Main.immediate) {
                    views.asReversed().forEach { it.closePresentation() }
                    stores.values.forEach { it.clear() }
                    stores.clear()
                    assertNull(registry.idlePresentation.value)
                }
            } finally {
                scope.coroutineContext[Job]?.cancelAndJoin()
                client.close()
                files.deleteRecursively()
            }
        }
    }
}
