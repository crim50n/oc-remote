package dev.minios.ocremote.chat

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.printToString
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.chat.NativeChatLoopbackServer.Companion.ANSWER_ID
import dev.minios.ocremote.chat.NativeChatLoopbackServer.Companion.CACHED_MESSAGE
import dev.minios.ocremote.chat.NativeChatLoopbackServer.Companion.CACHED_TEXT
import dev.minios.ocremote.chat.NativeChatLoopbackServer.Companion.RECONNECTED_TITLE
import dev.minios.ocremote.chat.NativeChatLoopbackServer.Companion.RECOVERED_TEXT
import dev.minios.ocremote.chat.NativeChatLoopbackServer.Companion.SESSION_ID
import dev.minios.ocremote.chat.NativeChatLoopbackServer.Companion.SESSION_JSON
import dev.minios.ocremote.chat.NativeChatLoopbackServer.Companion.SESSION_PATH
import dev.minios.ocremote.chat.NativeChatLoopbackServer.Companion.STREAMED_TEXT
import dev.minios.ocremote.chat.NativeChatLoopbackServer.Companion.TITLE
import dev.minios.ocremote.data.api.MessageImageCache
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ScopedSseEvent
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.SseClient
import dev.minios.ocremote.data.api.V2Protocol
import dev.minios.ocremote.data.repository.Draft
import dev.minios.ocremote.data.repository.DraftRepository
import dev.minios.ocremote.data.repository.PendingPromptRepository
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.data.repository.ServerEventStore
import dev.minios.ocremote.data.repository.SessionWorkspaceRepository
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.data.repository.V2InboxState
import dev.minios.ocremote.di.NetworkModule
import dev.minios.ocremote.domain.model.Part
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.domain.model.SessionStatus
import dev.minios.ocremote.domain.model.SseEvent
import dev.minios.ocremote.ui.screens.chat.ChatScreen
import dev.minios.ocremote.ui.screens.chat.ChatUiState
import dev.minios.ocremote.ui.screens.chat.ChatViewModel
import dev.minios.ocremote.ui.screens.chat.ServerTerminalRegistry
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import io.ktor.client.request.HttpRequestPipeline
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Native ChatScreen -> real ChatViewModel -> production REST/SSE/OkHttp -> loopback V2 peer.
 * The small collector below replaces connection-service orchestration, not the API or reducer.
 * Loss is a real close of the established SSE TCP socket, with REST deliberately still online.
 * This does not claim coverage of service backoff, Android connectivity loss or process death.
 */
