package dev.minios.ocremote

import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.data.api.MessageIdGenerator
import dev.minios.ocremote.data.api.MessageImageCache
import dev.minios.ocremote.data.api.ModelSelection
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.OpenCodeV2Api
import dev.minios.ocremote.data.api.PromptPart
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocol
import dev.minios.ocremote.data.api.SseClient
import dev.minios.ocremote.data.api.GenerateTextRequest
import dev.minios.ocremote.data.api.GenerationModelRef
import dev.minios.ocremote.data.api.RequestedModelType
import dev.minios.ocremote.data.api.GenerateDecisionsRequest
import dev.minios.ocremote.data.api.DecisionInput
import dev.minios.ocremote.data.api.DecisionQuestion
import dev.minios.ocremote.data.api.DecisionAnswer
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.di.NetworkModule
import dev.minios.ocremote.domain.model.Message
import dev.minios.ocremote.domain.model.Part
import dev.minios.ocremote.domain.model.SessionStatus
import dev.minios.ocremote.domain.model.SseEvent
import dev.minios.ocremote.domain.model.ToolState
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Opt-in: disposable loopback projects; free models or explicitly authorized OpenCode Go tests. */
class DisposableModelRoundTripTest {
    private val args get() = InstrumentationRegistry.getArguments()

    private fun connection(): ServerConnection {
        val url = args.getString("fixtureUrl")
        assumeTrue("Requires a disposable model fixture", url != null)
        require(url!!.matches(Regex("http://127\\.0\\.0\\.1:[0-9]+")))
        require(Regex("/oc-remote-live-[^/]+/V[12]/project$").containsMatchIn(directory()) ||
            directory().startsWith("/tmp/oc-remote-model-fixtures/"))
        return ServerConnection.from(url, "opencode", args.getString("fixturePassword"))
    }
    private fun directory() = args.getString("fixtureDirectory").orEmpty()

    private suspend fun runFixture(block: suspend CoroutineScope.(OpenCodeApi, OpenCodeV2Api, io.ktor.client.HttpClient, Json, ServerConnection, ModelSelection) -> Unit) = coroutineScope {
        val conn = connection()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val json = NetworkModule.provideJson()
        NetworkModule.provideHttpClient(json).use { client ->
            val api = OpenCodeApi(client, json, SettingsRepository(NetworkModule.provideDataStore(context), json, context), MessageImageCache(context))
            val modelId = requireNotNull(args.getString("fixtureModel"))
            val providerId = args.getString("fixtureProvider") ?: "opencode"
            val model = api.listProviderCatalog(conn).all.first { it.id == providerId }.models.getValue(modelId)
            val cost = requireNotNull(model.cost)
            val subscribed = providerId == "opencode-go" && args.getString("fixtureSubscription") == "true"
            require(subscribed || providerId == "opencode" && cost.input == 0.0 && cost.output == 0.0)
            if (subscribed) require(cost.input <= 0.3 && cost.output <= 1.2) { "Choose an economical subscription model" }
            block(api, OpenCodeV2Api(client, json), client, json, conn, ModelSelection(providerId, modelId))
        }
    }

