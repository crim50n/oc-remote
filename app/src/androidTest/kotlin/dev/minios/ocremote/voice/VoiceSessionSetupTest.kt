package dev.minios.ocremote.voice

import android.content.ContextWrapper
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
import dev.minios.ocremote.data.voice.PhoneVoiceKey
import dev.minios.ocremote.data.voice.PhoneVoiceKeyRead
import dev.minios.ocremote.data.voice.PhoneVoiceKeyStore
import dev.minios.ocremote.data.voice.VoiceCredentialSource
import dev.minios.ocremote.data.voice.VoiceOptions
import dev.minios.ocremote.data.voice.VoicePreferences
import dev.minios.ocremote.data.voice.VoiceModel
import dev.minios.ocremote.data.voice.VoiceModels
import dev.minios.ocremote.data.voice.VoiceReasoningSelection
import dev.minios.ocremote.data.voice.VoiceReasoningSource
import dev.minios.ocremote.data.voice.VoiceTextProtocol
import dev.minios.ocremote.ui.screens.server.VoiceController
import dev.minios.ocremote.di.NetworkModule
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.ui.screens.server.VoicePhase
import dev.minios.ocremote.ui.screens.server.VoiceLaunchProcess
import dev.minios.ocremote.ui.screens.server.VoiceSavedKeyStatus
import dev.minios.ocremote.ui.screens.server.VoiceViewModel
import dev.minios.ocremote.ui.screens.server.voiceShowsSetup
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Production ViewModel/local stores; catalog I/O is a fixture. No microphone/provider calls. */
@RunWith(AndroidJUnit4::class)
class VoiceSessionSetupTest {
    @Test fun setupResumeAndReentryKeepPreferencesButNeverReusePreviousServerOrSession(): Unit = runBlocking {
        val fixture = Fixture()
        try {
            fixture.preferences.model("gpt-live-1")
            val first = fixture.create(fixture.left)
            assertFalse(first.controller.state.value.executionRequested) // Entry supplies context; app-wide tools resolve targets per request.
            assertEquals(fixture.left.id to "ses_imported", withContext(Dispatchers.Main.immediate) { first.requestSession() })
            val resumed = CompletableDeferred<Unit>()
            withContext(Dispatchers.Main.immediate) {
                first.useKey("fixture-saved-key".toCharArray())
                first.changeSetup()
                first.controller.open()
            }
            withTimeout(5_000) { first.controller.state.first { it.loaded && it.credentialReady && it.phase == VoicePhase.IDLE } }
            withContext(Dispatchers.Main.immediate) {
                first.finishSetup { resumed.complete(Unit) }
            }
            withTimeout(5_000) { resumed.await() }
            assertFalse(first.setup.value.editing)
            assertEquals(fixture.left.id, first.setup.value.launch?.serverId)
            assertEquals(10L, first.setup.value.launch?.sessionCreatedAt)
            assertEquals("project-${fixture.left.id}", first.setup.value.launch?.sessionProjectId)
            assertEquals(VoicePhase.IDLE, first.controller.state.value.phase)
            assertTrue(first.controller.state.value.visible)
            fixture.clear()

            val second = fixture.create(fixture.right)
            assertEquals("gpt-live-1", second.setup.value.preferredModel)
            assertEquals(fixture.right.id, second.setup.value.launch?.serverId)
            assertEquals(fixture.right.id to "ses_imported", withContext(Dispatchers.Main.immediate) { second.requestSession() })
            assertEquals("Right server", second.setup.value.mediaServerName)
            assertEquals(VoicePhase.IDLE, second.controller.state.value.phase)
            assertFalse(second.controller.state.value.visible)
        } finally { fixture.close() }
    }

