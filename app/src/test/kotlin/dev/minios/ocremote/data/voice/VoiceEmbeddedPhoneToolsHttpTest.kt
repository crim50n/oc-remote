package dev.minios.ocremote.data.voice

import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import dev.minios.ocremote.data.api.*
import dev.minios.ocremote.data.repository.*
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Direct Live wire + real native tool dispatcher + actual OpenCode API, with fixture-only IO. */
class VoiceEmbeddedPhoneToolsHttpTest {
    @get:Rule val temporary = TemporaryFolder()
    private val json = Json { ignoreUnknownKeys = true }
    private val sdp = "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n"
    private val sessionId = "ses_target"
    private val directory = "/fixture/project"
    private val serverUrl = "https://coding-tools-fixture.invalid"
    private val connection = ServerConnection.from(serverUrl, "fixture-user", "fixture-password")
    private val permissionId = "perm_fixture"
    private val session = """{"id":"$sessionId","title":"Fixture project","projectID":"prj_target","agent":"build","model":{"id":"fixture-code-model","providerID":"fixture-provider"},"location":{"directory":"$directory"},"time":{"created":1,"busy":2,"idle":3}}"""
    private val history = """{"id":"msg_previous","type":"assistant","time":{"created":2,"completed":3},"content":[{"type":"text","text":"Earlier verified conversation."}]}"""