    @Test fun streamingHistoryStopAndReconnect() = runBlocking {
        runFixture { api, _, client, json, conn, model ->
            val session = api.createSession(conn, "Disposable Android generation", directory = directory())
            var stream: Job? = null
            val deltas = AtomicInteger()
            suspend fun connect() {
                val opened = CompletableDeferred<Unit>()
                stream = launch {
                    SseClient(client, json).connectToGlobalEvents(conn, onOpen = { opened.complete(Unit) }).collect { scoped ->
                        when (val event = scoped.event) {
                            is SseEvent.NextTextDelta -> if (event.sessionId == session.id) deltas.incrementAndGet()
                            is SseEvent.MessagePartDelta -> if (event.sessionId == session.id && event.field == "text") deltas.incrementAndGet()
                            else -> Unit
                        }
                    }
                }
                withTimeout(15_000) { opened.await() }
            }
            suspend fun send(text: String): String {
                val messageId = MessageIdGenerator.next()
                api.promptAsync(conn, session.id, messageId,
                    listOf(PromptPart("text", text = text)), model = model, directory = directory())
                return messageId
            }
            suspend fun awaitAnswer(marker: String, parentId: String) = withTimeout(120_000) {
                while (true) {
                    val history = api.listMessages(conn, session.id, limit = 20, directory = directory())
                    history.map { it.info }.filterIsInstance<Message.Assistant>().firstOrNull { it.parentId == parentId && it.error != null }?.let {
                        throw AssertionError("Fixture model returned assistant error: ${it.error?.name}")
                    }
                    if (history.any { row -> (row.info as? Message.Assistant)?.time?.completed != null &&
                            row.parts.filterIsInstance<Part.Text>().any { marker in it.text } }) break
                    delay(500)
                }
            }
            try {
                connect()
                val marker = "ANDROID_OK_${UUID.randomUUID().toString().take(8)}"
                val firstPrompt = send("Reply with exactly $marker. Do not use tools.")
                awaitAnswer(marker, firstPrompt)
                assertTrue("No text deltas observed", deltas.get() > 0)
                val before = deltas.get()
                send("Print the integers from 1 to 10000, one per line. Do not use tools. Begin immediately.")
                withTimeout(90_000) { while (deltas.get() == before) delay(100) }
                assertTrue(api.abortSession(conn, session.id, directory()))
                withTimeout(20_000) {
                    while (true) {
                        val status = api.listSessionStatuses(conn, directory())[session.id]
                        if (status == null || status is SessionStatus.Idle) break
                        delay(200)
                    }
                }
                stream?.cancelAndJoin()
                connect()
                assertTrue(api.listMessages(conn, session.id, limit = 20, directory = directory()).any {
                    it.parts.filterIsInstance<Part.Text>().any { part -> marker in part.text }
                })
                val reconnected = "RECONNECTED_${UUID.randomUUID().toString().take(8)}"
                val beforeReconnectPrompt = deltas.get()
                val nextPrompt = send("Reply with exactly $reconnected. Do not use tools.")
                awaitAnswer(reconnected, nextPrompt)
                assertTrue("No text deltas after reconnect", deltas.get() > beforeReconnectPrompt)
                println("OCREMOTE_FIXTURE streaming=true history=true abort=true reconnect=true")
            } finally {
                stream?.cancelAndJoin()
                api.abortSession(conn, session.id, directory())
                api.deleteSession(conn, session.id)
            }
        }
    }

    @Test fun agentCallsAndroidMcpStatusTool() = runBlocking {
        runFixture { api, v2, _, _, conn, model ->
            assumeTrue("Client-hosted MCP is V2 only", api.serverProtocol(conn) == ServerProtocol.V2)
            val ready = CompletableDeferred<Unit>()
            val nonce = UUID.randomUUID().toString()
            val bridge = v2.clientMcpSocket(conn, "android_fixture", directory())
            val serving = launch { bridge.serve({ buildJsonObject { put("version", "fixture"); put("nonce", nonce); put("foreground", true) } }, { ready.complete(Unit) }) }
            var sessionId: String? = null
            try {
                withTimeout(15_000) { ready.await() }
                // Initialization precedes the server's tools/list and asynchronous registry refresh.
                delay(1_000)
                val created = v2.payload(conn, "/api/session", io.ktor.http.HttpMethod.Post, buildJsonObject {
                    put("title", "Disposable Android MCP")
                    putJsonObject("location") { put("directory", directory()) }
                    putJsonArray("permissions") { add(buildJsonObject { put("action", "*"); put("resource", "*"); put("effect", "allow") }) }
                }).jsonObject["data"]!!.jsonObject
                val id = created.getValue("id").jsonPrimitive.content
                sessionId = id
                api.promptAsync(conn, id, MessageIdGenerator.next(), listOf(PromptPart("text", text =
                    "Call the attached Android MCP tool whose name ends with oc_remote_status exactly once. Read its nonce and reply with that nonce. Do not call other tools or guess the nonce.")),
                    model = model, directory = directory())
                withTimeout(120_000) {
                    while (true) {
                        val history = api.listMessages(conn, id, limit = 20, directory = directory())
                        history.map { it.info }.filterIsInstance<Message.Assistant>().firstOrNull { it.error != null }?.let {
                            throw AssertionError("Fixture model returned assistant error: ${it.error?.name}")
                        }
                        val called = history.flatMap { it.parts }.filterIsInstance<Part.Tool>().any {
                            val state = it.state as? ToolState.Completed
                            // V2 code mode records the outer execute tool, not a separate MCP part.
                            val statusCall = it.tool.endsWith("oc_remote_status") ||
                                (it.tool == "execute" && state?.input?.values?.any { input -> "oc_remote_status" in input.toString() } == true)
                            statusCall && state?.output?.contains(nonce) == true
                        }
                        val answered = history.any { row -> (row.info as? Message.Assistant)?.time?.completed != null &&
                            row.parts.filterIsInstance<Part.Text>().any { nonce in it.text } }
                        if (called && answered) break
                        val completed = history.any { row -> (row.info as? Message.Assistant)?.time?.completed != null }
                        if (completed) {
                            val tools = history.flatMap { it.parts }.filterIsInstance<Part.Tool>()
                            println("OCREMOTE_FIXTURE mcpTools=" + tools.joinToString { "${it.tool}:${it.state.javaClass.simpleName}" } +
                                " toolNonce=$called replyNonce=$answered")
                            if (api.listSessionStatuses(conn, directory())[id] !is SessionStatus.Busy) {
                                assertTrue("MCP call output must contain the Android nonce", called)
                                assertTrue("Assistant must return the Android nonce", answered)
                            }
                        }
                        delay(500)
                    }
                }
                println("OCREMOTE_FIXTURE agentToAndroidMcp=true toolOutputVerified=true")
            } finally {
                sessionId?.let { api.abortSession(conn, it, directory()); api.deleteSession(conn, it) }
                serving.cancelAndJoin()
                bridge.close()
            }
        }
    }