@RunWith(AndroidJUnit4::class)
class NativeChatPathRegressionTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun preferenceTogglesKeepRealChatDraftAndCoreMenuAcrossLightDarkAndAmoled() {
        val fixture = Fixture()
        val visible = mutableStateOf(true)
        val theme = mutableStateOf("light")
        try {
            fixture.start()
            fixture.confirmProtocol()
            compose.setContent {
                OpenCodeTheme(darkTheme = theme.value != "light", dynamicColor = false,
                    amoledDark = theme.value == "amoled") {
                    if (visible.value) ChatScreen(onNavigateBack = {}, isServerConnected = false, viewModel = fixture.vm)
                }
            }
            fixture.awaitState { it.sessionLoaded && !it.isLoading }
            composer().performTextReplacement("Draft retained through preference changes")
            fixture.awaitDraft("Draft retained through preference changes")
            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            for (enabled in listOf(false, true, false)) {
                fixture.additionalFeatures(enabled)
                compose.waitUntil(TIMEOUT_MS) { fixture.vm.additionalApiFeatures.value == enabled }
                compose.onNodeWithContentDescription(label(R.string.more_options)).performClick()
                // This peer explicitly advertises persistentPty=false; terminal workspace coverage
                // with that independent capability enabled lives in PersistentTerminalWorkspaceTest.
                listOf(R.string.side_question_title, R.string.tool_terminal,
                    R.string.extensions_title, R.string.menu_copy_session_id).forEach {
                    compose.onNodeWithText(label(it)).assertExists()
                }
                if (enabled) compose.onNodeWithText(label(R.string.gui_prototype_title)).assertExists()
                else listOf(R.string.gui_prototype_title, R.string.session_details_title,
                    R.string.session_jobs_title, R.string.session_menu_capabilities).forEach {
                    compose.onNodeWithText(label(it)).assertDoesNotExist()
                }
                // Use a real local menu action; synthetic Back may be consumed by the composer's
                // input connection before reaching the popup while the IME is being dismissed.
                compose.onNodeWithText(label(R.string.menu_compress_images)).performScrollTo().performClick()
                // AppDropdownMenu retains its separate root until the exit animation completes.
                compose.waitUntil(TIMEOUT_MS) { compose.onAllNodes(isRoot()).fetchSemanticsNodes().size == 1 }
                composer().assertTextEquals("Draft retained through preference changes")
            }
            for (name in listOf("light", "dark", "amoled")) {
                compose.runOnIdle { theme.value = name }
                compose.onNodeWithText(TITLE).assertIsDisplayed()
                composer().assertTextEquals("Draft retained through preference changes")
                val image = compose.onRoot().captureToImage().asAndroidBitmap()
                val directory = File(compose.activity.getExternalFilesDir(null), "additional-api-validation")
                    .apply { check(mkdirs() || isDirectory) }
                File(directory, "chat-screen-$name.png").outputStream().use {
                    check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
            }
            assertEquals("Only explicit fixture protocol confirmation may use HTTP", 1, fixture.peer.requests.size)
            assertEquals("/api/info", fixture.peer.requests.single().uri.path)
        } finally {
            try {
                compose.runOnIdle { visible.value = false }
                compose.waitForIdle()
            } finally { fixture.close() }
        }
    }

    @Test
    fun cachedChatSendsThroughApiStreamsStopsAndRecoversHistoryAndDraftAfterSseLoss() {
        val fixture = Fixture()
        val visible = mutableStateOf(true)
        try {
            fixture.start()
            compose.activityRule.scenario.onActivity { activity ->
                // Match MainActivity.onCreate + its manifest. A bare ComponentActivity defaults
                // to IME adjustPan: focusing the composer shifts the ENTIRE root above the screen,
                // including short history that cannot be repaired by LazyColumn bottom-follow.
                activity.enableEdgeToEdge()
                activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            }
            compose.setContent {
                val connected by fixture.connections.connectedServerIdsFor(fixture.conn).collectAsState()
                val connecting by fixture.connections.connectingServerIds.collectAsState()
                MaterialTheme {
                    if (visible.value) {
                        ChatScreen(
                            onNavigateBack = {},
                            isServerConnected = fixture.server.id in connected,
                            isServerConnecting = fixture.server.id in connecting,
                            onConnectServer = fixture::connectSse,
                            viewModel = fixture.vm,
                        )
                    }
                }
            }

            // Opening an already loaded cached session must render without network availability.
            fixture.awaitState { it.sessionLoaded && !it.isLoading }
            compose.onNodeWithText(TITLE).assertIsDisplayed()
            compose.onNodeWithText(CACHED_TEXT).assertIsDisplayed()
            composer().assertTextEquals(SAVED_DRAFT)
            compose.onNodeWithText(label(R.string.chat_server_disconnected)).assertIsDisplayed()
            assertTrue("Offline cached opening must not start HTTP", fixture.peer.requests.isEmpty())

            // Use the screen's real Connect callback; onOpen publishes connection state only after HTTP opens.
            compose.onNodeWithText(label(R.string.connect)).performClick()
            fixture.awaitReady()
            compose.onNodeWithText(label(R.string.chat_server_disconnected)).assertDoesNotExist()
            assertEquals(1, fixture.peer.streamOpens.get())
            assertTrue(fixture.historyReads() > 0)
            assertEquals("fixture", fixture.vm.uiState.value.selectedProviderId)
            assertEquals("controlled", fixture.vm.uiState.value.selectedModelId)

            composer().performTextReplacement(PROMPT)
            compose.onNodeWithContentDescription(label(R.string.chat_send)).performClick()
            fixture.awaitAdmission()
            val sent = fixture.peer.requests.single { it.method == "POST" && it.uri.path == "$SESSION_PATH/prompt" }
            val payload = fixture.json.parseToJsonElement(sent.body).jsonObject
            val messageId = payload.getValue("id").jsonPrimitive.content
            assertEquals(PROMPT, payload.getValue("text").jsonPrimitive.content)
            assertEquals("steer", payload.getValue("delivery").jsonPrimitive.content)
            assertTrue(payload.getValue("resume").jsonPrimitive.boolean)
            assertFalse("Admission is not yet authoritative transcript delivery",
                fixture.reducer.messages.value[SESSION_ID].orEmpty().any { it.id == messageId })
            assertTrue("Admission must pass through the production SSE parser",
                fixture.received.value.any { (it.event as? SseEvent.PromptEnqueued)?.messageId == messageId })
            composer().assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))

