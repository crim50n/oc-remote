package dev.minios.ocremote.data.voice

import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import dev.minios.ocremote.data.api.*
import dev.minios.ocremote.data.repository.*
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.domain.model.Session
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VoiceSessionActionsFactoryTest {
    @get:Rule val temporary = TemporaryFolder()

    private suspend fun fixture(
        setup: suspend (SettingsRepository, ServerEventStore, ServerConfig, ServerConfig) -> Unit = { _, _, _, _ -> },
        block: suspend (VoiceAppReadTools, ServerConfig, ServerConfig,
            FixtureEngine, ServerConnectionStateRepository, VoiceAppTools) -> Unit,
    ) {
        val context = object : ContextWrapper(null) {
            override fun getCacheDir() = temporary.root
        }
        val store = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
                transform(data.value).also { data.value = it }
        }
        val json = Json { ignoreUnknownKeys = true }
        val engine = FixtureEngine { request ->
            when (request.url.encodedPath) {
                "/api/info" -> FixtureResponse("""{"version":"2.2.5"}""")
                "/api/project" -> FixtureResponse("""[{"id":"prj_allowed","canonical":"/allowed","sandboxes":["/allowed/worktree"]},{"id":"prj_old","canonical":"/archived","time":{"created":1,"updated":2,"archived":3}}]""")
                else -> error("Unexpected network operation: " + request.method + " " + request.url.encodedPath)
            }
        }
        val client = fixtureClient(engine, json)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val settings = SettingsRepository(store, json, context)
            val api = OpenCodeApi(client, json, settings, MessageImageCache(context))
            val servers = ServerRepository(store, api, json)
            val one = servers.addServer("https://voice-factory-one.invalid", username = "")
            val two = servers.addServer("https://voice-factory-two.invalid", username = "")
            val connections = ServerConnectionStateRepository().apply {
                updateConfigurations(listOf(one, two))
                updateConnectedServerIds(setOf(one.id, two.id))
            }
            val events = ServerEventStore(scope)
            val reads = VoiceAppReadTools(api, servers, events, connections)
            val appTools = VoiceAppTools(servers, events, settings, VoiceAppLocationHub(), VoiceAppNavigation(), reads)
            setup(settings, events, one, two)
            block(reads, one, two, engine, connections, appTools)
        } finally { scope.cancel(); client.close(); ServerProtocolRegistry.clear() }
    }

    @Test fun sessionAndServerGrantsRejectDisallowedActionsBeforeAnyHttp() = runBlocking {
        fixture { reads, one, two, engine, _, _ ->
            val onlySession = reads.sessionActions(one.id, "ses_original", { true },
                VoiceAssistantGrant(VoiceAssistantScope.SESSION, one.id, "ses_original"))
            val rejectedCreate = Json.parseToJsonElement(onlySession.execute("create_session",
                buildJsonObject { put("directory", "/allowed"); put("title", "") })).jsonObject
            assertEquals("unknown_or_disallowed_project", rejectedCreate["reason"]!!.jsonPrimitive.content)
            val rejectedRead = Json.parseToJsonElement(onlySession.execute("list_models",
                buildJsonObject { put("session_id", "ses_other") })).jsonObject
            assertEquals("unknown_or_disconnected_session", rejectedRead["reason"]!!.jsonPrimitive.content)
            val oneServer = reads.sessionActions(one.id, null, { true },
                VoiceAssistantGrant(VoiceAssistantScope.SERVER, one.id))
            val crossServer = Json.parseToJsonElement(oneServer.execute("create_session",
                buildJsonObject { put("server_id", two.id); put("directory", "/allowed") })).jsonObject
            assertEquals("wrong_server", crossServer["reason"]!!.jsonPrimitive.content)
            val wrongModelServer = Json.parseToJsonElement(oneServer.execute("list_models",
                buildJsonObject { put("server_id", two.id); put("session_id", "ses_original") })).jsonObject
            assertEquals("wrong_server", wrongModelServer["reason"]!!.jsonPrimitive.content)
            val wrongSwitchServer = Json.parseToJsonElement(oneServer.execute("switch_model", buildJsonObject {
                put("server_id", two.id); put("session_id", "ses_original")
                put("provider_id", "p"); put("model_id", "m"); put("variant", JsonNull)
            })).jsonObject
            assertEquals("wrong_server", wrongSwitchServer["reason"]!!.jsonPrimitive.content)
            assertTrue(engine.requests.isEmpty())
        }
    }

    @Test fun projectResolutionUsesActualDirectoriesAndStructuralRevisionIdentity() = runBlocking {
        fixture { reads, one, _, engine, connections, _ ->
            assertNull(reads.projectLocation(one.id, null))
            assertNull(reads.projectLocation(one.id, "/unverified"))
            assertNull(reads.projectLocation(one.id, "/archived"))
            val location = requireNotNull(reads.projectLocation(one.id, "/allowed/worktree"))
            assertEquals("prj_allowed", location.projectId)
            assertTrue(reads.projectLocationCurrent(location))
            assertTrue(engine.requests.all { it.method == io.ktor.http.HttpMethod.Get })
            connections.updateConnectedServerIds(emptySet())
            assertFalse(reads.projectLocationCurrent(location))
        }
    }

    @Test fun appRouterRejectsOtherSessionsAndServersBeforeReadersOrMutationHandlers() = runBlocking {
        fixture { reads, one, two, engine, _, appTools ->
            val grant = VoiceAssistantGrant(VoiceAssistantScope.SESSION, one.id, "ses_original")
            // Deliberately provide a wider handler: the captured app grant must reject before dispatch.
            val widerActions = reads.sessionActions(one.id, "ses_original", { true },
                VoiceAssistantGrant(VoiceAssistantScope.SERVER, one.id))
            fun target(extra: JsonObject = JsonObject(emptyMap())) = buildJsonObject {
                put("server_id", one.id); put("session_id", "ses_other")
                extra.forEach { (name, value) -> put(name, value) }
            }
            val cases = listOf(
                "read_session" to target(buildJsonObject { put("cursor", JsonNull); put("limit", 8) }),
                "list_requests" to target(),
                "list_models" to target(),
                "switch_model" to target(buildJsonObject {
                    put("provider_id", "p"); put("model_id", "m"); put("variant", JsonNull)
                }),
                "interrupt_session" to target(),
                "list_queued" to target(),
                "steer_queued" to target(buildJsonObject { put("message_id", "msg_queued") }),
                "cancel_queued" to target(buildJsonObject { put("message_id", "msg_queued") }),
                "pin_session" to target(),
                "unpin_session" to target(),
                "open_session" to target(),
                "send_message" to target(buildJsonObject { put("delivery", "queue"); put("text", "Read only") }),
                "wait_for_session" to target(buildJsonObject { put("task_id", JsonNull); put("timeout_ms", 0) }),
                "reply_permission" to target(buildJsonObject {
                    put("request_id", "per_one"); put("decision", "once"); put("note", JsonNull)
                }),
                "answer_question" to target(buildJsonObject {
                    put("form_id", "frm_one"); put("answers", JsonArray(listOf(JsonArray(listOf(JsonPrimitive("A"))))))
                }),
                "dismiss_question" to target(buildJsonObject { put("form_id", "frm_one") }),
            )
            for ((name, arguments) in cases) {
                val answer = Json.parseToJsonElement(appTools.execute(name, arguments, one.id,
                    originalSessionId = "ses_original", sessionActions = widerActions, grant = grant)).jsonObject
                assertEquals(name, "scope_denied", answer["reason"]!!.jsonPrimitive.content)
                assertTrue(name, engine.requests.isEmpty())
            }
            val serverGrant = VoiceAssistantGrant(VoiceAssistantScope.SERVER, one.id)
            for (name in listOf("read_session", "list_models", "pin_session")) {
                val arguments = JsonObject(cases.single { it.first == name }.second + ("server_id" to JsonPrimitive(two.id)))
                val answer = Json.parseToJsonElement(appTools.execute(name, arguments, one.id,
                    originalSessionId = "ses_original", sessionActions = widerActions, grant = serverGrant)).jsonObject
                assertEquals(name, "scope_denied", answer["reason"]!!.jsonPrimitive.content)
            }
            assertTrue(engine.requests.isEmpty())
        }
    }

    @Test fun cachedUnreadNeverUsesTheSameSessionIdFromAnotherServer() = runBlocking {
        fixture(setup = { settings, events, one, two ->
            settings.markSessionRead(one.id, "ses_same", 1, 10)
            val first = Session("ses_same", directory = "/allowed", title = "Selected server",
                serverId = one.id, time = Session.Time(1, 10))
            events.forServer(one.id).upsertSession(one.id, first)
            events.forServer(two.id).upsertSession(two.id, first.copy(serverId = two.id,
                title = "Other server", time = Session.Time(1, 99)))
            withTimeout(5_000) { events.sessions.first { it.size == 2 } }
        }) { _, one, _, engine, connections, appTools ->
            // The disconnected server deliberately selects the existing cached fallback.
            connections.updateConnectedServerIds(emptySet())
            fun arguments(filter: JsonElement) = buildJsonObject {
                put("server_id", one.id); put("filter", filter); put("limit", 20); put("cursor", JsonNull)
            }
            val grant = VoiceAssistantGrant(VoiceAssistantScope.APPLICATION)
            val page = Json.parseToJsonElement(appTools.execute("list_sessions", arguments(JsonNull),
                null, grant = grant)).jsonObject
            assertEquals("cached_sessions", page["source"]!!.jsonPrimitive.content)
            val row = page["sessions"]!!.jsonArray.single().jsonObject
            assertEquals("Selected server", row["title"]!!.jsonPrimitive.content)
            assertFalse(row["unread"]!!.jsonPrimitive.boolean)
            val unread = Json.parseToJsonElement(appTools.execute("list_sessions", arguments(JsonPrimitive("unread")),
                null, grant = grant)).jsonObject
            assertTrue(unread["sessions"]!!.jsonArray.isEmpty())
            assertTrue(engine.requests.isEmpty())
        }
    }
}