    @Test fun noLinkedSessionUsesManagedToolLoopAndOnlyTheOpenCodeCredentialForSessionOperations() = runBlocking {
        withTimeout(25_000) {
            val permissionPending = AtomicBoolean(true)
            val admittedPrompt = AtomicReference<String?>(null)
            val sentText = "Summarize the README without editing files."
            val engine = FixtureEngine { request ->
                val path = request.url.encodedPath
                val auth = request.headers[HttpHeaders.Authorization]
                when (request.url.host) {
                    "api.openai.com" -> {
                        assertEquals("Bearer fixture-live-1.1-only", auth)
                        assertEquals(HttpMethod.Post, request.method)
                        when (path) {
                            "/v1/live/sessions" -> {
                                val sessionSpec = request.jsonBody(json).getValue("session").jsonObject
                                assertEquals(JsonPrimitive("gpt-live-1.1"), sessionSpec["model"])
                                assertTrue(sessionSpec.getValue("instructions").jsonPrimitive.content.contains(
                                    "Delegate to the backend before answering"))
                                assertFalse(sessionSpec.getValue("instructions").jsonPrimitive.content.contains("SpawnThinking"))
                                val delegated = sessionSpec.getValue("delegation").jsonObject
                                assertEquals(JsonPrimitive("responses"), delegated["type"])
                                val responses = delegated.getValue("responses").jsonObject
                                assertEquals(JsonPrimitive("gpt-6.1-sol"), responses["model"])
                                assertEquals(JsonPrimitive("low"), responses.getValue("reasoning").jsonObject["effort"])
                                val tools = responses.getValue("tools").jsonArray.map { it.jsonObject }
                                assertTrue(tools.all { it["strict"] == JsonPrimitive(false) })
                                val names = tools.map { it.getValue("name").jsonPrimitive.content }
                                assertTrue(names.containsAll(listOf("list_servers", "list_sessions", "open_session",
                                    "session_status", "read_session", "send_message", "list_requests", "reply_permission")))
                                assertFalse("Unlinked call must not advertise delegate", "delegate" in names)
                                fun required(name: String) = tools.single { it["name"] == JsonPrimitive(name) }
                                    .getValue("parameters").jsonObject.getValue("required").jsonArray
                                    .map { it.jsonPrimitive.content }.toSet()
                                assertEquals(emptySet<String>(), required("list_sessions"))
                                assertEquals(emptySet<String>(), required("read_session"))
                                assertEquals(setOf("query"), required("search_sessions"))
                                assertEquals(setOf("server_id", "session_id"), required("open_session"))
                                assertEquals(setOf("server_id", "session_id", "text"), required("send_message"))
                                assertNull(sessionSpec["audio"]?.jsonObject?.get("input"))
                                assertFalse(responses.toString().contains("fixture-password"))
                                FixtureResponse("""{"session":{"id":"live_fixture"},"transport":{"type":"webrtc","sdp":${JsonPrimitive(sdp)}}}""",
                                    status = 201)
                            }
                            "/v1/live/sessions/live_fixture/hangup" -> FixtureResponse("", status = 204)
                            else -> error("The tool route cannot use any other phone-key API: $path")
                        }
                    }
                    "coding-tools-fixture.invalid" -> {
                        assertEquals(connection.authHeader, auth)
                        when (path) {
                            "/api/info" -> FixtureResponse("""{"version":"2.4.0"}""")
                            "/api/session" -> {
                                assertEquals(HttpMethod.Get, request.method)
                                assertEquals("null", request.url.parameters["parentID"])
                                FixtureResponse("""{"data":[$session],"cursor":{}}""")
                            }
                            "/api/session/$sessionId" -> FixtureResponse("""{"data":$session}""")
                            "/api/session/active" -> FixtureResponse("""{"data":{}}""")
                            "/api/form", "/api/session/$sessionId/inbox" -> FixtureResponse("""{"data":[]}""")
                            "/api/permission/request" -> FixtureResponse(if (permissionPending.get())
                                """{"data":[{"id":"$permissionId","sessionID":"$sessionId","action":"read","resources":["README.md"],"save":[]},{"id":"perm_unrelated","sessionID":"ses_unrelated","action":"read","resources":["other"],"save":[]}]}"""
                                else """{"data":[]}""")
                            "/api/session/$sessionId/permission/$permissionId/reply" -> {
                                assertEquals(HttpMethod.Post, request.method)
                                assertTrue(permissionPending.compareAndSet(true, false))
                                assertEquals(buildJsonObject { put("decision", "once") }, request.jsonBody(json))
                                FixtureResponse("", status = 204)
                            }
                            "/api/session/$sessionId/prompt" -> {
                                assertEquals(HttpMethod.Post, request.method)
                                assertFalse("Pending input must prevent a steering prompt", permissionPending.get())
                                val body = request.jsonBody(json)
                                val id = body.getValue("id").jsonPrimitive.content
                                assertTrue(admittedPrompt.compareAndSet(null, id))
                                assertEquals(directory, request.headers["x-opencode-directory"])
                                assertEquals(buildJsonObject {
                                    put("id", id); put("text", sentText); put("delivery", "steer"); put("resume", true)
                                }, body)
                                FixtureResponse("""{"data":{"id":"$id","sessionID":"$sessionId","type":"user",
                                    "payload":{"text":${JsonPrimitive(sentText)}},"delivery":"steer","time":{"created":4}}}""")
                            }
                            "/api/session/$sessionId/message" -> {
                                val prompt = admittedPrompt.get()
                                val items = if (prompt == null) history else
                                    """{"id":"msg_idle","type":"idle","outcome":"succeeded","time":{"created":7}},
                                       {"id":"msg_result","type":"assistant","time":{"created":5,"completed":6},
                                        "content":[{"type":"text","text":"README summary confirmed."}]},
                                       {"id":"$prompt","type":"user","payload":{"text":${JsonPrimitive(sentText)}},"time":{"created":4}},
                                       {"id":"msg_old_idle","type":"idle","outcome":"succeeded","time":{"created":3}}"""
                                FixtureResponse("""{"data":[$items],"cursor":{}}""")
                            }
                            else -> error("Unexpected OpenCode tool request: ${request.method} $path")
                        }
                    }
                    else -> error("Unapproved network host")
                }
            }
            ServerProtocolRegistry.clear()
            val client = fixtureClient(engine, json)
            val store = object : DataStore<Preferences> {
                override val data = MutableStateFlow(emptyPreferences())
                override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
                    transform(data.value).also { data.value = it }
            }
            val context = object : ContextWrapper(null) { override fun getCacheDir() = temporary.root }
            val settings = SettingsRepository(store, json, context)
            val api = OpenCodeApi(client, json, settings, MessageImageCache(context))
            val servers = ServerRepository(store, api, json)
            val server = servers.addServer(serverUrl, username = "fixture-user", password = "fixture-password")
            val connections = ServerConnectionStateRepository().apply {
                updateConfigurations(listOf(server))
                updateConnectedServerIds(setOf(server.id))
            }
            val events = ServerEventStore(this)
            val approval = VoiceUserApproval().apply { setForeground(true) }
            val location = VoiceAppLocationHub()
            val navigation = VoiceAppNavigation()
            val reads = VoiceAppReadTools(api, servers, events, connections, approval)
            val appTools = VoiceAppTools(servers, events, settings, location, navigation, reads)
            val repository = V2VoiceDelegationRepository(json, connections::connectionSnapshot, voiceEngineFactory(engine))
            val call = VoiceCallIdentity("tools-fixture-call", 1)
            val tools = VoiceEmbeddedToolLease.open(null, repository, json, current = { true },
                codingCurrent = { false },
                appLocation = { location.state.value }, appTools = appTools, callIdentity = call,
                grant = VoiceAssistantGrant(VoiceAssistantScope.APPLICATION))
            val media = VoiceMediaCoordinator(this, repository, VoiceDelegationProtocol(json), report = {})
            val attachment = media.attach(call, null, VoiceEngine.LIVE, "webrtc", { true }, {}, {},
                embeddedResponses = VoiceLiveResponsesConfig(tools::instructions, tools.definitions, tools::execute))
            val batches = Channel<List<JsonObject>>(16)
            val writer = launch(start = CoroutineStart.UNDISPATCHED) { attachment.pump { batches.trySend(it).isSuccess } }
            val navigations = mutableListOf<String>()
            val observer = launch(start = CoroutineStart.UNDISPATCHED) {
                navigation.commands.collect {
                    assertEquals(server.id, it.serverId)
                    assertTrue(it.verifiedRemoteRoot)
                    navigations += it.sessionId
                    location.publish(VoiceAppPage.CHAT, VoiceViewedSession(server.id, it.sessionId, directory))
                    navigation.acknowledge(it.id, true)
                }
            }
            try {
                assertTrue(VoiceOptions().responsesEnabled)
                OpenAiPhoneVoiceApi(json, voiceEngineFactory(engine)).use { phone ->
                    PhoneVoiceKey.fromUserInput("fixture-live-1.1-only".toCharArray()).use { key ->
                        val config = attachment.session(voiceSession(VoiceEngine.LIVE, ""), "gpt-live-1.1")
                        val handshake = VoiceRtcHandshake(peer(), json, VoiceEngine.LIVE, VoiceRtcSignaling.OPENAI_LIVE,
                            "gpt-live-1.1", config) { attachment.isCurrent }
                        lateinit var ticket: VoiceTicket
                        handshake.connect { offer ->
                            phone.session(key, "gpt-live-1.1", config, "webrtc", offer) { true }.also { ticket = it }
                        }
                        try {
                            handshake.configure({ """{"type":"session.started","session":{"id":"live_fixture","model":"gpt-live-1.1","delegation":{"type":"responses"}}}""" },
                                { attachment.receive(it) }, linked = true)
                            val turns = Turns(handshake, attachment, batches)
                            fun target(extra: JsonObject = buildJsonObject {}) = buildJsonObject {
                                put("server_id", server.id); put("session_id", sessionId)
                                extra.forEach { (name, value) -> put(name, value) }
                            }
                            val inventory = turns.invoke("Which OpenCode servers are saved?", "list_servers")
                            assertEquals(JsonPrimitive(server.id),
                                inventory.getValue("servers").jsonArray.single().jsonObject["server_id"])
                            val listed = turns.invoke("List my OpenCode sessions.", "list_sessions")
                            val discovered = listed.getValue("sessions").jsonArray.single().jsonObject
                            assertEquals(JsonPrimitive(sessionId), discovered["session_id"])
                            assertEquals(JsonPrimitive(server.id), discovered["server_id"])
                            val second = servers.addServer("https://another-coding-server.invalid")
                            connections.updateConfigurations(listOf(server, second))
                            connections.updateConnectedServerIds(setOf(server.id, second.id))
                            val ambiguous = turns.invoke("List the sessions.", "list_sessions")
                            assertEquals(JsonPrimitive("explicit_server_required"), ambiguous["reason"])
                            val matches = turns.invoke("Find Fixture project on the first server.", "search_sessions",
                                buildJsonObject { put("server_id", server.id); put("query", "Fixture project") })
                            assertEquals(JsonPrimitive(sessionId),
                                matches.getValue("sessions").jsonArray.single().jsonObject["session_id"])
                            val status = turns.invoke("What is the status of Fixture project?", "session_status", target())
                            assertEquals(JsonPrimitive("idle"), status["work_status"])
                            assertEquals(JsonPrimitive(1), status["pending_permissions"])
                            val addressedHistory = turns.invoke("Read Fixture project before opening it.", "read_session", target())
                            assertTrue(addressedHistory.toString().contains("Earlier verified conversation."))
                            assertTrue(navigations.isEmpty())
                            val opened = turns.invoke("Open Fixture project.", "open_session", target())
                            assertEquals(JsonPrimitive(true), opened["opened"])
                            assertEquals(listOf(sessionId), navigations)
                            val messages = turns.invoke("Read the chat I am viewing.", "read_session")
                            assertTrue(messages.toString().contains("Earlier verified conversation."))

                            val task = target(buildJsonObject { put("text", sentText) })
                            val noTarget = turns.invoke("Ask a coding session to summarize the README.", "send_message",
                                buildJsonObject { put("text", sentText) })
                            assertEquals(JsonPrimitive("invalid_tool_arguments"), noTarget["reason"])
                            val noBoundary = turns.invoke("Ask Fixture project to summarize the README.", "send_message",
                                task, includeOffset = false)
                            assertEquals(JsonPrimitive("new_input_before_admission"), noBoundary["reason"])
                            assertNull(admittedPrompt.get())
                            val blocked = turns.invoke("Ask Fixture project to summarize the README without edits.", "send_message", task)
                            assertEquals(JsonPrimitive("needs_input"), blocked["status"])
                            assertEquals(JsonPrimitive(false), blocked["admission_attempted"])
                            assertNull(admittedPrompt.get())

                            val listedRequests = turns.invoke("What permission is it waiting on?", "list_requests", target())
                            assertTrue(listedRequests.toString().contains(permissionId))
                            assertFalse(listedRequests.toString().contains("perm_unrelated"))
                            val permission = target(buildJsonObject {
                                put("request_id", permissionId); put("decision", "once"); put("note", JsonNull)
                            })
                            val rejected = turns.invoke("Allow that read once.", "reply_permission", permission) {
                                val visible = approval.pending.filterNotNull().first()
                                assertEquals(permissionId, visible.requestId)
                                assertTrue(permissionPending.get())
                                approval.complete(visible.id, false)
                            }
                            assertEquals(JsonPrimitive("user_confirmation_missing_or_denied"), rejected["reason"])
                            assertTrue(permissionPending.get())
                            val authorized = turns.invoke("Allow that read once.", "reply_permission", permission) {
                                val visible = approval.pending.filterNotNull().first()
                                assertEquals(sessionId, visible.sessionId)
                                assertTrue(permissionPending.get())
                                approval.complete(visible.id, true)
                            }
                            assertEquals(JsonPrimitive("acknowledged"), authorized["status"])
                            assertFalse(permissionPending.get())

                            val admitted = turns.invoke("Now send the README summary request without edits.", "send_message", task)
                            assertEquals(JsonPrimitive(true), admitted["admission_confirmed"])
                            assertEquals(JsonPrimitive(admittedPrompt.get()), admitted["prompt_id"])
                            val result = turns.invoke("What was the result of that exact task?", "wait_for_session",
                                target(buildJsonObject { put("task_id", admitted.getValue("task_id")); put("timeout_ms", 1000) }))
                            assertEquals(JsonPrimitive("completed"), result["status"])
                            assertTrue(result.getValue("text").jsonPrimitive.content.contains("README summary confirmed."))
                            assertTrue(attachment.isCurrent)
                        } finally { ticket.close() }
                    }
                }
                assertEquals(listOf("/v1/live/sessions", "/v1/live/sessions/live_fixture/hangup"),
                    engine.requests.filter { it.url.host == "api.openai.com" }.map { it.url.encodedPath })
                assertEquals(listOf("/api/session/$sessionId/permission/$permissionId/reply", "/api/session/$sessionId/prompt"),
                    engine.requests.filter { it.url.host == "coding-tools-fixture.invalid" && it.method != HttpMethod.Get }
                        .map { it.url.encodedPath })
            } finally {
                observer.cancelAndJoin()
                media.close(); writer.join()
                tools.close(); coroutineContext.cancelChildren()
                repository.close(); client.close(); ServerProtocolRegistry.clear()
            }
        }
    }