            fixture.peer.startAnswer()
            fixture.awaitState { state ->
                !state.isSending && state.sessionStatus is SessionStatus.Busy && state.hasText(ANSWER_ID, STREAMED_TEXT)
            }
            awaitDisplayedText(STREAMED_TEXT)
            compose.onNodeWithText(TITLE).assertIsDisplayed()
            compose.runOnIdle {
                assertTrue("Streaming text must be visible with the actual IME still open",
                    ViewCompat.getRootWindowInsets(compose.activity.window.decorView)
                        ?.isVisible(WindowInsetsCompat.Type.ime()) == true)
            }
            assertTrue(fixture.received.value.any { (it.event as? SseEvent.NextTextDelta)?.delta == STREAMED_TEXT })
            assertTrue("REST cannot supply the displayed streaming answer",
                fixture.peer.historyResponses.none { it.contains(STREAMED_TEXT) })
            assertTrue("Actual history must reconcile the admitted user prompt",
                fixture.reducer.messages.value[SESSION_ID].orEmpty().any { it.id == messageId })

            // This click must reach the V2 interrupt endpoint through ChatViewModel.abortSession().
            compose.onNodeWithContentDescription(label(R.string.chat_stop)).performClick()
            fixture.awaitInterrupted()
            assertEquals(1, fixture.peer.requests.count { it.method == "POST" && it.uri.path == "$SESSION_PATH/interrupt" })
            compose.onNodeWithContentDescription(label(R.string.chat_stop)).assertDoesNotExist()
            compose.onNodeWithText(STREAMED_TEXT).assertIsDisplayed()

            composer().performTextReplacement(RECONNECT_DRAFT)
            fixture.awaitDraft(RECONNECT_DRAFT)
            val historyBeforeLoss = fixture.historyReads()
            fixture.peer.dropSse() // Real transport loss; do not synthesize a repository transition here.
            fixture.awaitTransportClosed()
            compose.onNodeWithText(label(R.string.chat_server_disconnected)).assertIsDisplayed()
            compose.onNodeWithText(STREAMED_TEXT).assertIsDisplayed()
            composer().assertTextEquals(RECONNECT_DRAFT)