    @Test fun apiAssistantCanStartWithTheEntryServerDisconnectedWithoutRetargetingIt(): Unit = runBlocking {
        val fixture = Fixture()
        try {
            fixture.preferences.model("gpt-live-1")
            val vm = fixture.create(fixture.left)
            withContext(Dispatchers.Main.immediate) {
                vm.useKey("fixture-saved-key".toCharArray())
                vm.controller.open()
            }
            withTimeout(5_000) {
                vm.controller.state.first { it.loaded && it.credentialReady && it.phase == VoicePhase.IDLE }
            }
            withContext(Dispatchers.Main.immediate) {
                fixture.disconnectAll()
                assertNull(vm.requestSession()) // Returning to an offline session is unavailable.
                assertTrue(vm.canStart()) // API audio and application tools remain available.
                var permissions = 0
                vm.requestStart { permissions++ }
                assertEquals(1, permissions)
                assertEquals(VoicePhase.IDLE, vm.controller.state.value.phase) // No microphone grant or real call.
                assertEquals(fixture.left.id, vm.setup.value.launch?.serverId)
                vm.end()
            }
        } finally { fixture.close() }
    }

    @Test fun movedThenReturnedSessionCannotBeRetargetedByReturningFromSetup(): Unit = runBlocking {
        val fixture = Fixture()
        try {
            val vm = fixture.create(fixture.left)
            withContext(Dispatchers.Main.immediate) {
                assertNotNull(vm.requestSession())
                val reducer = fixture.events.forServer(fixture.left.id)
                val original = reducer.sessions.value.single()
                reducer.setSessions(fixture.left.id, listOf(original.copy(directory = "/moved",
                    time = original.time.copy(updated = 30))))
                assertNull(vm.requestSession())
                reducer.setSessions(fixture.left.id, listOf(original.copy(time = original.time.copy(updated = 40))))
                vm.changeSetup()
                assertNull(vm.requestSession())
                var permissionRequests = 0
                vm.requestStart { permissionRequests++ }
                assertEquals(0, permissionRequests)
                assertEquals(VoicePhase.IDLE, vm.controller.state.value.phase)
            }
        } finally { fixture.close() }
    }

    @Test fun productionDoneWaitsForPhoneReadinessThenReturnsSameSessionWithoutStartingAudio(): Unit = runBlocking {
        val fixture = Fixture()
        try {
            fixture.preferences.model("gpt-live-1")
            val vm = fixture.create(fixture.left)
            withContext(Dispatchers.Main.immediate) { vm.changeSetup(); vm.open() }
            withTimeout(5_000) {
                vm.controller.state.first { it.loaded && it.phase == VoicePhase.IDLE }
                vm.phoneState.first { !it.busy }
            }
            var finished = 0
            withContext(Dispatchers.Main.immediate) {
                vm.finishSetup { finished++ }
                assertEquals(0, finished)
                assertTrue(vm.setup.value.editing)
                vm.useKey("fixture-saved-key".toCharArray())
            }
            withTimeout(5_000) {
                vm.controller.state.first { it.loaded && it.credentialReady && it.phase == VoicePhase.IDLE }
            }
            val completed = CompletableDeferred<Unit>()
            withContext(Dispatchers.Main.immediate) { vm.finishSetup { finished++; completed.complete(Unit) } }
            withTimeout(5_000) { completed.await() }
            withContext(Dispatchers.Main.immediate) {
                assertEquals(1, finished)
                assertFalse(vm.setup.value.editing)
                assertFalse(voiceShowsSetup(vm.setup.value, vm.controller.state.value, false))
                assertEquals(fixture.left.id to "ses_imported", vm.requestSession())
                assertEquals("gpt-live-1", vm.controller.state.value.selected)
                assertEquals(VoicePhase.IDLE, vm.controller.state.value.phase)
                assertTrue(vm.phoneState.value.useSaved) // Done did not acquire/consume or start audio.
            }
        } finally { fixture.close() }
    }