    @Test fun transientGenerationUsesModelAndLeavesSessionHistoryUnchanged() = runBlocking {
        runFixture { api, _, _, _, conn, model ->
            assumeTrue("Transient generation requires V2", api.serverProtocol(conn) == ServerProtocol.V2)
            val marker = "TRANSIENT_${UUID.randomUUID().toString().take(8)}"
            val text = withTimeout(120_000) { api.generateText(conn, GenerateTextRequest(
                "Reply with exactly $marker. No explanation.", GenerationModelRef(model.modelId, model.providerId))) }
            assertTrue("Stateless generation returned the requested marker", marker in text)
            val session = api.createSession(conn, "Disposable Android transient context", directory = directory())
            try {
                val secret = "CONTEXT_${UUID.randomUUID().toString().take(8)}"
                val messageId = MessageIdGenerator.next()
                api.promptAsync(conn, session.id, messageId,
                    listOf(PromptPart("text", text = "Remember this fixture value: $secret. Reply with exactly OK. Do not use tools.")),
                    model = model, directory = directory())
                val before = withTimeout(120_000) {
                    var history = api.listMessages(conn, session.id, limit = 20, directory = directory())
                    while (history.none { (it.info as? Message.Assistant)?.let { info -> info.parentId == messageId && info.time.completed != null } == true }) {
                        delay(500)
                        history = api.listMessages(conn, session.id, limit = 20, directory = directory())
                    }
                    assertTrue(history.map { it.info }.filterIsInstance<Message.Assistant>().none { it.error != null })
                    history
                }
                val generated = withTimeout(120_000) {
                    api.generateSessionText(conn, session.id, "Return only the fixture value from the conversation, no explanation.")
                }
                assertTrue("Context generation must use the prior conversation", secret in generated)
                assertEquals("Transient generation must not append or change messages", before,
                    api.listMessages(conn, session.id, limit = 20, directory = directory()))
                println("OCREMOTE_FIXTURE statelessText=true sessionContext=true historyUnchanged=true")
            } finally {
                api.abortSession(conn, session.id, directory())
                api.deleteSession(conn, session.id)
            }
        }
    }

    @Test fun advertisedFreeDecisionModelReturnsTypedProbability() = runBlocking {
        runFixture { api, _, _, _, conn, _ ->
            assumeTrue("Decision generation requires V2", api.serverProtocol(conn) == ServerProtocol.V2)
            val decision = api.typedModels(conn, setOf(RequestedModelType.DECISION)).firstOrNull {
                it.enabled && it.providerId == "opencode" && it.id == "jev-1.13-free" &&
                    it.cost.isNotEmpty() && it.cost.all { tier -> tier.input == 0.0 && tier.output == 0.0 }
            }
            assumeTrue("Explicit free decision fixture unavailable", decision != null)
            val result = withTimeout(120_000) { api.generateDecisions(conn, GenerateDecisionsRequest(
                GenerationModelRef(decision!!.id, decision.providerId),
                listOf(DecisionInput.Text("The color is blue.")),
                listOf(DecisionQuestion.Predicate("blue", "Is the stated color blue?")))) }
            val answer = result.answers.single()
            assertTrue("Expected a probability answer, got ${answer.javaClass.simpleName}", answer is DecisionAnswer.Predicate)
            answer as DecisionAnswer.Predicate
            assertEquals("blue", answer.name)
            assertTrue(answer.probability in 0.0..1.0)
            println("OCREMOTE_FIXTURE decisionPredicate=true probabilityValid=true")
        }
    }
}
