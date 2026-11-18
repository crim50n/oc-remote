package dev.minios.ocremote.voice

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.data.api.MessageImageCache
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.repository.ServerEventStore
import dev.minios.ocremote.data.repository.ServerRepository
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.data.voice.VoiceAppLocationHub
import dev.minios.ocremote.data.voice.VoiceAppNavigation
import dev.minios.ocremote.data.voice.VoiceAppTools
import dev.minios.ocremote.data.voice.VoiceAppReadTools
import dev.minios.ocremote.di.NetworkModule
import dev.minios.ocremote.domain.model.Session
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Local app favorites only. No network, voice call, server mutations or permission changes. */
@RunWith(AndroidJUnit4::class)
class VoiceAppFavoriteToolsTest {
    @Test fun modelPinsKnownSessionUsingExactlyTheSameSettingsAsTheApp() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val json = NetworkModule.provideJson()
        val store = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                transform(data.value).also { data.value = it }
        }
        val settings = SettingsRepository(store, json, context)
        val client = NetworkModule.provideHttpClient(json)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val api = OpenCodeApi(client, json, settings, MessageImageCache(context))
            val servers = ServerRepository(store, api, json)
            val server = servers.addServer("https://no-network.invalid", username = "")
            val other = servers.addServer("https://other.invalid", username = "")
            val events = ServerEventStore(scope)
            events.setSessions(server.id, listOf(
                Session("ses_pin", directory = "/work/alpha", projectId = "prj_alpha",
                    title = "Fix project", time = Session.Time(1, 15)),
            ))
            events.setSessions(other.id, listOf(
                Session("ses_pin", directory = "/work/beta", projectId = "prj_beta",
                    title = "Other server", time = Session.Time(1, 20)),
            ))
            withTimeout(5_000) {
                events.sessions.first { all -> all.count { it.id == "ses_pin" } == 2 }
            }
            val connectionState = ServerConnectionStateRepository().apply {
                updateConfigurations(listOf(server, other))
                updateConnectedServerIds(setOf(server.id, other.id))
            }
            val reads = VoiceAppReadTools(api, servers, events, connectionState)
            val tools = VoiceAppTools(servers, events, settings, VoiceAppLocationHub(),
                VoiceAppNavigation(), reads)
            fun args(session: String) = buildJsonObject { put("session_id", session) }
            val pinned = Json.parseToJsonElement(tools.execute("pin_session", args("ses_pin"),
                server.id)).jsonObject
            assertEquals("ok", pinned["status"]!!.jsonPrimitive.content)
            assertEquals(true, pinned["pinned"]!!.jsonPrimitive.boolean)
            assertEquals(listOf("ses_pin"), settings.favoriteSessionIds(server.id).first())
            assertTrue(settings.favoriteSessionIds(other.id).first().isEmpty())
            // Exact repeat is idempotent and does not re-order the same favorite.
            tools.execute("pin_session", args("ses_pin"), server.id)
            assertEquals(listOf("ses_pin"), settings.favoriteSessionIds(server.id).first())
            val projects = Json.parseToJsonElement(tools.execute("list_projects",
                buildJsonObject { put("server_id", JsonPrimitive(server.id)) }, server.id)).jsonObject
            assertEquals(false, projects["complete"]!!.jsonPrimitive.boolean)
            assertEquals("prj_alpha",
                projects["projects"]!!.jsonArray.single().jsonObject["project_id"]!!.jsonPrimitive.content)
            val unpinned = Json.parseToJsonElement(tools.execute("unpin_session",
                args("ses_pin"), server.id)).jsonObject
            assertEquals(false, unpinned["pinned"]!!.jsonPrimitive.boolean)
            assertTrue(settings.favoriteSessionIds(server.id).first().isEmpty())
            assertEquals("failed", Json.parseToJsonElement(tools.execute("pin_session",
                args("ses_missing"), server.id)).jsonObject["status"]!!.jsonPrimitive.content)
        } finally {
            scope.cancel()
            client.close()
        }
    }
}