    private fun peer() = object : VoiceRtcPeer {
        override fun createEvents(spec: VoiceRtcChannelSpec) = Unit
        override suspend fun offer() = sdp
        override suspend fun answer(sdp: String) = Unit
        override suspend fun connected() = Unit
        override suspend fun eventsOpen() = Unit
        override fun send(event: JsonObject): Boolean = error("No separate Realtime setup event")
        override fun capture(enabled: Boolean) = Unit
        override fun remoteAudio(enabled: Boolean) = Unit
    }

    private class Turns(
        private val handshake: VoiceRtcHandshake,
        private val attachment: VoiceMediaAttachment,
        private val outgoing: Channel<List<JsonObject>>,
    ) {
        private var next = 0
        private fun event(raw: String) = handshake.event(raw, linked = true,
            envelope = { root, rejection -> attachment.receive(root, rejection) })

        suspend fun invoke(spoken: String, tool: String, arguments: JsonObject = buildJsonObject {},
            includeOffset: Boolean = true,
            beforeResult: suspend () -> Unit = {},
        ): JsonObject {
            val sequence = ++next
            val start = sequence * 1000
            val delegation = "delegation_$sequence"
            val response = "resp_$sequence"
            val call = "call_$sequence"
            event("""{"type":"session.input_transcript.delta","start_ms":$start,"end_ms":${start + 90},"delta":${JsonPrimitive(spoken)}}""")
            val offset = if (includeOffset) ""","offset_ms":${start + 100}""" else ""
            event("""{"type":"session.delegation.created"$offset,"delegation":{"id":"$delegation","target":"responses"}}""")
            fun nested(payload: String) = event("""{"type":"response.event","delegation_id":"$delegation","event":$payload}""")
            nested("""{"type":"response.created","response":{"id":"$response"}}""")
            nested("""{"type":"response.output_item.done","item":{"type":"function_call","status":"completed","call_id":"$call","name":"$tool","arguments":${JsonPrimitive(arguments.toString())}}}""")
            nested("""{"type":"response.completed","response":{"id":"$response","status":"completed","output":[]}}""")
            beforeResult()
            val batch = outgoing.receive()
            assertEquals(listOf(JsonPrimitive("response.item.create"), JsonPrimitive("response.create")),
                batch.map { it["type"] })
            assertEquals(setOf("type", "event_id"), batch.last().keys)
            val output = batch.first().getValue("item").jsonObject
            assertEquals(JsonPrimitive("function_call_output"), output["type"])
            assertEquals(JsonPrimitive(call), output["call_id"])
            val followUp = "${response}_continued"
            nested("""{"type":"response.created","response":{"id":"$followUp"}}""")
            nested("""{"type":"response.completed","response":{"id":"$followUp","status":"completed","output":[]}}""")
            assertEquals("The tool finished.", event("""{"type":"session.output_transcript.delta","start_ms":${start + 120},"end_ms":${start + 170},"delta":"The tool finished."}""").transcript.single().text)
            return Json.parseToJsonElement(output.getValue("output").jsonPrimitive.content).jsonObject
        }
    }
}
