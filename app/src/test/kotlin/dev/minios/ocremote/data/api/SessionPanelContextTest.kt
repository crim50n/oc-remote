package dev.minios.ocremote.data.api

import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.ui.screens.sessions.ArtifactManager
import dev.minios.ocremote.ui.screens.sessions.SessionDetailsManager
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SessionPanelContextTest {
    @get:Rule val temporary = TemporaryFolder()
    private val json = Json { ignoreUnknownKeys = true }
    private val conn = ServerConnection("https://panels.example", null)
    private fun api(client: io.ktor.client.HttpClient): OpenCodeApi {
        val context = object : ContextWrapper(null) { override fun getCacheDir() = temporary.root }
        val store = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences) = transform(data.value).also { data.value = it }
        }
        return OpenCodeApi(client, json, SettingsRepository(store, json, context), MessageImageCache(context))
    }

    @Test fun legacyNotificationReplyKeepsTheVerifiedWorkspaceThroughReadback() = runBlocking {
        ServerProtocolRegistry.clear()
        val requests = mutableListOf<String>()
        val engine = FixtureEngine { request ->
            when (val path = request.url.encodedPath) {
                "/api/info" -> FixtureResponse("{}", 404)
                "/global/health" -> FixtureResponse("""{"healthy":true,"version":"1.19.5"}""")
                else -> {
                    requests.add(path)
                    assertEquals("ws_target", request.url.parameters["workspace"])
                    assertEquals("/repo", request.headers["x-opencode-directory"])
                    when (path) {
                        "/session/s" -> FixtureResponse("""{"id":"s","directory":"/repo","workspaceID":"ws_target","time":{"created":1,"updated":1}}""")
                        "/session/s/prompt_async" -> FixtureResponse("", 204)
                        "/session/s/message/msg_reply" -> FixtureResponse(
                            """{"info":{"id":"msg_reply","sessionID":"s","role":"user","time":{"created":2}},"parts":[]}"""
                        )
                        else -> error("Unexpected reply request $path")
                    }
                }
            }
        }
        try {
            fixtureClient(engine, json).use { client ->
                val api = api(client)
                val session = api.getSession(conn, "s", "/repo", "ws_target")
                api.promptAsync(conn, session.id, "msg_reply", listOf(PromptPart("text", text = "Continue")),
                    directory = session.directory, workspaceId = session.workspaceId)
                val reply = api.getMessage(conn, session.id, "msg_reply", session.directory, session.workspaceId)
                assertEquals("msg_reply", reply.info.id)
                assertEquals(listOf("/session/s", "/session/s/prompt_async", "/session/s/message/msg_reply"), requests)
            }
        } finally {
            ServerProtocolRegistry.clear()
        }
    }

    @Test fun movedArtifactEditorKeepsTextAndBlocksPublication() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        var connected = false
        val original = Session(id = "s", directory = "/a", time = Session.Time(1, 1))
        val sessions = MutableStateFlow(listOf(original))
        val engine = FixtureEngine { error("A moved editor must not publish to either location") }
        fixtureClient(engine, json).use { client ->
            try {
                val manager = ArtifactManager(scope, api(client), conn, { connected }, emptyFlow(), sessions, canOpen = { true })
                manager.open(original)
                manager.edit(true)
                manager.putFile("index.html", "unsaved text")
                manager.putFile("extra.txt", "second draft")
                sessions.value = listOf(original.copy(directory = "/b"))
                withTimeout(5_000) { manager.state.first { it.contextChanged } }
                connected = true
                manager.save()
                assertEquals("unsaved text", manager.state.value.files["index.html"])
                assertEquals("/b", manager.state.value.session?.directory)
                assertFalse(manager.state.value.working)
                assertTrue(engine.requests.isEmpty())
                connected = false
                manager.close()
                manager.open(sessions.value.single())
                assertEquals("second draft", manager.state.value.files["extra.txt"])
                assertTrue(manager.state.value.contextChanged)
                manager.prepareCopy()
                assertFalse(manager.state.value.contextChanged)
                assertNull(manager.state.value.content)
                assertEquals("unsaved text", manager.state.value.files["index.html"])
                assertEquals("second draft", manager.state.value.files["extra.txt"])
            } finally { scope.cancel() }
        }
    }

    @Test fun newJobAfterMoveUsesCurrentLocationAndCwd() = runBlocking {
        ServerProtocolRegistry.clear()
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        var connected = false
        val original = Session(id = "s", directory = "/a", time = Session.Time(1, 1))
        val sessions = MutableStateFlow(listOf(original))
        val created = CompletableDeferred<Unit>()
        val engine = FixtureEngine { request ->
            when (request.url.encodedPath) {
                "/api/info" -> FixtureResponse("""{"version":"2.2.5"}""")
                "/api/shell" -> {
                    assertEquals("/b", request.headers["x-opencode-directory"])
                    assertEquals("/b", request.jsonBody(json)["cwd"]!!.jsonPrimitive.content)
                    FixtureResponse("""{"data":{"id":"job","status":"running","command":"pwd","cwd":"/b","shell":"sh","file":"out","metadata":{},"time":{"started":1}}}""")
                }
                else -> FixtureResponse("""{"data":[]}""")
            }
        }
        fixtureClient(engine, json).use { client ->
            try {
                val manager = SessionDetailsManager(scope, api(client), conn, { connected }, json, emptyFlow(), sessions, canOpen = { true })
                manager.open(original)
                sessions.value = listOf(original.copy(directory = "/b"))
                withTimeout(5_000) { manager.state.first { it.session?.directory == "/b" } }
                connected = true
                manager.createJob("pwd") { created.complete(Unit) }
                withTimeout(5_000) { created.await() }
                assertEquals("/b", manager.state.value.selectedJob?.cwd)
            } finally { scope.cancel(); ServerProtocolRegistry.clear() }
        }
    }

    @Test fun legacySkillsCarryWorkspaceRouting() = runBlocking {
        fixtureClient(FixtureEngine { request ->
            assertEquals("wrk_remote", request.url.parameters["workspace"])
            assertEquals("/project", request.url.parameters["directory"])
            FixtureResponse("[]")
        }, json).use { client ->
            assertTrue(readV1Skills(client, json, conn, "/project", "wrk_remote").isEmpty())
        }
    }
}
