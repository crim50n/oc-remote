package dev.minios.ocremote

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.data.api.MessageImageCache
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.repository.Draft
import dev.minios.ocremote.data.repository.DraftRepository
import dev.minios.ocremote.data.repository.PendingPromptRepository
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.data.repository.ServerEventStore
import dev.minios.ocremote.data.repository.SessionWorkspaceRepository
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.di.NetworkModule
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.ui.screens.chat.ChatViewModel
import dev.minios.ocremote.ui.screens.chat.ServerTerminalRegistry
import io.ktor.client.request.HttpRequestPipeline
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Regression for the Samsung startup NPE: init collectors can run before the constructor returns. */
@RunWith(AndroidJUnit4::class)
class ChatViewModelInitializationTest {
    @Test
    fun warmSettingsAndCachedSessionRunInitialCollectorsInlineAcrossRecreation() = runBlocking {
        // Use the real Android dispatcher. A queued StandardTestDispatcher masks this ordering bug.
        withContext(Dispatchers.Main.immediate) {
            assertSame(Looper.getMainLooper(), Looper.myLooper())
            assertFalse(Dispatchers.Main.immediate.isDispatchNeeded(coroutineContext))
            val failures = CopyOnWriteArrayList<Throwable>()
            val mainThread = Thread.currentThread()
            val previousHandler = mainThread.uncaughtExceptionHandler
            // viewModelScope has its own SupervisorJob, so a try/catch around ChatViewModel() alone
            // does not observe a failed launch. Capture the real uncaught-coroutine delivery instead.
            mainThread.uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error -> failures.add(error) }
            try {
                val fixture = Fixture(failures)
                try {
                    repeat(20) { iteration -> fixture.createAndClear(iteration) }
                } finally {
                    fixture.close()
                }
                assertNoCoroutineFailures(failures)
            } finally {
                mainThread.uncaughtExceptionHandler = previousHandler
            }
        }
    }

    private class Fixture(private val failures: CopyOnWriteArrayList<Throwable>) {
        private val context = IsolatedContext(InstrumentationRegistry.getInstrumentation().targetContext)
        private val serverId = "chat-init-${UUID.randomUUID()}"
        private val sessionId = "cached-session"
        private val workspaceKey = "$serverId:$sessionId"
        private val json = NetworkModule.provideJson()
        private val preferences = MemoryPreferences()
        private val settings = SettingsRepository(preferences, json, context)
        private val requestAttempts = AtomicInteger()
        private val client = NetworkModule.provideHttpClient(json).also { client ->
            // Keep the real production API/client fixture, but prohibit even accidental HTTP IO.
            // The counter fails the test even if production catches the request failure.
            client.requestPipeline.intercept(HttpRequestPipeline.Before) {
                requestAttempts.incrementAndGet()
                throw IOException("Offline constructor test must not issue HTTP requests")
            }
        }
        private val api = OpenCodeApi(client, json, settings, MessageImageCache(context))
        private val drafts = DraftRepository(context)
        private val pending = PendingPromptRepository(context, json)
        private val connections = ServerConnectionStateRepository()
        private val workspace = SessionWorkspaceRepository(context, json)
        private val eventScope = CoroutineScope(
            SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, error -> failures.add(error) },
        )
        private val events = ServerEventStore(eventScope)
        private val viewModels = ViewModelStore()
        private var viewModelJob: Job? = null

        suspend fun createAndClear(iteration: Int) {
            val messageLimit = 70 + iteration
            val terminalFontSize = 14f + iteration % 5
            val title = "Cached session $iteration"
            val draftText = "Isolated draft $iteration"
            // StateFlow-backed DataStore deliberately has no disk read, delay or flowOn boundary:
            // initialMessageCount.first() can complete synchronously inside the constructor.
            settings.setInitialMessageCount(messageLimit)
            settings.setTerminalFontSize(terminalFontSize)
            assertEquals(messageLimit, settings.initialMessageCount.first())
            events.setSessions(serverId, listOf(Session(
                id = sessionId,
                directory = "/cached/project",
                workspaceId = "cached-workspace",
                title = title,
                time = Session.Time(created = 1L, updated = 1L),
            )))
            assertEquals(title, events.forServer(serverId).sessions.value.single().title)
            drafts.saveDraft(workspaceKey, Draft(text = draftText))
            assertTrue(connections.connectedServerIds.value.isEmpty())

            try {
                val vm = onFreshMainTurn {
                    val created = ChatViewModel(
                        appContext = context,
                        savedStateHandle = SavedStateHandle(mapOf(
                            "serverId" to serverId,
                            "sessionId" to sessionId,
                        )),
                        eventStores = events,
                        api = api,
                        draftRepository = drafts,
                        settingsRepository = settings,
                        pendingPromptRepository = pending,
                        connectionStateRepository = connections,
                        sessionWorkspace = workspace,
                        json = json,
                        globalTransfers = dev.minios.ocremote.files.fixtureFileTransfers(context, api, connections, eventScope),
                        server = dev.minios.ocremote.domain.model.ServerConfig(
                            serverId, "http://127.0.0.1:1", name = "Offline initialization fixture",
                        ),
                    )
                    viewModels.put("chat", created)
                    viewModelJob = created.viewModelScope.coroutineContext[Job]!!

                    // NO suspension, yield, idle wait or UI subscription between construction and
                    // these assertions. _isLoading starts true and is cleared in the initial offline
                    // context collector AFTER _fileSearchResults.value is written. This proves that
                    // the exact crashing collector ran inline, not merely that construction returned.
                    assertNoCoroutineFailures(failures)
                    assertEquals(messageLimit, created.initializationField("currentMessageLimit"))
                    assertEquals(
                        "Initial context collector must finish before the constructor returns (iteration $iteration)",
                        false,
                        (created.initializationField("_isLoading") as StateFlow<*>).value,
                    )
                    assertTrue(viewModelJob!!.isActive)
                    assertEquals(draftText, created.draftText.value)
                    assertTrue(created.fileSearchResults.value.isEmpty())
                    created
                }

                // Also exercise the public subscribed state: cached session and settings collectors
                // must produce their real values, not just ChatUiState's/default font's initial value.
                withTimeout(TIMEOUT_MS) {
                    val state = vm.uiState.first { it.sessionLoaded && !it.isLoading }
                    assertEquals(title, state.sessionTitle)
                    assertNull(state.error)
                    assertEquals(terminalFontSize, vm.terminalFontSizeSp.first { it == terminalFontSize }, 0f)
                }
                assertNoCoroutineFailures(failures)
                assertEquals("Disconnected construction must not attempt HTTP", 0, requestAttempts.get())
            } finally {
                clearViewModel()
            }
            assertEquals("ViewModelStore.clear() must cancel all settings collectors", 0,
                preferences.data.subscriptionCount.value)
            assertNoCoroutineFailures(failures)
        }

        private suspend fun clearViewModel() {
            val job = viewModelJob
            viewModels.clear()
            if (job != null) {
                withTimeout(TIMEOUT_MS) { job.join() }
                assertTrue("Cleared viewModelScope must be cancelled", job.isCancelled)
            }
            viewModelJob = null
        }

        suspend fun close() {
            try {
                clearViewModel()
            } finally {
                try {
                    // Terminal workspaces outlive individual chat ViewModels in production.
                    ServerTerminalRegistry.clearForServer(serverId)
                    eventScope.cancel()
                    withTimeout(TIMEOUT_MS) { eventScope.coroutineContext[Job]!!.join() }
                } finally {
                    try {
                        client.close()
                        withTimeout(TIMEOUT_MS) { client.coroutineContext[Job]!!.join() }
                    } finally {
                        context.close()
                    }
                }
            }
            assertEquals("Offline fixture must never attempt HTTP, including cleanup", 0, requestAttempts.get())
        }
    }

    private class MemoryPreferences : DataStore<Preferences> {
        private val mutex = Mutex()
        override val data = MutableStateFlow(emptyPreferences())
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences = mutex.withLock {
            transform(data.value).also { data.value = it }
        }
    }

    /** Real Android preferences, but never the installed app's session/draft/cache storage. */
    private class IsolatedContext(base: Context) : ContextWrapper(base) {
        private val namespace = "chat-initialization-${UUID.randomUUID()}"
        private val root = File(base.cacheDir, namespace).apply { check(mkdirs()) }
        private val isolatedFiles = File(root, "files").apply { check(mkdirs()) }
        private val isolatedCache = File(root, "cache").apply { check(mkdirs()) }
        private val preferenceNames = mutableSetOf<String>()

        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = isolatedFiles
        override fun getCacheDir(): File = isolatedCache
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val isolatedName = "$namespace-$name"
            preferenceNames.add(isolatedName)
            return super.getSharedPreferences(isolatedName, mode)
        }

        fun close() {
            try {
                preferenceNames.forEach { name ->
                    // commit waits for preceding apply writes before deleting the isolated file.
                    check(baseContext.getSharedPreferences(name, MODE_PRIVATE).edit().clear().commit())
                    check(baseContext.deleteSharedPreferences(name))
                }
            } finally {
                check(root.deleteRecursively())
            }
        }
    }

    private companion object {
        const val TIMEOUT_MS = 10_000L

        // A resumed Main.immediate coroutine can be inside its shared unconfined event loop. Post
        // each constructor/check pair as a fresh Android callback so launches are eager on EVERY
        // iteration, independently of how the preceding public Flow collection resumed the test.
        suspend fun <T> onFreshMainTurn(action: () -> T): T = suspendCancellableCoroutine { continuation ->
            val handler = Handler(Looper.getMainLooper())
            val callback = Runnable {
                if (continuation.isActive) continuation.resumeWith(runCatching(action))
            }
            continuation.invokeOnCancellation { handler.removeCallbacks(callback) }
            check(handler.post(callback)) { "Main looper rejected constructor callback" }
        }

        // Only inspect already-initialized fields to assert the pre-suspension milestone; the
        // regression still runs the unmodified production constructor and its actual collectors.
        fun ChatViewModel.initializationField(name: String): Any? =
            ChatViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(this)

        fun assertNoCoroutineFailures(failures: List<Throwable>) {
            if (failures.isNotEmpty()) {
                throw AssertionError("Uncaught coroutine failure during ChatViewModel initialization", failures.first()).apply {
                    failures.drop(1).forEach(::addSuppressed)
                }
            }
        }
    }
}