    @Test fun ownerUsesOnlyAudioKeyAndOptionsWhilePreservingStoredLegacySetup(): Unit = runBlocking {
        val fixture = Fixture()
        val legacy = VoiceReasoningSelection(
            source = VoiceReasoningSource.PHONE_SUBSCRIPTION,
            serverProvider = "old-provider", serverModel = "old-server-model",
            phoneModel = "old-api-text-model", phoneEndpoint = "https://old.example/v1",
            phoneProtocol = VoiceTextProtocol.CHAT_COMPLETIONS,
            subscriptionAccount = "old-account", subscriptionModels = mapOf("old-account" to "old-subscription-model"),
        )
        val options = VoiceOptions(voice = "noeul", standbyEnabled = false, standbyIdleTimeoutSeconds = 60)
        try {
            fixture.preferences.reasoning(legacy)
            fixture.preferences.model("gpt-live-1")
            fixture.preferences.options(options)
            fixture.seedReasoningKey()
            val vm = fixture.create(fixture.left)
            withContext(Dispatchers.Main.immediate) { vm.changeSetup(); vm.open() }
            withTimeout(5_000) {
                vm.controller.state.first { it.loaded && it.phase == VoicePhase.IDLE }
                vm.phoneState.first { it.saved == VoiceSavedKeyStatus.MISSING && !it.busy }
            }
            withContext(Dispatchers.Main.immediate) {
                assertEquals("gpt-live-1", vm.controller.state.value.selected)
                assertEquals(options, vm.setup.value.voiceOptions)
                assertFalse(vm.setup.value.preferenceError)
                assertFalse(vm.canStart())
                vm.finishSetup { fail("The persisted reasoning credential must not authorize Done") }
                assertTrue(vm.setup.value.editing)
                vm.useKey("fixture-audio-key".toCharArray())
            }
            withTimeout(5_000) {
                vm.controller.state.first { it.loaded && it.credentialReady && it.phase == VoicePhase.IDLE }
            }
            val finished = CompletableDeferred<Unit>()
            withContext(Dispatchers.Main.immediate) { vm.finishSetup { finished.complete(Unit) } }
            withTimeout(5_000) { finished.await() }
            assertFalse(vm.setup.value.editing)
            assertEquals(VoicePhase.IDLE, vm.controller.state.value.phase)
            val saved = fixture.preferences.read()
            assertEquals("gpt-live-1", saved.phoneModel)
            assertEquals(options, saved.options)
            assertEquals(legacy, fixture.preferences.reasoning())
            fixture.assertReasoningKeyPreserved()
        } finally { fixture.close() }
    }

