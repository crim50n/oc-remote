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
                val operation = scope.launch {
                    runtime.run(launch, MutableStateFlow(VoiceCallStatus(VoiceCallPhase.ACTIVE)),
                        original.controller::stop, { it }) { awaitCancellation() }
                }
                yield()
                assertTrue(runtime.isAdmitted("retained-call"))
                original.foregroundStopped()
                first.clear()
                assertTrue(runtime.isCurrent("retained-call"))
                val returned = viewModel().also { second.put("voice", it) }
                assertSame(original.controller, returned.controller)
                assertSame(original.setup, returned.setup)
                assertEquals(1, promotions)
                assertNull(runtime.launch("expired"))
                runtime.end("retained-call")
                operation.join()
                assertNull(runtime.launch("retained-call"))
                second.clear()
            }
        } finally {
            withContext(Dispatchers.Main.immediate) { first.clear(); second.clear(); scope.cancel() }
            client.close()
        }
    }
}