            // Editing is local while offline. Even clicking Send must not post/resend the draft.
            composer().performTextReplacement(OFFLINE_DRAFT)
            fixture.awaitDraft(OFFLINE_DRAFT)
            compose.onNodeWithContentDescription(label(R.string.chat_send)).performClick()
            compose.runOnIdle {
                assertEquals(OFFLINE_DRAFT, fixture.vm.draftText.value)
                assertEquals(1, fixture.promptWrites())
            }
            fixture.peer.addHistoryWhileDisconnected()
            compose.onNodeWithText(label(R.string.connect)).performClick()
            fixture.awaitReady { state ->
                state.messages.any { message -> message.parts.any { it is Part.Text && it.text == RECOVERED_TEXT } }
            }
            assertEquals(2, fixture.peer.streamOpens.get())
            assertTrue("Reconnect must actually refresh REST history", fixture.historyReads() > historyBeforeLoss)
            compose.onNodeWithText(label(R.string.chat_server_disconnected)).assertDoesNotExist()
            compose.onNodeWithText(RECOVERED_TEXT).assertIsDisplayed()
            composer().assertTextEquals(OFFLINE_DRAFT)
            assertEquals("Reconnect must not automatically resend any prompt", 1, fixture.promptWrites())
            fixture.peer.renameOverReconnectedSse()
            fixture.awaitEvent { (it as? SseEvent.SessionRenamed)?.title == RECONNECTED_TITLE }
            fixture.awaitState { it.sessionTitle == RECONNECTED_TITLE }
            compose.onNodeWithText(RECONNECTED_TITLE).assertIsDisplayed()
            assertTrue("The second stream must deliver parsed events, not merely HTTP headers",
                fixture.received.value.any { (it.event as? SseEvent.SessionRenamed)?.title == RECONNECTED_TITLE })
            fixture.assertHealthy()
        } finally {
            try {
                compose.runOnIdle { visible.value = false }
                compose.waitForIdle() // Dispose the real screen before clearing its VM/storage.
            } finally {
                fixture.close()
            }
        }
    }

    private fun composer() = compose.onNode(hasSetTextAction())
    private fun label(id: Int) = compose.activity.getString(id)

    private fun awaitDisplayedText(text: String) {
        try {
            // A VM emission precedes Compose's lazy-list measure/placement and bottom-follow.
            // Do not scroll here: a missing automatic follow must still fail this regression.
            compose.waitUntil(TIMEOUT_MS) { compose.onNodeWithText(text).isDisplayed() }
        } catch (error: Throwable) {
            throw AssertionError("Text did not become visible without test-driven scrolling: $text\n" +
                compose.onRoot(useUnmergedTree = true).printToString(), error)
        }
        compose.onNodeWithText(text).assertIsDisplayed()
    }

    private class Fixture {
        private val context = IsolatedContext(InstrumentationRegistry.getInstrumentation().targetContext)
        val json = NetworkModule.provideJson()
        val peer = NativeChatLoopbackServer(json)
        val server = ServerConfig("native-chat-${UUID.randomUUID()}", peer.url, name = "Native loopback")
        val conn = ServerConnection.from(server.url, server.username, server.password)
        val connections = ServerConnectionStateRepository()
        val received = MutableStateFlow<List<ScopedSseEvent>>(emptyList())
        private val failures = CopyOnWriteArrayList<Throwable>()
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate +
            CoroutineExceptionHandler { _, error -> failures += error })
        private val events = ServerEventStore(scope)
        val reducer = events.forServer(server.id)
        private val settings = SettingsRepository(MemoryPreferences(), json, context)
        private val drafts = DraftRepository(context)
        private val client = NetworkModule.provideHttpClient(json).also { http ->
            http.requestPipeline.intercept(HttpRequestPipeline.Before) {
                if (this.context.url.host != "127.0.0.1" || this.context.url.port != peer.port) {
                    val error = IOException("Native chat fixture attempted a non-fixture destination")
                    failures += error
                    throw error
                }
            }
        }
        private val api = OpenCodeApi(client, json, settings, MessageImageCache(context))
        private val sse = SseClient(client, json)
        private val models = ViewModelStore()
        private var streamJob: Job? = null
        private val firstTransportClosed = CompletableDeferred<Unit>()
        lateinit var vm: ChatViewModel

        fun start() = runBlocking {
            settings.setReadingAutoHide(false)
            settings.setReadingHideStatus(false)
            val key = "${server.id}:$SESSION_ID"
            drafts.saveDraft(key, Draft(text = SAVED_DRAFT))
            connections.updateConfigurations(listOf(server))
            events.setSessions(server.id, listOf(V2Protocol.session(json, json.parseToJsonElement(SESSION_JSON).jsonObject)))
            reducer.mergeMessages(SESSION_ID, listOf(requireNotNull(
                V2Protocol.message(json, json.parseToJsonElement(CACHED_MESSAGE).jsonObject, SESSION_ID),
            )), serverId = server.id)
            withContext(Dispatchers.Main.immediate) {
                vm = ChatViewModel(
                    appContext = context,
                    savedStateHandle = SavedStateHandle(mapOf(
                        "serverId" to server.id, "serverUrl" to server.url, "serverName" to server.displayName,
                        "sessionId" to SESSION_ID,
                    )),
                    eventStores = events,
                    api = api,
                    draftRepository = drafts,
                    settingsRepository = settings,
                    pendingPromptRepository = PendingPromptRepository(context, json),
                    connectionStateRepository = connections,
                    sessionWorkspace = SessionWorkspaceRepository(context, json),
                    json = json,
                    globalTransfers = dev.minios.ocremote.files.fixtureFileTransfers(context, api, connections, scope),
                )
                models.put("native-chat", vm)
            }
        }

        fun confirmProtocol() = runBlocking { withTimeout(TIMEOUT_MS) { api.serverProtocol(conn) } }
        fun additionalFeatures(value: Boolean) = runBlocking { settings.setAdditionalApiFeatures(value) }

        /** Test-owned service bridge: only actual SSE open/end controls the repository state. */
        fun connectSse() {
            check(streamJob?.isActive != true)
            val dropsBeforeOpen = peer.streamDrops.get()
            connections.updateConnectingServerIds(setOf(server.id))
            streamJob = scope.launch {
                try {
                    sse.connectToGlobalEvents(conn, onOpen = {
                        connections.updateConnectingServerIds(emptySet())
                        connections.updateConnectedServerIds(setOf(server.id))
                    }).collect { scoped ->
                        events.processEvent(scoped.event, server.id, scoped.directory, scoped.workspaceId)
                        received.value = received.value + scoped
                    }
                    check(peer.streamDrops.get() > dropsBeforeOpen) { "SSE ended before the controlled network close" }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    // A gracefully closed fixture stream normally returns EOF. A TCP close may
                    // instead surface IOException; either is transport termination, not app state.
                    if (error !is IOException || peer.streamDrops.get() <= dropsBeforeOpen) failures += error
                } finally {
                    connections.updateConnectingServerIds(emptySet())
                    connections.updateConnectedServerIds(emptySet())
                    firstTransportClosed.complete(Unit)
                }
            }
        }

        fun awaitState(predicate: (ChatUiState) -> Boolean): ChatUiState = runBlocking {
            withTimeout(TIMEOUT_MS) { vm.uiState.first { predicate(it) } }.also { assertHealthy() }
        }

        fun awaitEvent(predicate: (SseEvent) -> Boolean) = runBlocking {
            withTimeout(TIMEOUT_MS) { received.first { events -> events.any { predicate(it.event) } } }
            assertHealthy()
        }

        fun awaitReady(extra: (ChatUiState) -> Boolean = { true }) = awaitState {
            it.sessionLoaded && !it.isLoading && it.error == null && it.hasServerModelCatalog &&
                vm.historyLoaded.value && vm.getSessionDirectory() != null && extra(it)
        }

        fun awaitAdmission() {
            awaitEvent { it is SseEvent.PromptEnqueued }
            runBlocking {
                withTimeout(TIMEOUT_MS) {
                    reducer.v2Inbox.first { inbox -> inbox.values.any { it.state == V2InboxState.QUEUED } }
                }
            }
            assertHealthy()
        }

        fun awaitInterrupted() {
            awaitEvent { (it as? SseEvent.SessionIdle)?.sessionId == SESSION_ID }
            runBlocking {
                withTimeout(TIMEOUT_MS) {
                    reducer.messages.first { messages -> messages[SESSION_ID].orEmpty().any {
                        it.id == ANSWER_ID && it.time.completed != null
                    } }
                }
            }
            awaitState { !it.isSending && it.sessionStatus is SessionStatus.Idle }
            assertTrue("Terminal execution event must be parsed and reduced",
                received.value.any { (it.event as? SseEvent.SessionIdle)?.sessionId == SESSION_ID })
        }

        fun awaitDraft(text: String) = runBlocking {
            withTimeout(TIMEOUT_MS) { vm.draftText.first { it == text } }
        }

        fun awaitTransportClosed() = runBlocking {
            withTimeout(TIMEOUT_MS) {
                firstTransportClosed.await()
                streamJob!!.join()
                connections.connectedServerIds.first { server.id !in it }
            }
            assertHealthy()
        }

        fun historyReads() = peer.requests.count { it.method == "GET" && it.uri.path == "$SESSION_PATH/message" }
        fun promptWrites() = peer.requests.count { it.method == "POST" && it.uri.path == "$SESSION_PATH/prompt" }

        fun assertHealthy() {
            peer.assertHealthy()
            failures.firstOrNull()?.let { throw AssertionError("Native chat collector/request failed", it) }
        }

        fun close() = runBlocking {
            try {
                withContext(Dispatchers.Main.immediate) {
                    models.clear()
                    ServerTerminalRegistry.clearForServer(server.id)
                    scope.cancel()
                }
            } finally {
                try {
                    // Close server sockets before joining a cancelled blocking OkHttp SSE reader.
                    peer.close()
                } finally {
                    try {
                        client.close()
                        withTimeout(TIMEOUT_MS) {
                            scope.coroutineContext[Job]!!.join()
                            client.coroutineContext[Job]!!.join()
                        }
                    } finally {
                        context.close()
                    }
                }
            }
            assertHealthy()
        }
    }

    private class MemoryPreferences : DataStore<Preferences> {
        private val mutex = Mutex()
        override val data = MutableStateFlow(emptyPreferences())
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences = mutex.withLock {
            transform(data.value).also { data.value = it }
        }
    }

    /** No installed user settings, drafts, session tabs or caches are touched or cleared. */
    private class IsolatedContext(base: Context) : ContextWrapper(base) {
        private val namespace = "native-chat-path-${UUID.randomUUID()}"
        private val root = File(base.cacheDir, namespace).apply { check(mkdirs()) }
        private val ownFiles = File(root, "files").apply { check(mkdirs()) }
        private val ownCache = File(root, "cache").apply { check(mkdirs()) }
        private val preferenceNames = mutableSetOf<String>()

        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = ownFiles
        override fun getCacheDir(): File = ownCache
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val isolatedName = "$namespace-$name"
            preferenceNames += isolatedName
            return super.getSharedPreferences(isolatedName, mode)
        }

        fun close() {
            try {
                preferenceNames.forEach { name ->
                    check(baseContext.getSharedPreferences(name, MODE_PRIVATE).edit().clear().commit())
                    check(baseContext.deleteSharedPreferences(name))
                }
            } finally {
                check(root.deleteRecursively())
            }
        }
    }

    private companion object {
        const val TIMEOUT_MS = 15_000L
        const val SAVED_DRAFT = "Saved draft before opening chat"
        const val PROMPT = "Native composer request with controlled admission"
        const val RECONNECT_DRAFT = "Keep this draft across stream loss"
        const val OFFLINE_DRAFT = "Edited locally while disconnected"

        fun ChatUiState.hasText(messageId: String, text: String) = messages.any { message ->
            message.message.id == messageId && message.parts.any { it is Part.Text && it.text == text }
        }
    }
}