    @Test fun delayedPreferencesStopStartResumesProductionInitializationWithSameTargetAndModel(): Unit = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val fixture = Fixture(gate)
        try {
            fixture.preferences.model("gpt-live-1")
            val vm = fixture.create(fixture.left, awaitLoaded = false)
            withContext(Dispatchers.Main.immediate) {
                vm.open()
                vm.foregroundStopped()
                assertFalse(vm.controller.state.value.visible)
            }
            gate.complete(Unit)
            withContext(Dispatchers.Main.immediate) { vm.foregroundStarted() }
            withTimeout(5_000) {
                vm.setup.first { it.preferencesLoaded && it.mediaServerName != null }
                vm.controller.state.first { it.visible && it.loaded && it.phase == VoicePhase.IDLE }
            }
            withContext(Dispatchers.Main.immediate) {
                assertEquals(VoiceCredentialSource.PHONE_OPENAI_KEY, vm.controller.state.value.credentialSource)
                assertEquals("gpt-live-1", vm.controller.state.value.selected)
                assertEquals(fixture.left.id to "ses_imported", vm.requestSession())
                assertEquals(VoicePhase.IDLE, vm.controller.state.value.phase)
                assertFalse(vm.phoneState.value.useSaved)
                vm.close()
                vm.foregroundStarted()
                assertFalse(vm.controller.state.value.visible)
            }
        } finally { gate.complete(Unit); fixture.close() }
    }

    private class MemoryPreferences(private val gate: CompletableDeferred<Unit>? = null) : DataStore<Preferences> {
        private val values = MutableStateFlow(emptyPreferences())
        override val data = flow { gate?.await(); emitAll(values) }
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
            transform(values.value).also { values.value = it }
    }

    private class Fixture(preferencesGate: CompletableDeferred<Unit>? = null) {
        private val appContext = InstrumentationRegistry.getInstrumentation().targetContext
        private val privateFiles = File(appContext.cacheDir, "voice-setup-${UUID.randomUUID()}").apply { mkdirs() }
        private val context = object : ContextWrapper(appContext) {
            override fun getNoBackupFilesDir() = privateFiles
        }
        private val json = NetworkModule.provideJson()
        private val client = NetworkModule.provideHttpClient(json)
        private val settingsStore = MemoryPreferences()
        private val settings = SettingsRepository(settingsStore, json, context)
        private val servers = ServerRepository(settingsStore,
            OpenCodeApi(client, json, settings, MessageImageCache(context)), json)
        val preferences = VoicePreferences(MemoryPreferences(preferencesGate))
        val left = runBlocking { servers.addServer("https://left.invalid", name = "Left server") }
        val right = runBlocking { servers.addServer("https://right.invalid", name = "Right server") }
        private val connections = ServerConnectionStateRepository().apply {
            updateConfigurations(listOf(left, right)); updateConnectedServerIds(setOf(left.id, right.id))
        }
        private val owner = SupervisorJob()
        val events = ServerEventStore(CoroutineScope(owner + Dispatchers.Default))
        private val store = ViewModelStore()
        init {
            listOf(left, right).forEach { server ->
                events.setSessions(server.id, listOf(Session("ses_imported", directory = "/${server.id}",
                    projectId = "project-${server.id}",
                    title = server.displayName, time = Session.Time(10, 20), serverId = server.id)))
            }
        }

        suspend fun create(server: ServerConfig, awaitLoaded: Boolean = true): VoiceViewModel {
            val reducer = events.forServer(server.id)
            val vm = withContext(Dispatchers.Main.immediate) {
                VoiceViewModel(json, connections, SavedStateHandle(mapOf(
                    "serverId" to server.id, "sessionId" to "ses_imported", "directory" to "/${server.id}",
                    "configurationRevision" to connections.configurationRevision(server.id),
                    "locationRevision" to (reducer.sessionLocationRevisions.value["ses_imported"] ?: 0L),
                    "launchProcess" to VoiceLaunchProcess.identity,
                    "sessionCreatedAt" to reducer.sessions.value.single().time.created,
                    "sessionProjectId" to reducer.sessions.value.single().projectId,
                )), context, servers, events, preferences).also { vm ->
                    // Replace only catalog I/O: the production path now fetches /models with the
                    // saved API key. This lifecycle test uses a non-provider fixture key, while
                    // actual Android Keystore storage and credential readiness remain in use.
                    val catalog: suspend (() -> Boolean) -> VoiceModels = { current ->
                        check(current())
                        VoiceModels(listOf(VoiceModel("gpt-live-1", "openai", listOf("webrtc"), true)))
                    }
                    VoiceController::class.java.getDeclaredField("models").apply { isAccessible = true }
                        .set(vm.controller, catalog)
                    store.put("voice", vm)
                }
            }
            if (awaitLoaded) withTimeout(5_000) { vm.setup.first { it.preferencesLoaded && it.mediaServerName != null } }
            return vm
        }

        fun disconnectAll() = connections.updateConnectedServerIds(emptySet())

        suspend fun seedReasoningKey() {
            PhoneVoiceKey.fromUserInput(REASONING_KEY.toCharArray()).use { key ->
                PhoneVoiceKeyStore(context, reasoning = true).save(key)
            }
        }

        suspend fun assertReasoningKeyPreserved() {
            val record = PhoneVoiceKeyStore(context, reasoning = true).read() as PhoneVoiceKeyRead.Available
            record.key.use { key ->
                val bytes = key.bytes()
                try { assertArrayEquals(REASONING_KEY.toByteArray(Charsets.US_ASCII), bytes) }
                finally { bytes.fill(0) }
            }
        }

        suspend fun clear() = withContext(Dispatchers.Main.immediate) { store.clear() }
        suspend fun close() {
            clear()
            owner.cancelAndJoin()
            client.close()
            privateFiles.deleteRecursively()
        }

        private companion object { const val REASONING_KEY = "fixture-distinct-reasoning-key" }
    }
}
