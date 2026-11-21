package dev.minios.ocremote.voice

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.data.api.MessageImageCache
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.repository.*
import dev.minios.ocremote.data.voice.*
import dev.minios.ocremote.di.NetworkModule
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.ui.screens.server.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Actual registry/ViewModel attachment only. Fake FGS + idle media: no microphone/provider/network. */
@RunWith(AndroidJUnit4::class)
class VoiceRetainedOwnerTest {
    @Test fun clearingUiAndReturningAttachSameAdmittedOwnerWithoutStartingAnotherCall() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val json = NetworkModule.provideJson()
        val data = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
                transform(data.value).also { data.value = it }
        }
        val settings = SettingsRepository(data, json, context)
        val client = NetworkModule.provideHttpClient(json)
        val api = OpenCodeApi(client, json, settings, MessageImageCache(context))
        val servers = ServerRepository(data, api, json)
        val server = servers.addServer("https://no-network.invalid", username = "")
        val connections = ServerConnectionStateRepository().apply {
            updateConfigurations(listOf(server))
            updateConnectedServerIds(setOf(server.id))
        }
        val process = dev.minios.ocremote.ui.screens.server.VoiceLaunchProcess.identity
        val launch = VoiceSessionLaunch(server.id, "ses_retained", "/project", null,
            connections.configurationRevision(server.id), 0, process, 1, "project")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val events = ServerEventStore(scope).also {
            it.setSessions(server.id, listOf(Session("ses_retained", projectId = "project", directory = "/project",
                time = Session.Time(1, 1), serverId = server.id)))
        }
        var promotions = 0
        val foreground = object : VoiceCallForeground {
            override fun start(id: String) { promotions++ }
            override suspend fun awaitReady(id: String) = Unit
            override fun finished(id: String) = Unit
        }
        val runtime = VoiceCallRuntime(foreground, scope) { "retained-call" }
        val preferences = VoicePreferences(data)
        val first = ViewModelStore()
        val second = ViewModelStore()
        try {
            withContext(Dispatchers.Main.immediate) {
                val appLocation = VoiceAppLocationHub()
                val readTools = VoiceAppReadTools(api, servers, events, connections)
                val appTools = VoiceAppTools(servers, events, settings, appLocation,
                    VoiceAppNavigation(), readTools)
                val registry = VoiceSessionOwners(json, connections, context, servers, events,
                    preferences, runtime, appLocation, appTools)
                fun handle() = SavedStateHandle(mapOf(
                    "serverId" to launch.serverId, "sessionId" to launch.sessionId, "directory" to launch.directory,
                    "configurationRevision" to launch.configurationRevision, "locationRevision" to 0L,
                    "launchProcess" to process, "sessionCreatedAt" to 1L, "sessionProjectId" to "project",
                ))
                fun viewModel() = VoiceViewModel(json, connections, handle(), context, servers, events, preferences, registry)
                val original = viewModel().also { first.put("voice", it) }
                withTimeout(2_000) { original.setup.first { it.preferencesLoaded } }
                val stopped = CompletableDeferred<Unit>()
                val model = VoiceModel("gpt-realtime-2.1", "openai", listOf("webrtc"), true)
                val models: suspend (() -> Boolean) -> VoiceModels = { VoiceModels(listOf(model), model.model) }
                val media: suspend (VoiceModel, String, String, Boolean, () -> Boolean, () -> Unit,
                    (VoiceTranscriptUpdate) -> Unit) -> Unit = { _, _, _, _, current, ready, _ ->
                    val identity = requireNotNull(original.controller.activeCallIdentity())
                    assertTrue(current())
                    try {
                        runtime.run(launch, MutableStateFlow(VoiceCallStatus(VoiceCallPhase.ACTIVE)),
                            original.controller::stop, { it }, ownerCallId = identity.id) {
                            ready()
                            awaitCancellation()
                        }
                    } finally { stopped.complete(Unit) }
                }
                // Replace only I/O boundaries. The real controller still admits the explicit Start
                // and generates the identity used by the production registry/FGS retention guard.
                VoiceController::class.java.getDeclaredField("models").apply { isAccessible = true }
                    .set(original.controller, models)
                VoiceController::class.java.getDeclaredField("call").apply { isAccessible = true }
                    .set(original.controller, media)
                original.controller.executionMode(false)
                original.controller.credentialReady(true)
                original.controller.open()
                withTimeout(2_000) { original.controller.state.first { it.loaded && it.phase == VoicePhase.IDLE } }
                original.controller.permissionResult(requireNotNull(original.controller.permissionRequest()), true)
                withTimeout(2_000) { original.controller.state.first { it.phase == VoicePhase.ACTIVE } }
                val admitted = requireNotNull(runtime.state.value)
                assertEquals(requireNotNull(original.controller.activeCallIdentity()).id, admitted.ownerCallId)
                assertTrue(runtime.isAdmitted(admitted.id))
                assertNotNull(registry.presentation(admitted))
                original.foregroundStopped()
                first.clear()
                assertTrue(runtime.isCurrent(admitted.id))
                val returned = viewModel().also { second.put("voice", it) }
                assertSame(original.controller, returned.controller)
                assertSame(original.setup, returned.setup)
                assertNotNull(registry.presentation(admitted))
                assertEquals(1, promotions)
                assertNull(runtime.launch("expired"))
                runtime.end(admitted.id)
                withTimeout(2_000) { stopped.await() }
                assertNull(runtime.launch(admitted.id))
                second.clear()
            }
        } finally {
            withContext(Dispatchers.Main.immediate) { first.clear(); second.clear(); scope.cancel() }
            client.close()
        }
    }
}
