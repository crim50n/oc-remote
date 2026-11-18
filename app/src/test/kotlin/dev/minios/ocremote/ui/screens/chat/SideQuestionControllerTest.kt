package dev.minios.ocremote.ui.screens.chat

import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import dev.minios.ocremote.data.api.FixtureEngine
import dev.minios.ocremote.data.api.FixtureResponse
import dev.minios.ocremote.data.api.GenerationExport
import dev.minios.ocremote.data.api.GenerationFiles
import dev.minios.ocremote.data.api.MessageImageCache
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocolRegistry
import dev.minios.ocremote.data.api.fixtureClient
import dev.minios.ocremote.data.api.jsonBody
import dev.minios.ocremote.data.api.writeGenerationExport
import dev.minios.ocremote.data.repository.SettingsRepository
import io.ktor.client.request.HttpRequestData
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File

class SideQuestionControllerTest {
    @get:Rule val temporary = TemporaryFolder()
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }
    private val conn = ServerConnection("https://side-question.example", null)
    private val initial = SideQuestionTarget("server-a", "session-a", 1, 4, "/work/a", "workspace-a",
        "confirmed-provider", "confirmed-model", "fast", "review")

    private suspend fun fixture(
        handler: suspend (HttpRequestData) -> FixtureResponse,
        block: suspend CoroutineScope.(OpenCodeApi, GenerationFiles, FixtureEngine) -> Unit,
    ) = coroutineScope {
        ServerProtocolRegistry.clear()
        val context = object : ContextWrapper(null) { override fun getCacheDir(): File = temporary.root }
        val store = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
                transform(data.value).also { data.value = it }
        }
        val engine = FixtureEngine { request ->
            if (request.url.encodedPath == "/api/info") FixtureResponse("""{"version":"2.2.5"}""")
            else handler(request)
        }
        try {
            fixtureClient(engine, json).use { client ->
                block(OpenCodeApi(client, json, SettingsRepository(store, json, context), MessageImageCache(context)),
                    GenerationFiles(context), engine)
            }
        } finally { ServerProtocolRegistry.clear() }
    }

    private suspend fun SideQuestionController.idle() = withTimeout(5000) { state.first { !it.busy } }

    @Test fun localCommandRecognizesEmptyAndWhitespaceButNotSimilarNormalPrompts() {
        assertEquals("", sideQuestionCommand("/btw"))
        assertEquals("Why?", sideQuestionCommand("  /BTW\tWhy?\n"))
        assertEquals("a\nb", sideQuestionCommand("/btw\na\nb"))
        listOf("/btwhatever", "/btw-more question", "Explain /btw", "!/btw question").forEach {
            assertNull(sideQuestionCommand(it))
        }
    }

    @Test fun completedAnswerKeepsQuestionAndConfirmedSnapshotAcrossEditCloseAndReopen() = runBlocking {
        var now = 0L
        fixture({ request ->
            assertEquals("/api/session/session-a/generate", request.url.encodedPath)
            assertNull(request.headers["x-opencode-directory"])
            val body = request.jsonBody(json)
            assertEquals(setOf("prompt"), body.keys)
            assertEquals("$SIDE_QUESTION_INSTRUCTIONS\n\nWhy did that fail?", body["prompt"]!!.jsonPrimitive.content)
            now = 2_500_000_000L
            FixtureResponse("""{"data":{"text":"## Answer\nUse `retry`."}}""")
        }) { api, files, engine ->
            var target = initial
            val controller = SideQuestionController(this, api, conn, files, { true }, { target.configurationRevision },
                initial.serverId, initial.sessionId, { target }, { now })
            assertTrue(controller.open("Why did that fail?"))
            assertEquals(0, engine.requests.size) // Question-first; opening never makes a model call.
            controller.ask()
            val completed = controller.idle()
            assertEquals("## Answer\nUse `retry`.", completed.text)
            assertEquals("Why did that fail?", completed.contextResult!!.request.question)
            assertEquals(initial, completed.contextResult.request.identity)
            assertEquals(2500L, completed.contextResult.durationMillis)
            controller.setQuestion("Another question")
            target = target.copy(modelId = "new-session-model", variant = null, agent = null)
            controller.contextChanged()
            controller.close()
            controller.open()
            assertEquals("Another question", controller.state.value.prompt)
            assertEquals(completed.text, controller.state.value.text)
            assertEquals(initial, controller.state.value.contextResult!!.request.identity)
            assertEquals(target, controller.target.value)
            assertEquals(1, engine.requests.count { it.url.encodedPath.endsWith("/generate") })
            controller.close()
        }
    }

    @Test fun failedRetryRetainsPreviousAnswerAndDraftThenExplicitRetryReplacesThemTogether() = runBlocking {
        var posts = 0
        fixture({
            posts++
            if (posts == 2) FixtureResponse("""{"kind":"ServiceUnavailableError","message":"SECRET provider diagnostic"}""", 503)
            else FixtureResponse("""{"data":{"text":"answer$posts"}}""")
        }) { api, files, _ ->
            val controller = SideQuestionController(this, api, conn, files, { true }, { 1 },
                initial.serverId, initial.sessionId, { initial })
            controller.open("first"); controller.ask(); controller.idle()
            controller.setQuestion("second"); controller.ask()
            val failed = controller.idle()
            assertTrue(failed.error)
            assertTrue(failed.contextRequestFailed)
            assertEquals("second", failed.prompt)
            assertEquals("answer1", failed.text)
            assertEquals("first", failed.contextResult!!.request.question)
            assertFalse(failed.toString().contains("SECRET"))
            controller.close(); controller.open()
            assertEquals(2, posts)
            controller.ask()
            val retried = controller.idle()
            assertFalse(retried.error)
            assertFalse(retried.contextRequestFailed)
            assertEquals("answer3", retried.text)
            assertEquals("second", retried.contextResult!!.request.question)
            controller.setQuestion("third draft")
            assertNull(controller.state.value.contextRequest)
            assertFalse(controller.state.value.error)
            assertEquals("second", controller.state.value.contextResult!!.request.question)
            controller.close()
        }
    }

    @Test fun closeAbandonsLateAnswerAndReconnectNeverResubmitsOrOverwritesQuestion() = runBlocking {
        val started = Channel<Unit>(Channel.UNLIMITED)
        val release = Channel<Unit>(Channel.UNLIMITED)
        var posts = 0
        fixture({
            posts++
            withContext(NonCancellable) { started.send(Unit); release.receive() }
            FixtureResponse("""{"data":{"text":"completed"}}""")
        }) { api, files, _ ->
            var connected = true
            val controller = SideQuestionController(this, api, conn, files, { connected }, { 1 },
                initial.serverId, initial.sessionId, { initial })
            controller.open("keep this"); controller.ask(); started.receive()
            assertTrue(controller.state.value.busy)
            assertFalse(controller.open("do not replace a pending question"))
            controller.close(); release.send(Unit); yield()
            controller.open()
            assertFalse(controller.state.value.busy)
            assertNull(controller.state.value.text)
            assertEquals("keep this", controller.state.value.prompt)
            connected = false; controller.connectionChanged(false)
            connected = true; controller.connectionChanged(true); yield()
            assertEquals(1, posts)
            controller.ask(); started.receive(); release.send(Unit)
            assertEquals("completed", controller.idle().text)
            controller.close()
        }
    }

    @Test fun configurationAndLocationABARejectHeldResponsesEvenBeforeCollectorsObserveChange() = runBlocking {
        val started = Channel<Unit>(Channel.UNLIMITED)
        val release = Channel<Unit>(Channel.UNLIMITED)
        fixture({
            withContext(NonCancellable) { started.send(Unit); release.receive() }
            FixtureResponse("""{"data":{"text":"must not publish"}}""")
        }) { api, files, _ ->
            var target = initial
            val controller = SideQuestionController(this, api, conn, files, { true }, { target.configurationRevision },
                initial.serverId, initial.sessionId, { target })
            controller.open("keep"); controller.ask(); started.receive()
            // Connection A→B→A has the same URL/credentials but a newer monotonic revision.
            target = target.copy(configurationRevision = target.configurationRevision + 2)
            release.send(Unit)
            assertNull(controller.idle().text)
            controller.ask(); started.receive()
            // Location A→B→A has the same directory/workspace but a newer reducer revision.
            target = target.copy(locationRevision = target.locationRevision + 2)
            release.send(Unit)
            assertNull(controller.idle().text)
            controller.ask(); started.receive()
            // Native provider/config invalidations have their own epoch, separate from connection edits.
            target = target.copy(catalogRevision = target.catalogRevision + 2)
            release.send(Unit)
            assertNull(controller.idle().text)
            controller.ask(); started.receive()
            target = target.copy(modelId = "another-confirmed-model", variant = null, agent = "build")
            release.send(Unit)
            assertNull(controller.idle().text)
            assertEquals("keep", controller.state.value.prompt)
            controller.close()
        }
    }

    @Test fun absentOrWrongSessionOrServerCannotSubmitAndCannotReceiveAnOldAnswer() = runBlocking {
        val started = Channel<Unit>(Channel.UNLIMITED)
        val release = Channel<Unit>(Channel.UNLIMITED)
        fixture({
            withContext(NonCancellable) { started.send(Unit); release.receive() }
            FixtureResponse("""{"data":{"text":"old context"}}""")
        }) { api, files, engine ->
            var target: SideQuestionTarget? = initial
            val controller = SideQuestionController(this, api, conn, files, { true }, { 1 },
                initial.serverId, initial.sessionId, { target })
            for (invalid in listOf(null, initial.copy(sessionId = "session-b"), initial.copy(serverId = "server-b"))) {
                target = initial
                controller.open("question"); controller.ask(); started.receive()
                target = invalid // Publication must check synchronously, without waiting for a flow collector.
                release.send(Unit)
                assertNull(controller.idle().text)
                controller.contextChanged()
                controller.ask()
                assertNull(controller.target.value)
            }
            assertEquals(3, engine.requests.count { it.url.encodedPath.endsWith("/generate") })
            controller.close()
        }
    }

    @Test fun copyLimitLeavesClipboardUntouchedAndExportRecoversFullAnswerAfterContextChange() = runBlocking {
        val answer = "Ж".repeat(40_000) + "🙂".repeat(12_000)
        fixture({
            FixtureResponse(buildJsonObject { putJsonObject("data") { put("text", answer) } }.toString())
        }) { api, files, _ ->
            var target = initial
            val controller = SideQuestionController(this, api, conn, files, { true }, { target.configurationRevision },
                initial.serverId, initial.sessionId, { target })
            controller.open("question"); controller.ask(); controller.idle()
            target = target.copy(directory = "/work/b", locationRevision = 5)
            controller.contextChanged()
            var clipboard = "untouched"
            controller.generation.copyText { clipboard = it }
            assertEquals("untouched", clipboard)
            assertTrue(controller.state.value.copyTooLarge)
            val snapshot = controller.generation.prepareTextExport() as GenerationExport.Text
            controller.close() // The externally held immutable snapshot still contains the entire answer.
            val output = ByteArrayOutputStream()
            writeGenerationExport(snapshot, { output })
            assertArrayEquals(answer.toByteArray(Charsets.UTF_8), output.toByteArray())
            snapshot.close()
        }
    }

    @Test fun blankAndOversizedQuestionsNeverGenerateAndInstructionBudgetIsIncluded() = runBlocking {
        fixture({ error("No generation expected") }) { api, files, engine ->
            val controller = SideQuestionController(this, api, conn, files, { true }, { 1 },
                initial.serverId, initial.sessionId, { initial })
            controller.open("  "); controller.ask()
            assertFalse(controller.open("q".repeat(SIDE_QUESTION_LIMIT + 1)))
            assertEquals("  ", controller.state.value.prompt)
            assertTrue(engine.requests.isEmpty())
            controller.close()
        }
    }

    @Test fun navigationRecreatesControllerWithoutLosingResultsOrCrossingServersWithClonedSessionIds() = runBlocking {
        var posts = 0
        fixture({
            posts++
            FixtureResponse("""{"data":{"text":"answer$posts"}}""")
        }) { api, files, _ ->
            val drafts = SideQuestionDraftStore()
            fun make(target: SideQuestionTarget) = SideQuestionController(this, api, conn, files, { true },
                { target.configurationRevision }, target.serverId, target.sessionId, { target }, drafts = drafts)
            val a = make(initial)
            a.open("question on A"); a.ask(); a.idle(); a.setQuestion("unsent draft on A")
            a.retainForNavigation()
            val otherServer = initial.copy(serverId = "server-b") // Imported databases may reuse session IDs.
            val b = make(otherServer)
            assertEquals("", b.state.value.prompt)
            assertNull(b.state.value.text)
            b.open("question on B"); b.ask(); b.idle(); b.retainForNavigation()
            val restored = make(initial.copy(configurationRevision = 3))
            assertFalse(restored.state.value.visible)
            assertFalse(restored.state.value.busy)
            assertEquals("unsent draft on A", restored.state.value.prompt)
            assertEquals("answer1", restored.state.value.text)
            assertEquals(initial, restored.state.value.contextResult!!.request.identity)
            restored.open()
            assertEquals(2, posts) // Reopen/recreation is never a resubmission.
            assertEquals("answer2", make(otherServer).state.value.text)
            restored.close()
        }
    }

    @Test fun clipboardFailureDoesNotTurnSuccessfulAnswerIntoFailedModelRequest() = runBlocking {
        var posts = 0
        fixture({
            posts++
            FixtureResponse("""{"data":{"text":"kept answer"}}""")
        }) { api, files, _ ->
            val controller = SideQuestionController(this, api, conn, files, { true }, { 1 },
                initial.serverId, initial.sessionId, { initial })
            controller.open("question"); controller.ask(); controller.idle()
            controller.generation.copyText { error("clipboard unavailable") }
            assertTrue(controller.state.value.error)
            assertFalse(controller.state.value.contextRequestFailed)
            assertEquals("kept answer", controller.state.value.text)
            assertEquals("question", controller.state.value.contextResult!!.request.question)
            assertEquals(1, posts)
            controller.close()
        }
    }

    @Test fun navigationDuringPendingCallRestoresRetryableQuestionAndRejectsAbandonedCompletion() = runBlocking {
        val started = Channel<Unit>(Channel.UNLIMITED)
        val release = Channel<Unit>(Channel.UNLIMITED)
        var posts = 0
        fixture({
            posts++
            withContext(NonCancellable) { started.send(Unit); release.receive() }
            FixtureResponse("""{"data":{"text":"late"}}""")
        }) { api, files, _ ->
            val drafts = SideQuestionDraftStore()
            fun make() = SideQuestionController(this, api, conn, files, { true }, { 1 },
                initial.serverId, initial.sessionId, { initial }, drafts = drafts)
            val previous = make()
            previous.open("retry after switching"); previous.ask(); started.receive()
            previous.retainForNavigation()
            val restored = make()
            restored.open()
            release.send(Unit); yield()
            assertEquals("retry after switching", restored.state.value.prompt)
            assertEquals("retry after switching", restored.state.value.contextRequest!!.question)
            assertFalse(restored.state.value.busy)
            assertNull(restored.state.value.text)
            assertNull(previous.state.value.text)
            assertEquals(1, posts)
            restored.close()
        }
    }
}
