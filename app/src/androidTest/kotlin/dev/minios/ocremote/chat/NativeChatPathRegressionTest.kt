package dev.minios.ocremote.chat

import android.app.Activity
import android.content.Context
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager as AndroidClipboardManager
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputContentInfo
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect as ComposeRect
import androidx.compose.ui.layout.LayoutInfo
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.printToString
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.ViewCompat.getWindowInsetsController
import androidx.core.content.FileProvider
import androidx.core.app.ActivityOptionsCompat
import androidx.core.view.inputmethod.EditorInfoCompat
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.chat.NativeChatLoopbackServer.Companion.ANSWER_ID
import dev.minios.ocremote.chat.NativeChatLoopbackServer.Companion.CACHED_MESSAGE
import dev.minios.ocremote.chat.NativeChatLoopbackServer.Companion.CACHED_TEXT
import dev.minios.ocremote.chat.NativeChatLoopbackServer.Companion.FOOTER_TEST_ID
import dev.minios.ocremote.chat.NativeChatLoopbackServer.Companion.RECONNECTED_TITLE
import dev.minios.ocremote.chat.NativeChatLoopbackServer.Companion.RECOVERED_TEXT
import dev.minios.ocremote.chat.NativeChatLoopbackServer.Companion.REVERT_MESSAGE_ID
import dev.minios.ocremote.chat.NativeChatLoopbackServer.Companion.REVERT_TEXT
import dev.minios.ocremote.chat.NativeChatLoopbackServer.Companion.SESSION_ID
import dev.minios.ocremote.chat.NativeChatLoopbackServer.Companion.SESSION_JSON
import dev.minios.ocremote.chat.NativeChatLoopbackServer.Companion.SESSION_PATH
import dev.minios.ocremote.chat.NativeChatLoopbackServer.Companion.SHELL_CARD_TITLES
import dev.minios.ocremote.chat.NativeChatLoopbackServer.Companion.SHELL_HISTORY_ANCHOR_ID
import dev.minios.ocremote.chat.NativeChatLoopbackServer.Companion.SHELL_HISTORY_ANCHOR_TEXT
import dev.minios.ocremote.chat.NativeChatLoopbackServer.Companion.SHELL_HISTORY_ASSISTANT_ID
import dev.minios.ocremote.chat.NativeChatLoopbackServer.Companion.SHELL_HISTORY_CURSOR
import dev.minios.ocremote.chat.NativeChatLoopbackServer.Companion.REST_QUEUE_ID
import dev.minios.ocremote.chat.NativeChatLoopbackServer.Companion.SSE_QUEUE_ID
import dev.minios.ocremote.chat.NativeChatLoopbackServer.Companion.STREAMED_TEXT
import dev.minios.ocremote.chat.NativeChatLoopbackServer.Companion.TITLE
import dev.minios.ocremote.data.api.MessageImageCache
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ScopedSseEvent
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.SseClient
import dev.minios.ocremote.data.api.V2Protocol
import dev.minios.ocremote.data.repository.Draft
import dev.minios.ocremote.data.repository.ChatViewSnapshot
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
import dev.minios.ocremote.ui.screens.chat.ChatRoute
import dev.minios.ocremote.ui.screens.chat.ChatSharedAttachmentDelivery
import dev.minios.ocremote.ui.screens.chat.ChatUiState
import dev.minios.ocremote.ui.screens.chat.ChatViewModel
import dev.minios.ocremote.ui.screens.chat.PendingInboxDelivery
import dev.minios.ocremote.ui.screens.chat.ServerTerminalRegistry
import dev.minios.ocremote.ui.screens.chat.conversationBodyMetrics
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
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Native ChatRoute -> real ChatViewModel -> production REST/SSE/OkHttp -> loopback V2 peer.
 * The small collector below replaces connection-service orchestration, not the API or reducer.
 * Loss is a real close of the established SSE TCP socket, with REST deliberately still online.
 * This does not claim coverage of service backoff, Android connectivity loss or process death.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class NativeChatPathRegressionTest {
    private val historyMotion = NativeChatMotionScale()
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>(effectContext = historyMotion)

    @Test
    fun v1RevertsCachedImagesAndResendsOriginalBytesAndMime() = revertImagesAndResend(legacy = true)

    @Test
    fun v2RevertsAfterSseHidesSourceAndResendsCachedImageAndMediaReference() = revertImagesAndResend(legacy = false)

    private fun revertImagesAndResend(legacy: Boolean) {
        fun image(color: Int, format: Bitmap.CompressFormat) = java.io.ByteArrayOutputStream().use { output ->
            val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
            try {
                bitmap.eraseColor(color)
                check(bitmap.compress(format, 90, output))
                output.toByteArray()
            } finally {
                bitmap.recycle()
            }
        }
        val images = NativeChatLoopbackServer.RevertImages(
            legacy, image(android.graphics.Color.RED, Bitmap.CompressFormat.PNG),
            image(android.graphics.Color.BLUE, Bitmap.CompressFormat.JPEG),
        )
        val oldDraftUri = images.pngUrl
        val fixture = Fixture(initialAttachmentUris = listOf(oldDraftUri), seedCachedSession = false, revertImages = images)
        val visible = mutableStateOf(true)
        val renderedVm = mutableStateOf<ChatViewModel?>(null)
        val unrelated = Draft(text = "Another session's draft", imageUris = listOf(images.jpegUrl))
        val waitMs = 35_000L
        var phase = "open history"
        var testFailure: Throwable? = null
        fun awaitState(predicate: (ChatUiState) -> Boolean) {
            compose.waitUntil(waitMs) { predicate(fixture.vm.uiState.value) }
            fixture.assertHealthy()
        }
        try {
            fixture.start()
            configureComposerActivity()
            fixture.seedUnrelatedDraft(unrelated)
            compose.runOnIdle {
                renderedVm.value = fixture.vm
            }
            val localContext = fixture.previewContext(compose.activity)
            compose.setContent {
                val connected by fixture.connections.connectedServerIdsFor(fixture.conn).collectAsState()
                OpenCodeTheme(darkTheme = false, dynamicColor = false) {
                    CompositionLocalProvider(LocalContext provides localContext) {
                        if (visible.value) renderedVm.value?.let { vm ->
                            key(vm) {
                                ChatRoute(
                                    onNavigateBack = {},
                                    isServerConnected = fixture.server.id in connected,
                                    onConnectServer = fixture::connectSse,
                                    viewModel = vm,
                                )
                            }
                        }
                    }
                }
            }
            compose.onNodeWithText(label(R.string.connect)).performClick()
            awaitState { state ->
                state.sessionLoaded && !state.isLoading && fixture.vm.historyLoaded.value &&
                    fixture.vm.getSessionDirectory() != null && state.messages.any { it.message.id == REVERT_MESSAGE_ID }
            }
            val originalFiles = fixture.vm.uiState.value.messages.single { it.message.id == REVERT_MESSAGE_ID }
                .parts.filterIsInstance<Part.File>()
            assertTrue("Expected the real history parser to cache the original inline image",
                originalFiles.first().url?.startsWith("file:") == true)
            phase = "find source Revert action"
            compose.waitUntil(waitMs) { compose.onAllNodesWithContentDescription(label(R.string.chat_revert)).fetchSemanticsNodes().size == 1 }

            fun confirmRevert() {
                compose.onNodeWithContentDescription(label(R.string.chat_revert)).performClick()
                compose.onNodeWithText(label(R.string.chat_revert_title)).assertIsDisplayed()
                compose.onNodeWithText(label(R.string.chat_revert)).performClick()
            }

            phase = "rejected revert leaves existing draft"
            fixture.peer.failNextRevert()
            confirmRevert()
            awaitDisplayedText(label(R.string.chat_message_revert_failed))
            composer().assertTextEquals(SAVED_DRAFT)
            assertEquals(listOf(oldDraftUri), fixture.vm.draftAttachmentUris.value)
            assertEquals(listOf(oldDraftUri), fixture.persistedDraft()?.imageUris)

            phase = "accepted revert restores the original draft"
            if (legacy) {
                confirmRevert()
            } else {
                fixture.peer.holdNextRevertStage().use { held ->
                    confirmRevert()
                    assertTrue("Await a real staged revert with its HTTP response still blocked",
                        held.captured.await(waitMs, TimeUnit.MILLISECONDS))
                    awaitState { state ->
                        state.revert?.messageId == REVERT_MESSAGE_ID && state.messages.none { it.message.id == REVERT_MESSAGE_ID }
                    }
                    assertEquals("SSE hides history but must not overwrite the editable draft", SAVED_DRAFT, fixture.vm.draftText.value)
                    assertEquals(listOf(oldDraftUri), fixture.vm.draftAttachmentUris.value)
                }
            }
            compose.waitUntil(waitMs) { fixture.vm.draftText.value == REVERT_TEXT }
            val expected = listOf(images.pngUrl, if (legacy) images.jpegUrl else images.mediaUrl)
            assertEquals(expected, fixture.vm.draftAttachmentUris.value)
            assertEquals(expected, fixture.persistedDraft()?.imageUris)
            // Drop the original inline history cache file and recreate the screen + ViewModel.
            // The draft must own the bytes independently of the timeline and message cache.
            originalFiles.filter { it.url?.startsWith("file:") == true }.forEach {
                assertTrue(File(java.net.URI(it.url!!)).delete())
            }
            phase = "recreate the composer from its persisted draft"
            compose.runOnIdle {
                fixture.recreateViewModel()
                renderedVm.value = fixture.vm
            }
            compose.waitUntil(waitMs) { fixture.vm.draftText.value == REVERT_TEXT }
            awaitState { it.sessionLoaded && !it.isLoading && fixture.vm.getSessionDirectory() != null }
            for ((index, name) in listOf("first.png", "second.jpg").withIndex()) {
                phase = "render and open composer preview $name"
                val description = hasContentDescription(name)
                compose.waitUntil(waitMs) { compose.onAllNodes(description).fetchSemanticsNodes().size == 1 }
                compose.onNode(description).assertIsDisplayed().performClick()
                val fullscreen = description and hasAnyAncestor(isDialog())
                compose.waitUntil(waitMs) { compose.onAllNodes(fullscreen, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
                val preview = compose.onNode(fullscreen, useUnmergedTree = true).assertIsDisplayed()
                compose.waitUntil(waitMs) {
                    val captured = preview.captureToImage().asAndroidBitmap()
                    val pixel = try {
                        captured.getPixel(captured.width / 2, captured.height / 2)
                    } finally {
                        captured.recycle()
                    }
                    if (index == 0) android.graphics.Color.red(pixel) > 200 && android.graphics.Color.blue(pixel) < 50
                    else android.graphics.Color.blue(pixel) > 200 && android.graphics.Color.red(pixel) < 50
                }
                compose.onNodeWithContentDescription(label(R.string.close), useUnmergedTree = true).performClick()
            }
            phase = "resend edited text and original images"
            composer().assertTextEquals(REVERT_TEXT)
            val edited = "$REVERT_TEXT, edited"
            composer().performTextReplacement(edited)
            val path = if (legacy) "/session/$SESSION_ID/prompt_async" else "$SESSION_PATH/prompt"
            assertTrue("The loopback connection must stay open through Send",
                fixture.server.id in fixture.connections.connectedServerIdsFor(fixture.conn).value)
            compose.onNodeWithContentDescription(label(R.string.chat_send)).assertIsDisplayed().performClick()
            compose.waitUntil(waitMs) { fixture.peer.requests.any { it.method == "POST" && it.uri.path == path } }
            awaitState { !it.isSending && it.error == null }
            val request = fixture.peer.requests.single { it.method == "POST" && it.uri.path == path }
            val prompt = fixture.json.parseToJsonElement(request.body).jsonObject
            val parts = if (legacy) prompt.getValue("parts").jsonArray
                else prompt.getValue("files").jsonArray
            if (legacy) {
                assertEquals(edited, parts.first().jsonObject.getValue("text").jsonPrimitive.content)
                assertEquals(listOf("image/png", "image/jpeg"), parts.drop(1).map { it.jsonObject.getValue("mime").jsonPrimitive.content })
            } else {
                assertEquals(edited, prompt.getValue("text").jsonPrimitive.content)
                assertTrue(parts.all { it.jsonObject.getValue("source").jsonObject.getValue("type").jsonPrimitive.content == "inline" })
            }
            val sent = if (legacy) parts.drop(1) else parts
            assertEquals(expected, sent.map { it.jsonObject.getValue(if (legacy) "url" else "uri").jsonPrimitive.content })
            assertEquals(listOf("first.png", "second.jpg"),
                sent.map { it.jsonObject.getValue(if (legacy) "filename" else "name").jsonPrimitive.content })
            assertEquals(unrelated, fixture.unrelatedDraft())
            fixture.assertHealthy()
        } catch (error: Throwable) {
            val traffic = fixture.peer.requests.map { "${it.method} ${it.uri.path}" }.distinct()
            throw AssertionError("Revert fixture failed during $phase. Loopback traffic: $traffic", error)
                .also { testFailure = it }
        } finally {
            try {
                try {
                    compose.runOnIdle { visible.value = false }
                    compose.waitForIdle()
                } finally { fixture.close() }
            } catch (error: Throwable) {
                testFailure?.addSuppressed(error) ?: throw error
            }
        }
    }

    @Test
    fun emptyComposerExpandsOnFirstTapWithSettingsAndAttachmentBelowText() {
        val fixture = Fixture(initialDraft = "")
        val visible = mutableStateOf(true)
        val amoled = mutableStateOf(false)
        val voiceReady = mutableStateOf(false)
        val voiceLaunches = mutableListOf<dev.minios.ocremote.ui.screens.server.VoiceSessionLaunch>()
        val attach = compose.onNodeWithContentDescription(label(R.string.chat_attach))
        val model = compose.onNodeWithText("Controlled fixture")
        val assistant = compose.onNodeWithContentDescription(label(R.string.voice_control))
        val microphone = compose.onNodeWithTag("chat-composer-dictation")
        try {
            fixture.start()
            configureComposerActivity()
            compose.setContent {
                val connected by fixture.connections.connectedServerIdsFor(fixture.conn).collectAsState()
                OpenCodeTheme(darkTheme = amoled.value, dynamicColor = false, amoledDark = amoled.value) {
                    if (visible.value) ChatRoute(
                        onNavigateBack = {},
                        isServerConnected = fixture.server.id in connected,
                        onConnectServer = fixture::connectSse,
                        voiceAssistantAvailable = voiceReady.value,
                        onVoiceControl = { voiceLaunches += it },
                        viewModel = fixture.vm,
                    )
                }
            }
            compose.onNodeWithText(label(R.string.connect)).performClick()
            fixture.awaitReady { it.selectedModelId == "controlled" }
            model.assertDoesNotExist()
            attach.assertIsDisplayed()
            microphone.assertIsDisplayed()
            assistant.assertDoesNotExist()
            compose.runOnIdle { voiceReady.value = true }
            assistant.assertIsDisplayed().performClick()
            compose.runOnIdle { assertEquals(SESSION_ID, voiceLaunches.single().sessionId) }
            val fieldBounds = composer().fetchSemanticsNode().boundsInWindow
            val attachBounds = attach.fetchSemanticsNode().boundsInWindow
            assertTrue("Attach must be to the left of the idle field", attachBounds.center.x < fieldBounds.left)
            assertTrue("Attach must be on the same row as the idle field",
                attachBounds.center.y in fieldBounds.top..fieldBounds.bottom)
            compose.onNodeWithTag("background-work-activity").assertDoesNotExist()
            compose.onNodeWithText(label(R.string.chat_tool_thinking)).assertDoesNotExist()
            captureUi("chat-composer-idle-light.png", "captureComposerUi")

            composer().performTouchInput { click() }
            val decor = compose.activity.window.decorView
            compose.waitUntil(TIMEOUT_MS) { ViewCompat.getRootWindowInsets(decor)?.isVisible(WindowInsetsCompat.Type.ime()) == true }
            model.assertIsDisplayed()
            val focusedField = composer().fetchSemanticsNode().boundsInWindow
            assertTrue("Attachment must be below the focused text", attach.fetchSemanticsNode().boundsInWindow.center.y > focusedField.bottom)
            assertTrue("Model must be below the focused text", model.fetchSemanticsNode().boundsInWindow.center.y > focusedField.bottom)
            captureUi("chat-composer-focused-light.png", "captureComposerUi")
            compose.runOnIdle { amoled.value = true }
            captureUi("chat-composer-focused-amoled.png", "captureComposerUi", awaitBlackBackground = true)

            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            compose.waitUntil(TIMEOUT_MS) { ViewCompat.getRootWindowInsets(decor)?.isVisible(WindowInsetsCompat.Type.ime()) == false }
            compose.waitUntil(TIMEOUT_MS) { compose.onAllNodesWithText("Controlled fixture").fetchSemanticsNodes().isEmpty() }
            composer().performTouchInput { click() }
            model.assertIsDisplayed()
            val draft = "Draft survives the expanded composer"
            composer().performTextReplacement(draft)
            fixture.awaitDraft(draft)
            composer().assertTextEquals(draft)
            microphone.assertIsDisplayed()
            assistant.assertDoesNotExist()
            compose.onNodeWithContentDescription(label(R.string.chat_send)).assertIsDisplayed()
            attach.performClick()
            val camera = compose.onNodeWithText(label(R.string.chat_attach_camera)).assertIsDisplayed()
            val gallery = compose.onNodeWithText(label(R.string.chat_attach_photo)).assertIsDisplayed()
            assertTrue(camera.fetchSemanticsNode().boundsInRoot.bottom < gallery.fetchSemanticsNode().boundsInRoot.top)
            compose.onNodeWithText(label(R.string.chat_attach_title)).assertDoesNotExist()
            compose.onNodeWithText(label(R.string.chat_attach_location)).performScrollTo().assertIsDisplayed()
            captureUi("chat-attachment-sheet-amoled.png", "captureComposerUi")
            assertTrue(fixture.peer.requests.none { it.method == "POST" })
        } finally {
            try {
                compose.runOnIdle { visible.value = false }
                compose.waitForIdle()
            } finally { fixture.close() }
        }
    }

    @Test
    fun sendWaitsForPersistedAttachmentRestoration() {
        val first = temporaryChatDocument()
        val held = HeldChatDocument(InstrumentationRegistry.getInstrumentation().targetContext)
        val draftUris = listOf(chatDocumentUri(first), held.uri).map(Uri::toString)
        val fixture = Fixture(initialAttachmentUris = draftUris)
        val visible = mutableStateOf(true)
        try {
            fixture.start()
            configureComposerActivity()
            compose.setContent {
                val connected by fixture.connections.connectedServerIdsFor(fixture.conn).collectAsState()
                OpenCodeTheme(darkTheme = false, dynamicColor = false) {
                    if (visible.value) ChatRoute(
                        onNavigateBack = {},
                        isServerConnected = fixture.server.id in connected,
                        onConnectServer = fixture::connectSse,
                        viewModel = fixture.vm,
                    )
                }
            }
            compose.onNodeWithText(label(R.string.connect)).performClick()
            fixture.awaitReady()
            compose.waitUntil(TIMEOUT_MS) { held.isOpenRequested() }
            val send = compose.onNodeWithContentDescription(label(R.string.chat_send))
            send.assertDoesNotExist()
            assertEquals(draftUris, fixture.vm.draftAttachmentUris.value)
            assertEquals(0, fixture.promptWrites())

            // A changed draft cancels the old restore. The canceled Binder read is still held;
            // it must not keep Send blocked after the current draft is ready.
            compose.runOnIdle { fixture.vm.removeDraftAttachment(1) }
            compose.waitUntil(TIMEOUT_MS) {
                compose.onAllNodesWithContentDescription(label(R.string.chat_send)).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText(first.name).assertIsDisplayed()
            compose.onNodeWithText("held-attachment.txt").assertDoesNotExist()

            compose.runOnIdle { fixture.vm.addDraftAttachment(held.uri.toString()) }
            send.assertDoesNotExist()
            held.release()
            compose.waitUntil(TIMEOUT_MS) {
                compose.onAllNodesWithContentDescription(label(R.string.chat_send)).fetchSemanticsNodes().isNotEmpty()
            }
            send.assertIsDisplayed()
            compose.onNodeWithText("held-attachment.txt").assertIsDisplayed()
            assertEquals(draftUris, fixture.vm.draftAttachmentUris.value)
            assertEquals(0, fixture.promptWrites())
        } finally {
            held.release()
            try {
                compose.runOnIdle { visible.value = false }
                compose.waitForIdle()
            } finally {
                fixture.close()
                held.close()
                first.delete()
            }
        }
    }

    @Test
    fun systemPickerCancelKeepsDraftAndSelectionImportsWithoutSending() {
        val fixture = Fixture()
        val visible = mutableStateOf(true)
        val file = temporaryChatDocument()
        val owner = ChatPickerRegistry(InstrumentationRegistry.getInstrumentation().targetContext)
        val held = HeldChatDocument(InstrumentationRegistry.getInstrumentation().targetContext)
        try {
            fixture.start()
            configureComposerActivity()
            compose.setContent {
                val connected by fixture.connections.connectedServerIdsFor(fixture.conn).collectAsState()
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                    OpenCodeTheme(darkTheme = false, dynamicColor = false) {
                        if (visible.value) ChatRoute(
                            onNavigateBack = {},
                            isServerConnected = fixture.server.id in connected,
                            onConnectServer = fixture::connectSse,
                            viewModel = fixture.vm,
                        )
                    }
                }
            }
            compose.onNodeWithText(label(R.string.connect)).performClick()
            fixture.awaitReady()
            val original = fixture.vm.draftText.value
            val send = compose.onNodeWithContentDescription(label(R.string.chat_send)).assertIsDisplayed()
            fun pick(labelResource: Int) {
                compose.onNodeWithContentDescription(label(R.string.chat_attach)).performClick()
                compose.onNodeWithText(label(labelResource)).performScrollTo().performClick()
            }
            for ((labelResource, expectedAction) in listOf(
                R.string.chat_attach_photo to Intent.ACTION_GET_CONTENT,
                R.string.chat_attach_device_file to Intent.ACTION_OPEN_DOCUMENT,
            )) {
                pick(labelResource)
                send.assertDoesNotExist()
                compose.runOnIdle {
                    assertEquals(expectedAction, owner.launchedIntent.action)
                    owner.finish(emptyList())
                    assertTrue(fixture.vm.draftAttachmentUris.value.isEmpty())
                    assertEquals(original, fixture.vm.draftText.value)
                }
                send.assertIsDisplayed()
            }
            pick(R.string.chat_attach_device_file)
            val uri = chatDocumentUri(file)
            compose.runOnIdle { owner.finish(listOf(uri, held.uri)) }
            compose.waitUntil(TIMEOUT_MS) { held.isOpenRequested() }
            compose.runOnIdle { assertEquals(listOf(uri.toString()), fixture.vm.draftAttachmentUris.value) }
            composer().assertTextEquals(original)
            send.assertDoesNotExist()
            assertEquals(0, fixture.promptWrites())

            held.release()
            compose.waitUntil(TIMEOUT_MS) { fixture.vm.draftAttachmentUris.value == listOf(uri, held.uri).map(Uri::toString) }
            val sendDescription = label(R.string.chat_send)
            compose.waitUntil(TIMEOUT_MS) {
                compose.onAllNodesWithContentDescription(sendDescription).fetchSemanticsNodes().isNotEmpty()
            }
            send.assertIsDisplayed()
            compose.onNodeWithText(file.name).assertIsDisplayed()
            composer().assertTextEquals(original)
            assertEquals(0, fixture.promptWrites())
            assertTrue(fixture.peer.requests.none { it.method == "POST" })
        } finally {
            held.release()
            try {
                compose.runOnIdle { visible.value = false }
                compose.waitForIdle()
            } finally {
                fixture.close()
                held.close()
                file.delete()
            }
        }
    }

    @Test
    fun shareAcknowledgesEachUriOnceAndOnlyPopulatesTheDraft() = checkShareImport()

    @Test
    fun shareCaptionAndPhotoAppendToLiveDraftWithoutSending() = checkShareImport("Shared photo caption")

    private fun checkShareImport(caption: String? = null) {
        val fixture = Fixture()
        val accepted = if (caption == null) temporaryChatDocument() else temporaryChatDocument(".png").apply {
            val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
            try {
                outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally {
                bitmap.recycle()
            }
        }
        val rejected = temporaryChatDocument(suffix = ".bin")
        val held = HeldChatDocument(InstrumentationRegistry.getInstrumentation().targetContext)
        val validUris = listOf(chatDocumentUri(accepted), held.uri)
        val uris = validUris + chatDocumentUri(rejected)
        val pending = mutableStateOf(uris)
        val visible = mutableStateOf(true)
        val pendingText = mutableStateOf(caption)
        val acknowledged = mutableListOf<Uri>()
        var textAcknowledgements = 0
        var consumed = 0
        val handingOff = mutableStateOf(false)
        try {
            fixture.start()
            configureComposerActivity()
            compose.setContent {
                val connected by fixture.connections.connectedServerIdsFor(fixture.conn).collectAsState()
                OpenCodeTheme(darkTheme = false, dynamicColor = false) {
                    if (visible.value) ChatRoute(
                        onNavigateBack = {},
                        isServerConnected = fixture.server.id in connected,
                        onConnectServer = fixture::connectSse,
                        viewModel = fixture.vm,
                        share = if (!handingOff.value) null else ChatSharedAttachmentDelivery(
                            id = "share-fixture",
                            uris = pending.value,
                            onHandled = { uri ->
                                acknowledged += uri
                                pending.value = pending.value - uri
                            },
                            onConsumed = {
                                consumed++
                                handingOff.value = false
                            },
                            text = pendingText.value,
                            onTextHandled = {
                                textAcknowledgements++
                                pendingText.value = null
                            },
                        ),
                    )
                }
            }
            compose.onNodeWithText(label(R.string.connect)).performClick()
            fixture.awaitReady()
            val original = if (caption != null) {
                val edited = "Unsent edit made before sharing"
                composer().performTextReplacement(edited)
                edited
            } else fixture.vm.draftText.value
            val expectedText = if (caption == null) original else "$original\n\n$caption"
            val send = compose.onNodeWithContentDescription(label(R.string.chat_send)).assertIsDisplayed()
            compose.runOnIdle { handingOff.value = true }
            // Mutating snapshot state does not mean the Share effect has started. Drive Compose
            // while waiting for the real Binder open rather than blocking the test on the provider.
            compose.waitUntil(TIMEOUT_MS) { held.isOpenRequested() }
            compose.runOnIdle {
                assertEquals(validUris.take(1), acknowledged)
                assertEquals(validUris.take(1).map(Uri::toString), fixture.vm.draftAttachmentUris.value)
                assertEquals(uris.drop(1), pending.value)
                assertEquals(0, consumed)
                assertEquals(expectedText, fixture.vm.draftText.value)
                if (caption != null) assertEquals(expectedText, fixture.persistedDraft()?.text)
            }
            composer().assertTextEquals(expectedText)
            send.assertDoesNotExist()

            held.release()
            compose.waitUntil(TIMEOUT_MS) {
                compose.onAllNodesWithText(compose.activity.getString(R.string.chat_file_attachment_rejected, 1))
                    .fetchSemanticsNodes().isNotEmpty()
            }
            send.assertIsDisplayed() // The notice remains visible; it is not part of the import guard.
            compose.runOnIdle {
                assertEquals(validUris.map(Uri::toString), fixture.vm.draftAttachmentUris.value)
                assertEquals(uris, acknowledged)
                assertTrue(pending.value.isEmpty())
                assertEquals(1, consumed)
                assertEquals(if (caption == null) 0 else 1, textAcknowledgements)
            }
            composer().assertTextEquals(expectedText)
            assertTrue(fixture.peer.requests.none { it.method == "POST" })
        } finally {
            held.release()
            try {
                compose.runOnIdle { visible.value = false }
                compose.waitForIdle()
            } finally {
                fixture.close()
                held.close()
                accepted.delete()
                rejected.delete()
            }
        }
    }

    private fun temporaryChatDocument(suffix: String = ".txt"): File {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.cacheDir, "workspace").apply { check(mkdirs() || isDirectory) }
        return File.createTempFile("chat-picker-", suffix, root).apply { writeText("Route attachment fixture") }
    }

    private fun chatDocumentUri(file: File): Uri {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        return FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    }

    private class ChatPickerRegistry(private val context: Context) : ActivityResultRegistry(), ActivityResultRegistryOwner {
        override val activityResultRegistry: ActivityResultRegistry get() = this
        private var currentRequest: Int? = null
        lateinit var launchedIntent: Intent
            private set

        override fun <I, O> onLaunch(
            requestCode: Int,
            contract: ActivityResultContract<I, O>,
            input: I,
            options: ActivityOptionsCompat?,
        ) {
            check(currentRequest == null)
            currentRequest = requestCode
            launchedIntent = contract.createIntent(context, input)
        }

        fun finish(uris: List<Uri>) {
            val request = checkNotNull(currentRequest)
            currentRequest = null
            if (uris.isEmpty()) {
                dispatchResult(request, Activity.RESULT_CANCELED, null)
            } else {
                val clip = ClipData.newRawUri("chat-picker", uris.first()).apply {
                    uris.drop(1).forEach { addItem(ClipData.Item(it)) }
                }
                dispatchResult(request, Activity.RESULT_OK, Intent().apply { clipData = clip })
            }
        }
    }

    private class HeldChatDocument(context: Context) {
        private val resolver = context.contentResolver
        private val id = UUID.randomUUID().toString()
        val uri: Uri = Uri.Builder().scheme("content").authority(HeldChatAttachmentProvider.AUTHORITY).appendPath(id).build()

        init {
            checkNotNull(resolver.call(uri, "create", id, null))
        }

        fun isOpenRequested() = call("isOpenRequested").getBoolean("opened")
        fun release() { call("release") }
        fun close() { call("remove") }
        private fun call(method: String) = checkNotNull(resolver.call(uri, method, id, null))
    }

    @Test
    fun nativeImagePasteCreatesDraftAttachmentsWithoutChangingTextOrSending() {
        val fixture = Fixture()
        val visible = mutableStateOf(true)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val source = File.createTempFile("paste-test-", ".png", File(context.cacheDir, "workspace").apply {
            check(mkdirs() || isDirectory)
        })
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        try {
            source.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            bitmap.recycle()
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", source)
        val clipboard = context.getSystemService(AndroidClipboardManager::class.java)
        fun withConnection(block: (android.view.inputmethod.InputConnection, EditorInfo) -> Unit) {
            compose.runOnIdle {
                val root = WindowInspector.getGlobalWindowViews().single { it.hasWindowFocus() }
                val focused = requireNotNull(root.findFocus())
                val editor = EditorInfo()
                block(requireNotNull(focused.onCreateInputConnection(editor)), editor)
            }
        }
        try {
            fixture.start()
            configureComposerActivity()
            compose.setContent {
                if (visible.value) OpenCodeTheme(darkTheme = false) {
                    ChatRoute(onNavigateBack = {}, isServerConnected = false, viewModel = fixture.vm)
                }
            }
            fixture.awaitState { it.sessionLoaded && !it.isLoading }
            composer().performTouchInput { click() }
            val decor = compose.activity.window.decorView
            compose.waitUntil(TIMEOUT_MS) {
                ViewCompat.getRootWindowInsets(decor)?.isVisible(WindowInsetsCompat.Type.ime()) == true
            }
            // Use the actual input connection without Gboard independently moving the caret
            // while its opening animation and composing-word heuristics are still running.
            compose.runOnIdle { getWindowInsetsController(decor)?.hide(WindowInsetsCompat.Type.ime()) }
            compose.waitUntil(TIMEOUT_MS) {
                ViewCompat.getRootWindowInsets(decor)?.isVisible(WindowInsetsCompat.Type.ime()) == false
            }
            composer().assertTextEquals(SAVED_DRAFT)
            composer().performSemanticsAction(SemanticsActions.SetSelection) { it(1, 4, false) }
            val selectedText = SemanticsMatcher.expectValue(
                SemanticsProperties.TextSelectionRange, androidx.compose.ui.text.TextRange(1, 4),
            )
            composer().assert(selectedText)
            withConnection { connection, editor ->
                assertTrue("The keyboard must see image MIME support",
                    "image/*" in EditorInfoCompat.getContentMimeTypes(editor))
                assertFalse(connection.commitContent(InputContentInfo(
                    uri, ClipDescription("PDF", arrayOf("application/pdf")), null,
                ), 0, null))
                assertTrue(connection.commitContent(InputContentInfo(
                    uri, ClipDescription("Screenshot", arrayOf("image/png")), null,
                ), 0, null))
            }
            compose.waitUntil(TIMEOUT_MS) { fixture.vm.draftAttachmentUris.value.size == 1 }
            composer().assertTextEquals(SAVED_DRAFT)
            composer().assert(selectedText)
            compose.onNodeWithContentDescription(label(R.string.composer_expand)).performClick()
            val expanded = compose.onNodeWithTag("composer_fullscreen_text")
            expanded.assertTextEquals(SAVED_DRAFT)
            withConnection { connection, editor ->
                assertTrue("image/*" in EditorInfoCompat.getContentMimeTypes(editor))
                clipboard.setPrimaryClip(ClipData.newUri(context.contentResolver, "Screenshots", uri).apply {
                    addItem(ClipData.Item(uri))
                })
                assertTrue("Android paste must call the attachment receiver",
                    connection.performContextMenuAction(android.R.id.paste))
            }
            compose.waitUntil(TIMEOUT_MS) { fixture.vm.draftAttachmentUris.value.size == 3 }
            expanded.assertTextEquals(SAVED_DRAFT)
            compose.onNodeWithContentDescription(label(R.string.composer_collapse)).performClick()
            assertTrue(source.delete())
            assertTrue(fixture.vm.draftAttachmentUris.value.all { it.startsWith("data:image/") })
            assertTrue(fixture.peer.requests.isEmpty())
        } finally {
            source.delete()
            if (Build.VERSION.SDK_INT >= 28) clipboard.clearPrimaryClip()
            try {
                compose.runOnIdle { visible.value = false }
                compose.waitForIdle()
            } finally { fixture.close() }
        }
    }

    @Test
    fun modelRowReasoningTargetsThatModelWithoutLeavingPickerOrSending() {
        val fixture = Fixture(modelPickerChecks = true)
        val visible = mutableStateOf(true)
        val amoled = mutableStateOf(false)
        val default = label(R.string.chat_default_variant)
        val reasonerLevel = "chat-model-variant:fixture/reasoner"
        val highOption = "chat-model-variant-option:fixture/reasoner/high"
        fun expectSelection(model: String, variant: String?) {
            compose.waitForIdle()
            val state = fixture.vm.uiState.value
            assertEquals("Selected model", model, state.selectedModelId)
            assertEquals("Selected reasoning level", variant, state.selectedVariant)
        }
        try {
            fixture.start()
            configureComposerActivity()
            compose.setContent {
                val connected by fixture.connections.connectedServerIdsFor(fixture.conn).collectAsState()
                OpenCodeTheme(darkTheme = amoled.value, dynamicColor = false, amoledDark = amoled.value) {
                    if (visible.value) ChatRoute(
                        onNavigateBack = {},
                        isServerConnected = fixture.server.id in connected,
                        onConnectServer = fixture::connectSse,
                        viewModel = fixture.vm,
                    )
                }
            }
            compose.onNodeWithText(label(R.string.connect)).performClick()
            fixture.awaitReady { it.selectedModelId == "controlled" }
            compose.onNodeWithText(default).assertDoesNotExist()
            composer().performTouchInput { click() }
            compose.onNodeWithText("Controlled fixture").performClick()
            compose.onNodeWithText("Reasoner fixture").assertIsDisplayed()
            val controlledInPicker = hasText("Controlled fixture") and hasAnyAncestor(isDialog())
            val search = compose.onNodeWithContentDescription(label(R.string.server_settings_search_placeholder))
            search.performTextReplacement("REASONER")
            search.performImeAction()
            compose.onNode(controlledInPicker).assertDoesNotExist()
            compose.onNodeWithText("Reasoner fixture").assertIsDisplayed()
            compose.onNodeWithContentDescription(label(R.string.chat_clear)).performClick()
            compose.onNode(controlledInPicker).assertIsDisplayed()
            compose.onNodeWithTag("chat-model-variant:fixture/plain").assertDoesNotExist()
            captureUi("reasoning-model-picker-light.png", "captureReasoningUi")
            compose.runOnIdle { amoled.value = true }
            compose.onNodeWithTag(reasonerLevel).performTouchInput { click() }
            compose.onNodeWithText("Low").assertDoesNotExist()
            captureUi("reasoning-model-picker-amoled.png", "captureReasoningUi")
            compose.onNodeWithTag(highOption).performClick()
            expectSelection("reasoner", "high")
            compose.onNodeWithTag(reasonerLevel).assertIsDisplayed()
            compose.onNodeWithTag(highOption).assertDoesNotExist()

            compose.onNodeWithTag(reasonerLevel).performClick()
            compose.onNodeWithTag(highOption).assertIsSelected()
            // The other model's row also says Default. Identify the option by its popup root.
            compose.onNode(hasText(default) and hasAnyAncestor(isPopup())).performClick()
            expectSelection("reasoner", null)
            compose.onNodeWithTag(reasonerLevel).performClick()
            compose.onNodeWithTag(highOption).performClick()
            expectSelection("reasoner", "high")
            assertTrue(fixture.peer.requests.none { it.method == "POST" })

            compose.onNode(hasText("Reasoner fixture") and hasAnyAncestor(isDialog())).performClick()
            compose.onNodeWithTag(reasonerLevel).assertDoesNotExist()
            expectSelection("reasoner", "high")
            composer().performTextReplacement(PROMPT)
            val replaced = hasSetTextAction() and SemanticsMatcher.expectValue(
                SemanticsProperties.EditableText, AnnotatedString(PROMPT),
            )
            compose.waitUntil(TIMEOUT_MS) {
                fixture.vm.draftText.value == PROMPT && compose.onAllNodes(replaced).fetchSemanticsNodes().size == 1
            }
            compose.onNodeWithContentDescription(label(R.string.chat_send)).performClick()
            compose.waitUntil(TIMEOUT_MS) { fixture.promptWrites() == 1 }
            val change = fixture.peer.requests.single { it.method == "POST" && it.uri.path == "$SESSION_PATH/model" }
            val model = fixture.json.parseToJsonElement(change.body).jsonObject.getValue("model").jsonObject
            assertEquals("fixture", model.getValue("providerID").jsonPrimitive.content)
            assertEquals("reasoner", model.getValue("id").jsonPrimitive.content)
            assertEquals("high", model.getValue("variant").jsonPrimitive.content)
        } finally {
            try {
                compose.runOnIdle { visible.value = false }
                compose.waitForIdle()
            } finally { fixture.close() }
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun nativeQuoteSelectionSendsStructuredContextAndRetainsDraftOnRejection() {
        val fixture = Fixture()
        val visible = mutableStateOf(true)
        val displayed = "Prefix fixable suffix."
        val quoteText = "fixable"
        val comment = "Check this path"
        var phase = "load the quote source"
        var failure: AssertionError? = null
        try {
            fixture.peer.seedQuoteSource("Prefix **fixable** suffix.")
            fixture.start()
            configureComposerActivity()
            compose.setContent {
                val connected by fixture.connections.connectedServerIdsFor(fixture.conn).collectAsState()
                OpenCodeTheme(darkTheme = false, dynamicColor = false) {
                    if (visible.value) ChatRoute(
                        onNavigateBack = {},
                        isServerConnected = fixture.server.id in connected,
                        onConnectServer = fixture::connectSse,
                        viewModel = fixture.vm,
                    )
                }
            }
            compose.onNodeWithText(label(R.string.connect)).performClick()
            fixture.awaitReady()
            phase = "select and quote assistant text"
            NativeSelectionToolbar().let { toolbar ->
                val source = compose.onNodeWithText(displayed)
                val layouts = mutableListOf<TextLayoutResult>()
                source.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                source.performTouchInput { down(layouts.single().getBoundingBox(displayed.indexOf(quoteText) + 2).center) }
                val hold = ViewConfiguration.getLongPressTimeout().toLong() + 180
                SystemClock.sleep(hold)
                source.performTouchInput { advanceEventTime(hold); up() }
                val quoteAction = label(R.string.chat_quote_action)
                compose.waitUntil(TIMEOUT_MS) { toolbar.find(quoteAction) != null }
                assertTrue(requireNotNull(toolbar.find(quoteAction)).click())
            }
            compose.waitUntil(TIMEOUT_MS) { fixture.vm.draftQuotes.value.singleOrNull()?.text == quoteText }
            composer().assertTextEquals(SAVED_DRAFT)
            phase = "save the per-quote comment"
            compose.onNodeWithText(label(R.string.chat_quote_add_comment)).performClick()
            compose.onNodeWithTag("chat-quote-comment-field").performTextReplacement(comment)
            compose.onNodeWithText(label(R.string.server_save)).performClick()
            val draft = requireNotNull(fixture.persistedDraft())
            assertEquals(comment, draft.quotes.single().comment)
            assertEquals(SAVED_DRAFT, draft.text)
            phase = "reopen the composer and wait for send readiness"
            compose.runOnIdle { visible.value = false }
            compose.waitForIdle()
            compose.runOnIdle { visible.value = true }
            compose.onNodeWithText(comment).assertIsDisplayed()
            composer().assertTextEquals(SAVED_DRAFT)
            fixture.awaitReady()

            phase = "send and receive explicit rejection"
            fixture.peer.rejectNextPrompt()
            compose.onNodeWithContentDescription(label(R.string.chat_send)).performClick()
            fixture.awaitState { fixture.promptWrites() == 1 && !it.isSending && it.error != null }
            assertEquals(draft, fixture.persistedDraft())
            compose.onNodeWithText(comment).assertIsDisplayed()
            composer().assertTextEquals(SAVED_DRAFT)

            phase = "resend the retained draft and observe V2 admission"
            compose.onNodeWithContentDescription(label(R.string.chat_send)).performClick()
            fixture.awaitAdmission()
            fixture.peer.startAnswer()
            compose.waitUntil(TIMEOUT_MS) { fixture.vm.draftQuotes.value.isEmpty() && fixture.vm.draftText.value.isEmpty() }
            val request = fixture.peer.requests.last { it.method == "POST" && it.uri.path == "$SESSION_PATH/prompt" }
            val body = fixture.json.parseToJsonElement(request.body).jsonObject
            val posted = body.getValue("metadata").jsonObject
            assertEquals(SAVED_DRAFT, posted.getValue("displayText").jsonPrimitive.content)
            val quote = (posted.getValue("comments") as kotlinx.serialization.json.JsonArray).single().jsonObject
            assertEquals("quote", quote.getValue("type").jsonPrimitive.content)
            assertEquals(quoteText, quote.getValue("text").jsonPrimitive.content)
            assertEquals(comment, quote.getValue("comment").jsonPrimitive.content)
            assertTrue(body.getValue("text").jsonPrimitive.content.contains("\n> $quoteText\n\n"))
            assertEquals(2, fixture.promptWrites())
            phase = "render the authoritative quote metadata"
            compose.waitUntil(TIMEOUT_MS) {
                fixture.peer.historyResponses.any { comment in it } &&
                    compose.onAllNodesWithText(comment).fetchSemanticsNodes().size == 1
            }
            compose.onNodeWithText(comment).assertIsDisplayed()
        } catch (error: Throwable) {
            throw AssertionError(
                "Native quote fixture failed while trying to $phase (${fixture.promptWrites()} prompt requests)", error,
            ).also { failure = it }
        } finally {
            try {
                try {
                    compose.runOnIdle { visible.value = false }
                    compose.waitForIdle()
                } finally { fixture.close() }
            } catch (cleanup: Throwable) {
                failure?.addSuppressed(cleanup) ?: throw cleanup
            }
        }
    }

    @Test
    fun upstreamReviewAndHeightMatchedUserTextReceiveWindowTouchAtBothFooters() {
        val review = InstrumentationRegistry.getInstrumentation().context.assets.open("chat/review.txt")
            .bufferedReader(Charsets.UTF_8).use { it.readText() }
        val active = mutableStateOf<Fixture?>(null)
        val clipboard = FooterClipboard()
        compose.activityRule.scenario.onActivity {
            it.enableEdgeToEdge()
            it.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        compose.setContent {
            active.value?.let { fixture ->
                key(fixture.server.id) {
                    val connected by fixture.connections.connectedServerIdsFor(fixture.conn).collectAsState()
                    OpenCodeTheme(darkTheme = false, dynamicColor = false) {
                        // Observe exactly what Copy writes without a system clipboard overlay covering the next run.
                        CompositionLocalProvider(LocalClipboardManager provides clipboard) {
                            ChatRoute(
                                onNavigateBack = {},
                                isServerConnected = fixture.server.id in connected,
                                onConnectServer = fixture::connectSse,
                                viewModel = fixture.vm,
                            )
                        }
                    }
                }
            }
        }

        fun <T> inChat(text: String, probe: () -> T): T {
            val fixture = Fixture()
            try {
                fixture.peer.seedFooterTestInput(text)
                fixture.start()
                compose.runOnIdle { active.value = fixture }
                compose.onNodeWithText(label(R.string.connect)).performSemanticsAction(SemanticsActions.OnClick)
                fixture.awaitReady { it.hasText(FOOTER_TEST_ID, text) }
                assertTrue("Probe must load the text from V2 REST history", fixture.historyReads() > 0)
                return probe().also {
                    assertFalse("Opening/canceling Revert must not write to the server",
                        fixture.peer.requests.any { it.method == "POST" })
                }
            } finally {
                try {
                    compose.runOnIdle { active.value = null }
                    compose.waitForIdle()
                } finally {
                    fixture.close()
                }
            }
        }

        val reviewResult = inChat(review) {
            probeFooter("upstream review", review, REVIEW_TAIL, footerGeometry(REVIEW_TAIL), clipboard)
        }
        // Use ordinary, naturally wrapping prose, not fake spacer height or a markdown copy.
        // Calibrate against the actual renderer at this window width, density and font scale.
        val target = reviewResult.geometry
        var sentenceCount = (target.height / target.lineHeight).roundToInt().coerceAtLeast(1)
        var control: FooterProbe? = null
        val tried = mutableMapOf<Int, Int>()
        while (control == null && tried.size < 4 && sentenceCount !in tried) {
            val text = buildString {
                repeat(sentenceCount) { append(CONTROL_SENTENCES[it % CONTROL_SENTENCES.size]).append(' ') }
                append(CONTROL_TAIL)
            }
            inChat(text) {
                val bounds = footerGeometry(CONTROL_TAIL)
                tried[sentenceCount] = bounds.height
                val difference = abs(bounds.height - target.height)
                if (difference <= target.lineHeight) {
                    assertEquals("Both messages must use the same available bubble width", target.width, bounds.width)
                    assertEquals("Both messages must use the same window height", target.windowHeight, bounds.windowHeight)
                    assertTrue(
                        "Footer positions must match in the two otherwise identical viewports: $target vs $bounds",
                        (bounds.revert - target.revert).getDistance() <= target.positionTolerance &&
                            (bounds.copy - target.copy).getDistance() <= target.positionTolerance,
                    )
                    control = probeFooter("height-matched ordinary text", text, CONTROL_TAIL, bounds, clipboard)
                } else {
                    val estimate = (sentenceCount * target.height.toFloat() / bounds.height).roundToInt()
                    val direction = if (bounds.height < target.height) 1 else -1
                    sentenceCount = (if (estimate == sentenceCount) estimate + direction else estimate)
                        .coerceIn(1, 1024)
                }
            }
        }
        val controlResult = control ?: throw AssertionError(
            "Could not match ordinary text to within one rendered body line: target=$target; sentences→height=$tried; " +
                "review outcomes=$reviewResult",
        )
        assertTrue(
            "Both native taps must reach the intended footer. SDK ${Build.VERSION.SDK_INT}: " +
                "review=$reviewResult; ordinary=$controlResult",
            reviewResult.passed && controlResult.passed,
        )
    }

    private fun footerGeometry(tail: String): FooterGeometry {
        val marker = compose.onNodeWithText(tail, substring = true, useUnmergedTree = true)
        compose.waitUntil(TIMEOUT_MS) { marker.isDisplayed() }
        val text = marker.fetchSemanticsNode()
        val reverts = footerIcons(R.string.chat_revert)
        val copies = footerIcons(R.string.chat_copy)
        return compose.runOnIdle {
            val textParents = parentsOf(text).toList()

            fun closest(icons: List<SemanticsNode>): Pair<SemanticsNode, LayoutInfo> =
                textParents.firstNotNullOfOrNull { ancestor ->
                    icons.filter { icon ->
                        parentsOf(icon).any { it === ancestor }
                    }.singleOrNull()?.let { it to ancestor }
                } ?: throw AssertionError("Could not identify a unique footer for '$tail'")

            // Match to the tail's layout ancestors, not the last semantics node in the LazyColumn.
            val (revert, bubble) = closest(reverts)
            val (copy, copyBubble) = closest(copies)
            assertTrue("Copy and Revert must belong to the same message as '$tail'", copyBubble === bubble)
            val decor = compose.activity.window.decorView
            val visible = Rect().also { decor.getWindowVisibleDisplayFrame(it) }
            fun iconCenter(icon: SemanticsNode): Offset {
                val coordinates = icon.layoutInfo.coordinates
                val center = Offset(coordinates.size.width / 2f, coordinates.size.height / 2f)
                val point = coordinates.localToScreen(center)
                assertTrue("Icon center for '$tail' must be on screen: $point outside $visible",
                    visible.contains(point.x.toInt(), point.y.toInt()))
                assertTrue("Icon must be below the laid-out content for '$tail'",
                    coordinates.localToWindow(center).y >= text.boundsInWindow.bottom)
                return point
            }
            with(bubble.density) {
                FooterGeometry(
                    height = bubble.height,
                    width = bubble.width,
                    windowHeight = decor.height,
                    lineHeight = conversationBodyMetrics("medium").second.toPx(),
                    positionTolerance = 2.dp.toPx(),
                    revert = iconCenter(revert),
                    copy = iconCenter(copy),
                )
            }
        }
    }

    private fun footerIcons(id: Int) =
        compose.onAllNodesWithContentDescription(label(id), useUnmergedTree = true).fetchSemanticsNodes()

    private fun parentsOf(node: SemanticsNode) = generateSequence(node.layoutInfo) { it.parentInfo }

    private fun probeFooter(
        name: String,
        text: String,
        tail: String,
        bounds: FooterGeometry,
        clipboard: FooterClipboard,
    ): FooterProbe {
        assertTrue("$name must be a single bubble taller than the viewport: $bounds", bounds.height > bounds.windowHeight)
        compose.runOnIdle { clipboard.writes.clear() }
        val confirmation = compose.onNodeWithText(label(R.string.chat_revert_title))
        confirmation.assertDoesNotExist()
        nativeTap(bounds.revert)
        val opened = confirmation.isDisplayed()
        val noCopyOnRevert = compose.runOnIdle { clipboard.writes.isEmpty() }
        if (opened) {
            compose.onNodeWithText(label(R.string.cancel)).performSemanticsAction(SemanticsActions.OnClick)
            compose.waitUntil(TIMEOUT_MS) { compose.runOnUiThread { compose.activity.hasWindowFocus() } }
        }
        compose.runOnIdle { clipboard.writes.clear() }
        nativeTap(footerGeometry(tail).copy)
        val exactCopy = compose.runOnIdle { clipboard.writes.size == 1 && clipboard.writes.single().text == text }
        val copied = exactCopy && compose.onNodeWithText(label(R.string.chat_copied_clipboard)).isDisplayed() &&
            !confirmation.isDisplayed()
        return FooterProbe(bounds, opened, copiedOnRevert = !noCopyOnRevert, copiedExactlyOnce = copied).also {
            val metrics = compose.activity.resources.displayMetrics
            Log.i("ChatFooterTouchTest", "$name sdk=${Build.VERSION.SDK_INT} dpi=${metrics.densityDpi} " +
                "fontScale=${compose.activity.resources.configuration.fontScale}: $it")
        }
    }

    private fun nativeTap(point: Offset) {
        // Compose 1.7.6 performTouchInput dispatches directly to AndroidComposeView.
        // Inject screen coordinates through Android's window/input dispatcher instead.
        val input = InstrumentationRegistry.getInstrumentation().uiAutomation
        val downTime = SystemClock.uptimeMillis()
        val finger = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER }
        val contact = MotionEvent.PointerCoords().apply { x = point.x; y = point.y; size = 0.08f }
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            contact.pressure = if (action == MotionEvent.ACTION_DOWN) 1f else 0f
            val event = MotionEvent.obtain(
                downTime, SystemClock.uptimeMillis(), action, 1, arrayOf(finger), arrayOf(contact),
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
            )
            try {
                assertTrue("Android could not inject action $action at $point", input.injectInputEvent(event, true))
            } finally {
                event.recycle()
            }
            if (action == MotionEvent.ACTION_DOWN) SystemClock.sleep(40) // A short finger contact, not a long press.
        }
        compose.waitForIdle()
    }

    private class FooterClipboard : ClipboardManager {
        val writes = mutableListOf<AnnotatedString>()
        override fun getText() = writes.lastOrNull()
        override fun setText(annotatedString: AnnotatedString) {
            writes += annotatedString
        }
    }

    private data class FooterProbe(
        val geometry: FooterGeometry,
        val revertOpened: Boolean,
        val copiedOnRevert: Boolean,
        val copiedExactlyOnce: Boolean,
    ) {
        val passed get() = revertOpened && !copiedOnRevert && copiedExactlyOnce
    }

    private data class FooterGeometry(
        val height: Int,
        val width: Int,
        val windowHeight: Int,
        val lineHeight: Float,
        val positionTolerance: Float,
        val revert: Offset,
        val copy: Offset,
    )

    @Test
    fun pendingStatusAppearsOncePerMessageAndTargetsOnlyItsLiveInboxItem() {
        val fixture = Fixture()
        val visible = mutableStateOf(true)
        val queuedText = "Review the pending build summary when the current run finishes."
        val steerText = "Include the API changes in the summary for this run."
        val queue = PendingInboxDelivery.QUEUE
        val steer = PendingInboxDelivery.STEER
        try {
            fixture.start()
            fixture.peer.seedRestQueue(queuedText)
            compose.activityRule.scenario.onActivity { it.enableEdgeToEdge() }
            compose.setContent {
                val connected by fixture.connections.connectedServerIdsFor(fixture.conn).collectAsState()
                OpenCodeTheme(darkTheme = false, dynamicColor = false) {
                    if (visible.value) ChatRoute(
                        onNavigateBack = {},
                        isServerConnected = fixture.server.id in connected,
                        onConnectServer = fixture::connectSse,
                        viewModel = fixture.vm,
                    )
                }
            }
            compose.onNodeWithText(label(R.string.connect)).performClick()
            fixture.awaitReady { state ->
                state.messages.any { it.message.id == REST_QUEUE_ID && it.pendingInboxDelivery == queue }
            }
            fixture.peer.emitExternalSteer(steerText)
            fixture.awaitState { state ->
                state.sessionStatus is SessionStatus.Busy &&
                    state.messages.any { it.message.id == SSE_QUEUE_ID && it.pendingInboxDelivery == steer }
            }
            awaitDisplayedText(steerText)
            compose.onNodeWithText(queuedText).assertIsDisplayed()
            assertEquals(1, compose.onAllNodesWithText(queuedText).fetchSemanticsNodes().size)
            assertEquals(1, compose.onAllNodesWithText(steerText).fetchSemanticsNodes().size)
            compose.onNodeWithText(compose.activity.getString(R.string.chat_inbox_title, 2)).assertDoesNotExist()
            compose.onNodeWithText(label(R.string.chat_tool_thinking)).assertIsDisplayed()
            capturePendingUi("timeline")

            compose.onNodeWithText(label(R.string.chat_inbox_queue)).performClick()
            compose.onNodeWithText(label(R.string.chat_inbox_send_to_current_run)).assertIsDisplayed()
            compose.onNodeWithText(label(R.string.chat_inbox_cancel)).assertIsDisplayed()
            capturePendingUi("menu")
            compose.onNodeWithText(label(R.string.chat_inbox_send_to_current_run)).performClick()
            compose.waitForIdle()
            assertTrue(fixture.peer.externalQueueMutation.await(5, TimeUnit.SECONDS))
            compose.onNodeWithText(label(R.string.chat_inbox_queue)).assertIsNotEnabled()
            compose.runOnIdle { fixture.vm.updateInboxItem(REST_QUEUE_ID, queue, cancel = true) { } }
            assertTrue(fixture.peer.requests.none { it.method == "DELETE" })
            fixture.peer.releaseQueueMutation()
            fixture.awaitState { state ->
                state.messages.count { it.pendingInboxDelivery == steer } == 2
            }
            compose.waitUntil(TIMEOUT_MS) { fixture.vm.inboxActions.value.isEmpty() }
            compose.runOnIdle { fixture.vm.updateInboxItem(REST_QUEUE_ID, queue, cancel = false) { } }
            assertEquals(1, fixture.peer.requests.count { it.method == "PATCH" })

            // The two messages now have identical labels, but the lower one's menu must use its own ID.
            compose.onAllNodesWithText(label(R.string.chat_inbox_current_run))[1].performClick()
            compose.onNodeWithText(label(R.string.chat_inbox_move_to_queue)).assertIsDisplayed()
            compose.onNodeWithText(label(R.string.chat_inbox_cancel)).performClick()
            compose.waitForIdle() // The shared dropdown dispatches after its exit animation.
            fixture.awaitState { state -> state.messages.none { it.message.id == SSE_QUEUE_ID } }
            compose.onNodeWithText(steerText).assertDoesNotExist()
            compose.onNodeWithText(queuedText).assertIsDisplayed()
            assertEquals("$SESSION_PATH/inbox/$SSE_QUEUE_ID", fixture.peer.requests.single { it.method == "DELETE" }.uri.path)
            compose.runOnIdle { fixture.vm.updateInboxItem(SSE_QUEUE_ID, steer, cancel = true) { } }
            assertEquals(1, fixture.peer.requests.count { it.method == "DELETE" })

            compose.onNodeWithText(label(R.string.chat_inbox_current_run)).performClick()
            fixture.peer.dropSse()
            fixture.awaitTransportClosed()
            compose.onNodeWithText(label(R.string.chat_inbox_current_run)).assertIsNotEnabled()
            compose.onNodeWithText(label(R.string.chat_inbox_cancel)).assertDoesNotExist()
            compose.runOnIdle { fixture.vm.updateInboxItem(REST_QUEUE_ID, steer, cancel = true) { } }
            assertEquals(1, fixture.peer.requests.count { it.method == "DELETE" })
            fixture.assertHealthy()
        } finally {
            fixture.peer.releaseQueueMutation()
            try {
                compose.runOnIdle { visible.value = false }
                compose.waitForIdle()
            } finally { fixture.close() }
        }
    }

    private fun capturePendingUi(name: String) {
        captureUi("inline-inbox-$name.png", "capturePendingUi")
    }

    private fun captureUi(filename: String, flag: String, awaitBlackBackground: Boolean = false) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        if (InstrumentationRegistry.getArguments().getString(flag) != "true") return
        compose.waitForIdle()
        if (awaitBlackBackground) {
            compose.waitUntil(TIMEOUT_MS) {
                val frame = instrumentation.uiAutomation.takeScreenshot() ?: return@waitUntil false
                try {
                    frame.getPixel(frame.width / 2, frame.height / 3) == android.graphics.Color.BLACK
                } finally {
                    frame.recycle()
                }
            }
        }
        val image = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(instrumentation.targetContext.cacheDir, filename).outputStream().use {
                check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            image.recycle()
        }
    }

    @Test
    fun coldChatSwitchRestoreAndReconnectKeepsAnchorAndUsesOnlyCurrentWebCallback() {
        val anchor = ChatViewSnapshot(itemKey = "u_msg_timeline_4", offset = 13, following = false)
        val primary = Fixture(initialDraft = "", seedCachedSession = false, initialView = anchor)
        val other = Fixture(initialDraft = "Draft in other profile")
        val selected = mutableStateOf<Fixture?>(primary)
        val callbackRevision = mutableStateOf(0)
        val callbacks = CopyOnWriteArrayList<Triple<String, Int, String>>()
        val skeleton = compose.onNodeWithTag("chat-history-skeleton")
        val refresh = compose.onNodeWithTag("chat-history-refresh")
        val offline = compose.onNodeWithText(label(R.string.chat_server_disconnected))
        val connect = compose.onNodeWithText(label(R.string.connect))
        val loadingText = compose.onNodeWithText(label(R.string.chat_history_loading), useUnmergedTree = true)
        val loadingStatus = compose.onNodeWithContentDescription(label(R.string.chat_history_loading))
        val anchorText = compose.onNodeWithText("Timeline checkpoint 4")
        // Compose 1.7.6 reports 500 * firstVisibleItemIndex + firstVisibleItemScrollOffset.
        // The initial history message and checkpoints 0–3 precede checkpoint 4.
        val anchorPosition = (5 * 500 + anchor.offset).toFloat()

        fun scrollPosition(): Float = compose.onNodeWithTag("chat-history-list")
            .fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()

        fun awaitRestoredAnchor() {
            compose.waitUntil("timeline checkpoint 4 at offset ${anchor.offset}px", TIMEOUT_MS) {
                anchorText.isDisplayed() && scrollPosition() == anchorPosition
            }
        }

        fun verifyWebCallback(fixture: Fixture, revision: Int) {
            val count = callbacks.size
            val path = checkNotNull(fixture.vm.currentSessionCopyState().webLink).path
            compose.onNodeWithContentDescription(label(R.string.more_options)).performClick()
            compose.onNodeWithText(label(R.string.menu_open_in_web)).performScrollTo().performClick()
            val inApp = compose.onNodeWithText(label(R.string.web_opening_in_app)).assertIsDisplayed()
            assertEquals("Opening the chooser must not navigate", count, callbacks.size)
            // Change the captured callback after the controller and chooser have both been created.
            compose.runOnIdle { callbackRevision.value = revision }
            inApp.performClick()
            compose.waitUntil(TIMEOUT_MS) { callbacks.size >= count + 1 }
            assertEquals(listOf(Triple(fixture.server.id, revision, path)), callbacks.drop(count))
        }

        try {
            primary.peer.seedTimeline(24)
            primary.start()
            other.start()
            configureComposerActivity()
            compose.setContent {
                OpenCodeTheme(darkTheme = false, dynamicColor = false) {
                    selected.value?.let { fixture ->
                        val connected by fixture.connections.connectedServerIdsFor(fixture.conn).collectAsState()
                        val connecting by fixture.connections.connectingServerIds.collectAsState()
                        val revision = callbackRevision.value
                        ChatRoute(
                            onNavigateBack = {},
                            isServerConnected = fixture.server.id in connected,
                            isServerConnecting = fixture.server.id in connecting,
                            onConnectServer = fixture::connectSse,
                            onOpenInWebView = { path -> callbacks += Triple(fixture.server.id, revision, path) },
                            viewModel = fixture.vm,
                        )
                    }
                }
            }

            offline.assertIsDisplayed()
            skeleton.assertDoesNotExist()
            compose.onNodeWithText(label(R.string.chat_empty)).assertDoesNotExist()
            assertTrue(primary.peer.requests.isEmpty())
            primary.peer.holdNextSseOpen().use { sse ->
                primary.peer.holdSessionMetadata().use { metadata ->
                    primary.peer.holdNextHistory().use { history ->
                        connect.performClick()
                        awaitRequest("cold SSE handshake before headers", sse)
                        compose.onAllNodesWithText(label(R.string.home_connecting)).assertCountEquals(1)
                        compose.onNodeWithText(label(R.string.home_connecting)).assertIsDisplayed()
                        skeleton.assertIsDisplayed()
                        compose.onNodeWithTag("chat-title-skeleton").assertIsDisplayed()
                        val bubbles = compose.onAllNodesWithTag("chat-history-skeleton-bubble")
                        val bubbleCount = bubbles.fetchSemanticsNodes().size
                        val beforeBannerRemoval = bubbles.fetchSemanticsNodes().map { it.boundsInRoot }
                        assertTrue("The connecting viewport should show several placeholders", bubbleCount >= 3)
                        val viewport = compose.onNodeWithTag("chat-history-skeleton-bubbles").getUnclippedBoundsInRoot()
                        val firstBubble = bubbles[0].getUnclippedBoundsInRoot()
                        val banner = compose.onNodeWithTag("chat-connection-banner").getUnclippedBoundsInRoot()
                        assertEquals("Start under the toolbar, behind the outgoing banner", banner.top, firstBubble.top)
                        assertTrue("Placeholders should vary in height and width",
                            beforeBannerRemoval.map { it.height.toInt() }.distinct().size >= 3 &&
                                beforeBannerRemoval.map { it.width.toInt() }.distinct().size >= 3)
                        val lastBubble = bubbles[bubbleCount - 1].getUnclippedBoundsInRoot()
                        assertTrue("Placeholders should reach the bottom of the chat viewport",
                            lastBubble.bottom >= viewport.bottom - 2.dp)
                        loadingText.assertDoesNotExist()
                        loadingStatus.assertDoesNotExist()
                        refresh.assertDoesNotExist()
                        connect.assertDoesNotExist()
                        captureUi("followup-chat-connecting-skeleton.png", "captureFollowupUi")
                        sse.close()
                        awaitRequest("cold session metadata", metadata)
                        skeleton.assertIsDisplayed()
                        assertColdHistoryLoadingStatus()
                        val afterBannerRemoval = bubbles.fetchSemanticsNodes().map { it.boundsInRoot }
                        assertEquals(beforeBannerRemoval.size, afterBannerRemoval.size)
                        assertTrue("Removing the connection banner must not move the cold skeleton",
                            beforeBannerRemoval.zip(afterBannerRemoval).all { (before, after) ->
                                historyBoundsNear(before, after)
                            })
                        offline.assertDoesNotExist()
                        refresh.assertDoesNotExist()
                        assertEquals("Metadata must precede history", 0, primary.historyReads())
                        captureUi("followup-chat-cold-skeleton.png", "captureFollowupUi")
                        metadata.close()
                        awaitRequest("first history page after cold metadata", history)
                        skeleton.assertIsDisplayed()
                        assertColdHistoryLoadingStatus()
                        compose.onNodeWithText(label(R.string.chat_empty)).assertDoesNotExist()
                    }
                }
            }
            primary.awaitReady()
            awaitRestoredAnchor()
            skeleton.assertDoesNotExist()
            loadingStatus.assertDoesNotExist()
            verifyWebCallback(primary, revision = 1)

            compose.runOnIdle { selected.value = other }
            offline.assertIsDisplayed()
            composer().assertTextEquals("Draft in other profile")
            connect.performClick()
            other.awaitReady()
            verifyWebCallback(other, revision = 2)
            assertTrue("The second saved profile must have a different WebView route", callbacks[0].third != callbacks[1].third)
            compose.runOnIdle {
                assertEquals(anchor, primary.viewSnapshot())
                primary.recreateViewModel()
                assertEquals(anchor, primary.vm.restoredView)
            }
            val historyBeforeRestoration = primary.historyReads()
            primary.peer.holdSessionMetadata().use { metadata ->
                compose.runOnIdle { selected.value = primary }
                awaitRequest("session metadata after restoring the route", metadata)
                awaitRestoredAnchor()
                refresh.assertIsDisplayed()
                skeleton.assertDoesNotExist()
                assertEquals("Restoration must still be waiting for metadata", historyBeforeRestoration, primary.historyReads())
                verifyWebCallback(primary, revision = 3)
            }
            primary.awaitReady()

            val historyReads = primary.historyReads()
            primary.peer.dropSse()
            primary.awaitTransportClosed()
            offline.assertIsDisplayed()
            connect.assertIsDisplayed()
            anchorText.assertIsDisplayed()
            skeleton.assertDoesNotExist()
            captureUi("followup-chat-offline-banner.png", "captureFollowupUi")
            primary.peer.holdNextSseOpen().use { sse ->
                primary.peer.holdSessionMetadata().use { metadata ->
                    connect.performClick()
                    awaitRequest("reconnect SSE handshake", sse)
                    compose.onAllNodesWithText(label(R.string.home_connecting)).assertCountEquals(1)
                    anchorText.assertIsDisplayed()
                    skeleton.assertDoesNotExist()
                    refresh.assertDoesNotExist()
                    assertEquals(anchorPosition, scrollPosition(), 0f)
                    captureUi("followup-chat-cached-reconnect.png", "captureFollowupUi")
                    sse.close()
                    awaitRequest("session metadata after reconnect", metadata)
                    offline.assertDoesNotExist()
                    anchorText.assertIsDisplayed()
                    refresh.assertIsDisplayed()
                    skeleton.assertDoesNotExist()
                    assertEquals(anchorPosition, scrollPosition(), 0f)
                    assertEquals("Reconnect must still be waiting for metadata", historyReads, primary.historyReads())
                }
            }
            primary.awaitReady()
            assertTrue(primary.historyReads() > historyReads)
            assertEquals(2, primary.peer.streamOpens.get())
            awaitRestoredAnchor()
            verifyWebCallback(primary, revision = 4)
            assertEquals(listOf(1, 2, 3, 4), callbacks.map { it.second })
            assertTrue((primary.peer.requests + other.peer.requests).none { it.method != "GET" })
        } finally {
            try {
                compose.runOnIdle { selected.value = null }
                compose.waitForIdle()
            } finally {
                try { primary.close() } finally { other.close() }
            }
        }
    }

    @Test
    fun coldHistoryMorphsToActualVisibleRowsBeforeRevealingContentAndDoesNotReplay() {
        val fixture = Fixture(initialDraft = "", seedCachedSession = false)
        val visible = mutableStateOf(true)
        val callbackRevision = mutableStateOf(0)
        val clipboard = FooterClipboard()
        val tallHistoryText = "Measured history footer " + "different-height content ".repeat(12).trimEnd()
        val tailKey = "u_$FOOTER_TEST_ID"
        val shortKey = "u_msg_timeline_35"
        val keys = listOf(shortKey, tailKey)
        val rows = keys.associateWith { compose.onNodeWithTag("chat-history-message:$it") }
        val shapes = keys.associateWith { compose.onNodeWithTag("chat-history-placeholder:$it") }
        val texts = mapOf(
            shortKey to compose.onNodeWithText("Timeline checkpoint 35", useUnmergedTree = true),
            tailKey to compose.onNodeWithText(tallHistoryText, useUnmergedTree = true),
        )
        val measured = compose.onNodeWithTag("chat-history-measured")
        val generic = compose.onNodeWithTag("chat-history-skeleton")
        val slots = compose.onAllNodes(
            SemanticsMatcher("history overlay slot") {
                it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("chat-history-slot:") == true
            },
            useUnmergedTree = true,
        )
        val listTag = hasTestTag("chat-history-list")
        val timeline = compose.onNode(listTag)
        val historyActions = compose.onAllNodes(
            (listTag or hasAnyAncestor(listTag)) and (
                SemanticsMatcher.keyIsDefined(SemanticsActions.OnClick) or
                    SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick) or
                    SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollBy)
                ),
            useUnmergedTree = false,
        )
        val copyMatcher = hasContentDescription(label(R.string.chat_copy)) and
            hasAnyAncestor(hasTestTag("chat-history-message:$tailKey"))
        val drawnCopy = compose.onNode(copyMatcher, useUnmergedTree = true)
        val accessibleCopy = compose.onNode(copyMatcher)

        fun nextFrame() {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
        }

        fun slotBounds() = slots.fetchSemanticsNodes().associate {
            it.config[SemanticsProperties.TestTag] to it.boundsInRoot
        }

        fun assertRedacted() {
            texts.values.forEach { assertFalse(it.isDisplayed()) }
            assertFalse(drawnCopy.isDisplayed())
            accessibleCopy.assertDoesNotExist()
            historyActions.assertCountEquals(0)
        }

        fun assertBottom() {
            val range = timeline.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
            assertEquals("The existing bottom anchor must be preserved", range.maxValue(), range.value(), 0f)
        }

        try {
            fixture.peer.seedTimeline(36)
            fixture.peer.seedFooterTestInput(tallHistoryText)
            fixture.start()
            compose.setContent {
                val connected by fixture.connections.connectedServerIdsFor(fixture.conn).collectAsState()
                val connecting by fixture.connections.connectingServerIds.collectAsState()
                val revision = callbackRevision.value
                OpenCodeTheme(darkTheme = false, dynamicColor = false) {
                    CompositionLocalProvider(LocalClipboardManager provides clipboard) {
                        if (visible.value) ChatRoute(
                            onNavigateBack = {},
                            onOpenInWebView = { error("Unexpected navigation at revision $revision") },
                            isServerConnected = fixture.server.id in connected,
                            isServerConnecting = fixture.server.id in connecting,
                            onConnectServer = fixture::connectSse,
                            viewModel = fixture.vm,
                        )
                    }
                }
            }

            val lastLoadingFrame = fixture.peer.holdNextHistory().use { history ->
                compose.onNodeWithText(label(R.string.connect)).performClick()
                awaitRequest("initial history for morph", history)
                compose.mainClock.autoAdvance = false
                nextFrame()
                generic.assertIsDisplayed()
                assertColdHistoryLoadingStatus()
                measured.assertDoesNotExist()
                assertRedacted()
                slotBounds().also { frame ->
                    assertTrue("Expected multiple on-screen loading shapes: $frame",
                        frame.size >= keys.size && frame.values.all { it.width > 0f && it.height > 0f })
                }
            }
            fixture.awaitReady { it.hasText(FOOTER_TEST_ID, tallHistoryText) }

            // The REST reply is real, but it can't advance the manually driven Compose clock.
            // Inspect *every* presented frame up to the handoff, including pre-measure frames.
            val deadline = compose.mainClock.currentTime + 3_000L
            while (!measured.isDisplayed() && compose.mainClock.currentTime < deadline) {
                generic.assertIsDisplayed()
                val current = slotBounds()
                assertTrue("The loading shapes changed before the morph: $lastLoadingFrame -> $current",
                    lastLoadingFrame.keys == current.keys && lastLoadingFrame.all { (id, original) ->
                        historyBoundsNear(original, current.getValue(id))
                    })
                assertRedacted()
                nextFrame()
            }
            measured.assertIsDisplayed()
            generic.assertDoesNotExist()
            assertRedacted()
            val handedOffSlots = slotBounds()
            lastLoadingFrame.forEach { (id, original) ->
                val first = handedOffSlots[id]
                assertTrue("$id jumped or disappeared when morphing began: $original -> $first",
                    first != null && historyBoundsNear(original, first))
            }
            val unmatchedSources = lastLoadingFrame.values.toMutableList()
            val firstMorphFrame = shapes.mapValues { (key, shape) ->
                val first = shape.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                val index = unmatchedSources.indexOfFirst { historyBoundsNear(it, first) }
                assertTrue("$key appeared at $first rather than its on-screen source in $unmatchedSources",
                    index >= 0)
                unmatchedSources.removeAt(index)
                first
            }
            val measuredRows = rows.mapValues { (_, row) -> row.fetchSemanticsNode().boundsInRoot }
            assertTrue("Fixture must measure two actual rows of different heights: $measuredRows",
                measuredRows.getValue(shortKey).height > 0f &&
                    measuredRows.getValue(tailKey).height > measuredRows.getValue(shortKey).height + 2f)
            assertBottom()

            var previous = firstMorphFrame
            var stretched = false
            var capturedGrowth = false
            var settledBeforeContent = false
            var firstTextBounds: Map<String, ComposeRect>? = null

            while (measured.isDisplayed() && compose.mainClock.currentTime < deadline) {
                val current = shapes.mapValues { (_, shape) ->
                    shape.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                }
                keys.forEach { key ->
                    val from = firstMorphFrame.getValue(key)
                    val to = measuredRows.getValue(key)
                    val shape = current.getValue(key)
                    assertHistoryShapeProgress(key, from, previous.getValue(key), shape, to)
                    if (abs(shape.width - from.width) > 1f && !historyBoundsNear(shape, to)) stretched = true
                    val row = rows.getValue(key).fetchSemanticsNode().boundsInRoot
                    assertTrue("$key moved under its reveal: $to -> $row", historyBoundsNear(to, row))
                }
                previous = current
                if (stretched && !capturedGrowth &&
                    keys.all { !historyBoundsNear(current.getValue(it), measuredRows.getValue(it)) }) {
                    captureUi("chat-history-neighbour-growth.png", "captureFollowupUi")
                    capturedGrowth = true
                }
                assertBottom()
                val atDestination = keys.all { historyBoundsNear(current.getValue(it), measuredRows.getValue(it)) }
                if (texts.values.none { it.isDisplayed() }) {
                    assertRedacted()
                    if (atDestination) settledBeforeContent = true
                } else {
                    assertTrue("Text appeared before both shapes had reached their rows",
                        settledBeforeContent && atDestination)
                    val currentTextBounds = texts.mapValues { (_, text) ->
                        text.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                    }
                    accessibleCopy.assertDoesNotExist()
                    if (firstTextBounds == null) {
                        firstTextBounds = currentTextBounds
                        val icon = drawnCopy.assertIsDisplayed().fetchSemanticsNode().layoutInfo.coordinates
                        // Children are laid out at the start of the dissolve, but the nearly invisible
                        // button must not receive Android window touches or expose an accessibility action.
                        nativeTap(compose.runOnIdle {
                            icon.localToScreen(Offset(icon.size.width / 2f, icon.size.height / 2f))
                        })
                        assertTrue("Touching Copy during the reveal must not copy", clipboard.writes.isEmpty())
                        compose.onNodeWithText(label(R.string.chat_copied_clipboard)).assertDoesNotExist()
                    }
                    currentTextBounds.forEach { (key, bounds) ->
                        assertTrue("$key text moved during the reveal",
                            historyBoundsNear(checkNotNull(firstTextBounds).getValue(key), bounds))
                    }
                }
                nextFrame()
            }

            measured.assertDoesNotExist()
            generic.assertDoesNotExist()
            assertTrue("No visible placeholder stretched in width before settling", stretched)
            val revealStart = checkNotNull(firstTextBounds) { "Text did not appear while the settled morph was still visible" }
            accessibleCopy.assertIsDisplayed().assert(SemanticsMatcher.keyIsDefined(SemanticsActions.OnClick))
            repeat(3) {
                keys.forEach { key ->
                    val row = rows.getValue(key).fetchSemanticsNode().boundsInRoot
                    val text = texts.getValue(key).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                    assertTrue("$key moved when the history overlay was removed",
                        historyBoundsNear(measuredRows.getValue(key), row) &&
                            historyBoundsNear(revealStart.getValue(key), text))
                }
                assertBottom()
                nextFrame()
            }
            compose.onNodeWithTag("chat-history-message:u_msg_cached").assertDoesNotExist()

            // Change a navigation callback and deliver a new message over SSE without a reload.
            compose.runOnIdle { callbackRevision.value++ }
            val pushedText = "New inbox entry after history was revealed"
            fixture.peer.emitExternalSteer(pushedText)
            fixture.awaitState { it.hasText(SSE_QUEUE_ID, pushedText) }
            repeat(6) {
                nextFrame()
                measured.assertDoesNotExist()
                generic.assertDoesNotExist()
            }
            compose.onNodeWithText(pushedText).assertIsDisplayed()
            assertTrue("The history reveal must not write to the server", fixture.peer.requests.all { it.method == "GET" })
        } finally {
            compose.mainClock.autoAdvance = true
            try {
                compose.runOnIdle { visible.value = false }
                compose.waitForIdle()
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun coldHistoryHandoffWaitsForSavedAnchorOnOlderPageWithoutShowingShellCardsOrLoadingText() {
        val anchor = ChatViewSnapshot(itemKey = "u_$SHELL_HISTORY_ANCHOR_ID", offset = 13, following = false)
        val fixture = Fixture(initialDraft = "", seedCachedSession = false, initialView = anchor)
        val visible = mutableStateOf(true)
        val config = Configuration(compose.activity.resources.configuration).apply {
            setLocale(Locale.forLanguageTag("ru"))
        }
        val russian = compose.activity.createConfigurationContext(config)
        // Keep the real Activity in the context chain for the production route.
        val localized = object : ContextWrapper(compose.activity) {
            override fun getResources() = russian.resources
        }
        val generic = compose.onNodeWithTag("chat-history-skeleton")
        val measured = compose.onNodeWithTag("chat-history-measured")
        val list = compose.onNodeWithTag("chat-history-list")
        val anchorText = compose.onNodeWithText(SHELL_HISTORY_ANCHOR_TEXT, useUnmergedTree = true)
        val cards = SHELL_CARD_TITLES.map { compose.onNodeWithText(it, useUnmergedTree = true) }
        val olderLoading = compose.onNodeWithText(
            russian.getString(R.string.chat_loading_earlier), useUnmergedTree = true,
        )
        // Compose 1.7.6 exposes index * 500 + offset. A single older row precedes this anchor.
        val savedScrollPosition = (500 + anchor.offset).toFloat()

        fun nextFrame() {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
        }

        fun assertAnchorPosition() {
            val range = list.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
            assertEquals("The handoff must preserve the saved item and offset", savedScrollPosition, range.value(), 0f)
            assertTrue("The saved position must not clamp to the bottom", range.value() < range.maxValue())
        }

        fun assertHistoryRedacted() {
            cards.forEachIndexed { index, card ->
                assertFalse("Shell card leaked before the dissolve: ${SHELL_CARD_TITLES[index]}", card.isDisplayed())
            }
            assertFalse("The older-loading row leaked over the skeleton", olderLoading.isDisplayed())
            assertFalse("The anchor text appeared before the dissolve", anchorText.isDisplayed())
        }

        try {
            fixture.peer.seedPagedShellHistory()
            fixture.start()
            assertEquals(anchor, fixture.vm.restoredView)
            configureComposerActivity()
            compose.setContent {
                val connected by fixture.connections.connectedServerIdsFor(fixture.conn).collectAsState()
                val connecting by fixture.connections.connectingServerIds.collectAsState()
                CompositionLocalProvider(LocalContext provides localized, LocalConfiguration provides config) {
                    OpenCodeTheme(darkTheme = true, dynamicColor = false, amoledDark = true) {
                        if (visible.value) ChatRoute(
                            onNavigateBack = {},
                            isServerConnected = fixture.server.id in connected,
                            isServerConnecting = fixture.server.id in connecting,
                            onConnectServer = fixture::connectSse,
                            viewModel = fixture.vm,
                        )
                    }
                }
            }

            fixture.peer.holdOlderShellHistory().use { older ->
                fixture.peer.holdNextHistory().use { first ->
                    fixture.peer.holdNextSseOpen().use { sse ->
                        compose.onNodeWithText(russian.getString(R.string.connect)).performClick()
                        awaitRequest("SSE open before shell history", sse)
                        compose.onNodeWithText(russian.getString(R.string.home_connecting)).assertIsDisplayed()
                        generic.assertIsDisplayed()
                    }
                    awaitRequest("first history page with shell cards", first)
                    compose.mainClock.autoAdvance = false
                    nextFrame()
                    generic.assertIsDisplayed()
                    assertColdHistoryLoadingStatus(russian.getString(R.string.chat_history_loading))
                    measured.assertDoesNotExist()

                    // The connection banner animates over the top row. Sample an interior row
                    // after the inset settles, while the server is still holding the first page.
                    compose.mainClock.advanceTimeBy(500)
                    compose.waitForIdle()
                    val source = compose.onAllNodesWithTag("chat-history-skeleton-bubble", useUnmergedTree = true)
                        .fetchSemanticsNodes().let { it[it.size / 2].boundsInRoot }
                    val viewport = generic.fetchSemanticsNode().boundsInRoot
                    val image = generic.captureToImage().asAndroidBitmap()
                    try {
                        val y = (source.center.y - viewport.top).roundToInt()
                        val x = (source.center.x - viewport.left).roundToInt()
                        val background = image.getPixel(2, y)
                        val fill = android.graphics.Color.red(image.getPixel(x, y))
                        val left = (source.left - viewport.left).roundToInt()
                        val edge = (left - 2..left + 2).maxOf {
                            android.graphics.Color.red(image.getPixel(it.coerceIn(0, image.width - 1), y))
                        }
                        assertEquals(android.graphics.Color.BLACK, background)
                        assertTrue("Expected a dim AMOLED fill and a distinct edge: $fill / $edge",
                            fill in 1..30 && edge > fill)
                    } finally {
                        image.recycle()
                    }
                }
                awaitRequest("older history cursor while restoring saved anchor", older)
                val firstPage = fixture.awaitState { state ->
                    state.isLoadingOlder && state.messages.any { it.message.id == SHELL_HISTORY_ASSISTANT_ID }
                }
                val assistant = firstPage.messages.single { it.message.id == SHELL_HISTORY_ASSISTANT_ID }
                assertEquals(SHELL_CARD_TITLES.size, assistant.parts.filterIsInstance<Part.Tool>().count { it.tool == "bash" })
                assertFalse("The saved anchor must not be part of page 1",
                    firstPage.messages.any { it.message.id == SHELL_HISTORY_ANCHOR_ID })
                assertEquals(2, fixture.historyReads())
                assertTrue(fixture.peer.requests.any {
                    it.uri.path == "$SESSION_PATH/message" &&
                        "cursor=$SHELL_HISTORY_CURSOR" in it.uri.rawQuery.orEmpty().split('&')
                })

                // Step through the banner inset animation while the older HTTP response is still
                // withheld. The first page is already loaded, but its cards and spinner must not draw.
                repeat(30) {
                    nextFrame()
                    generic.assertIsDisplayed()
                    measured.assertDoesNotExist()
                    list.assertIsDisplayed()
                    assertHistoryRedacted()
                }
            }

            fixture.awaitReady { !it.isLoadingOlder && it.hasText(SHELL_HISTORY_ANCHOR_ID, SHELL_HISTORY_ANCHOR_TEXT) }
            val deadline = compose.mainClock.currentTime + 3_000L
            while (!measured.isDisplayed() && compose.mainClock.currentTime < deadline) {
                generic.assertIsDisplayed()
                assertHistoryRedacted()
                nextFrame()
            }
            measured.assertIsDisplayed()
            generic.assertDoesNotExist()
            compose.onNodeWithTag("chat-history-placeholder:${anchor.itemKey}").assertIsDisplayed()
            compose.onNodeWithTag("chat-history-placeholder:t_$SHELL_HISTORY_ASSISTANT_ID").assertIsDisplayed()
            assertAnchorPosition()
            assertHistoryRedacted()

            var sawDissolve = false
            while (measured.isDisplayed() && compose.mainClock.currentTime < deadline) {
                assertAnchorPosition()
                assertFalse(olderLoading.isDisplayed())
                if (anchorText.isDisplayed() && cards.first().isDisplayed()) sawDissolve = true
                nextFrame()
            }
            measured.assertDoesNotExist()
            generic.assertDoesNotExist()
            assertTrue("The anchor and its shell card should appear during the measured dissolve", sawDissolve)
            anchorText.assertIsDisplayed()
            cards.forEach { it.assertIsDisplayed() }
            olderLoading.assertDoesNotExist()
            assertAnchorPosition()
            assertEquals(2, fixture.historyReads())
            assertTrue("The history handoff must only read from the server", fixture.peer.requests.all { it.method == "GET" })
        } finally {
            compose.mainClock.autoAdvance = true
            try {
                compose.runOnIdle { visible.value = false }
                compose.waitForIdle()
            } finally {
                fixture.close()
            }
        }
    }

    private fun assertColdHistoryLoadingStatus(loading: String = label(R.string.chat_history_loading)) {
        compose.onNodeWithText(loading, useUnmergedTree = true).assertDoesNotExist()
        compose.onAllNodesWithContentDescription(loading).assertCountEquals(1)
        compose.onNodeWithContentDescription(loading)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo))
    }

    private fun historyBoundsNear(a: ComposeRect, b: ComposeRect): Boolean =
        a.historyEdges().zip(b.historyEdges()).all { (first, second) -> abs(first - second) <= 1f }

    private fun ComposeRect.historyEdges() = listOf(left, top, right, bottom)

    private fun assertHistoryShapeProgress(
        key: String,
        source: ComposeRect,
        previous: ComposeRect,
        current: ComposeRect,
        destination: ComposeRect,
    ) {
        val edges = listOf("left", "top", "right", "bottom")
        val sourceEdges = source.historyEdges()
        val previousEdges = previous.historyEdges()
        val destinationEdges = destination.historyEdges()
        current.historyEdges().forEachIndexed { index, next ->
            val start = sourceEdges[index]
            val prior = previousEdges[index]
            val end = destinationEdges[index]
            val inOrder = if (start <= end) next in (prior - 1f)..(end + 1f) else next in (end - 1f)..(prior + 1f)
            // Allow rounding, but not an edge that teleports over most of its entire trip in one frame.
            val continuous = abs(next - prior) <= maxOf(2f, abs(end - start) * 0.5f)
            assertTrue("$key ${edges[index]} jumped: source=$start, previous=$prior, next=$next, destination=$end",
                inOrder && continuous)
        }
    }

    @Test
    fun reducedMotionShowsColdHistoryWithoutMeasuredHandoff() {
        historyMotion.scaleFactor = 0f
        val fixture = Fixture(initialDraft = "", seedCachedSession = false)
        val visible = mutableStateOf(true)
        val generic = compose.onNodeWithTag("chat-history-skeleton")
        val measured = compose.onNodeWithTag("chat-history-measured")
        val message = compose.onNodeWithText(CACHED_TEXT)
        val loadingStatus = compose.onNodeWithContentDescription(label(R.string.chat_history_loading))
        try {
            fixture.start()
            compose.setContent {
                val connected by fixture.connections.connectedServerIdsFor(fixture.conn).collectAsState()
                MaterialTheme {
                    if (visible.value) ChatRoute(
                        onNavigateBack = {},
                        isServerConnected = fixture.server.id in connected,
                        onConnectServer = fixture::connectSse,
                        viewModel = fixture.vm,
                    )
                }
            }
            fixture.peer.holdNextHistory().use { history ->
                compose.onNodeWithText(label(R.string.connect)).performClick()
                awaitRequest("initial history with zero motion scale", history)
                generic.assertIsDisplayed()
                assertColdHistoryLoadingStatus()
                compose.mainClock.autoAdvance = false
            }
            fixture.awaitReady()
            repeat(4) {
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
                measured.assertDoesNotExist()
            }
            message.assertIsDisplayed()
            generic.assertDoesNotExist()
            loadingStatus.assertDoesNotExist()
        } finally {
            compose.mainClock.autoAdvance = true
            try {
                compose.runOnIdle { visible.value = false }
                compose.waitForIdle()
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun coldChatHistoryErrorOffersRetryAndSuccessfulEmptyIsNotASkeleton() {
        val fixture = Fixture(initialDraft = "", seedCachedSession = false)
        val visible = mutableStateOf(true)
        val skeleton = compose.onNodeWithTag("chat-history-skeleton")
        val retry = compose.onNodeWithText(label(R.string.retry))
        val empty = compose.onNodeWithText(label(R.string.chat_empty))
        val loadingStatus = compose.onNodeWithContentDescription(label(R.string.chat_history_loading))
        val exit = compose.onNodeWithTag("chat-history-empty-exit")
        val chat = compose.onNodeWithTag("sessionChat")
        fun pixelAt(point: Offset): Int {
            val position = point - chat.fetchSemanticsNode().boundsInRoot.topLeft
            val bitmap = chat.captureToImage().asAndroidBitmap()
            return try {
                android.graphics.Color.red(bitmap.getPixel(position.x.roundToInt(), position.y.roundToInt()))
            } finally { bitmap.recycle() }
        }
        try {
            fixture.peer.serveEmptyHistory()
            fixture.peer.failNextHistory()
            fixture.start()
            compose.setContent {
                val connected by fixture.connections.connectedServerIdsFor(fixture.conn).collectAsState()
                val connecting by fixture.connections.connectingServerIds.collectAsState()
                MaterialTheme {
                    if (visible.value) ChatRoute(
                        onNavigateBack = {},
                        isServerConnected = fixture.server.id in connected,
                        isServerConnecting = fixture.server.id in connecting,
                        onConnectServer = fixture::connectSse,
                        viewModel = fixture.vm,
                    )
                }
            }
            compose.onNodeWithText(label(R.string.connect)).performClick()
            // History failures are separate from general ChatUiState.error.
            compose.waitUntil("history Retry after the scripted HTTP 500", TIMEOUT_MS) { retry.isDisplayed() }
            assertTrue(fixture.vm.historyError.value.orEmpty().contains("HTTP 500"))
            assertFalse(fixture.vm.historyLoaded.value)
            assertEquals(1, fixture.historyReads())
            skeleton.assertDoesNotExist()
            loadingStatus.assertDoesNotExist()
            compose.onNodeWithTag("chat-history-measured").assertDoesNotExist()
            empty.assertDoesNotExist()
            val (probe, painted) = fixture.peer.holdNextHistory().use { history ->
                retry.performClick()
                awaitRequest("history retry", history)
                assertEquals(2, fixture.historyReads())
                skeleton.assertIsDisplayed()
                assertColdHistoryLoadingStatus()
                retry.assertDoesNotExist()
                empty.assertDoesNotExist()
                compose.mainClock.autoAdvance = false
                compose.mainClock.advanceTimeByFrame()
                val point = compose.onAllNodesWithTag("chat-history-skeleton-bubble", useUnmergedTree = true)
                    .fetchSemanticsNodes().first().boundsInRoot.center
                point to pixelAt(point)
            }
            fixture.awaitReady { it.messages.isEmpty() }
            assertNull(fixture.vm.historyError.value)
            compose.mainClock.advanceTimeBy(120)
            exit.assertIsDisplayed()
            empty.assertDoesNotExist()
            loadingStatus.assertDoesNotExist()
            val halfway = pixelAt(probe)
            captureUi("chat-empty-dissolve.png", "captureFollowupUi")
            compose.mainClock.advanceTimeBy(500)
            exit.assertDoesNotExist()
            empty.assertDoesNotExist()
            val blank = pixelAt(probe)
            captureUi("chat-empty-ready.png", "captureFollowupUi")
            assertTrue("Expected a fading placeholder ($painted -> $halfway -> $blank)",
                halfway > minOf(painted, blank) && halfway < maxOf(painted, blank))
            skeleton.assertDoesNotExist()
            loadingStatus.assertDoesNotExist()
            compose.onNodeWithTag("chat-history-measured").assertDoesNotExist()
            retry.assertDoesNotExist()
        } finally {
            compose.mainClock.autoAdvance = true
            try { compose.runOnIdle { visible.value = false } } finally { fixture.close() }
        }
    }

    private fun awaitRequest(operation: String, hold: NativeChatLoopbackServer.HeldRequest) {
        // Route entry is scheduled by Compose; continue advancing frames while REST/SSE is held.
        compose.waitUntil(operation, TIMEOUT_MS) { hold.captured.count == 0L }
    }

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
                    if (visible.value) ChatRoute(onNavigateBack = {}, isServerConnected = false, viewModel = fixture.vm)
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
                        ChatRoute(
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
            val emptyField = hasSetTextAction() and SemanticsMatcher.expectValue(
                SemanticsProperties.EditableText, AnnotatedString(""),
            )
            compose.waitUntil(TIMEOUT_MS) { compose.onAllNodes(emptyField).fetchSemanticsNodes().size == 1 }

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

            fixture.peer.holdNextRunningStatus().use { held ->
                assertTrue("Expected an in-flight running status read", held.captured.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
                // This click must reach the V2 interrupt endpoint through ChatViewModel.abortSession().
                compose.onNodeWithContentDescription(label(R.string.chat_stop)).performClick()
                fixture.awaitInterrupted()
                val busyAfterInterrupt = CompletableDeferred<Unit>()
                val observer = compose.runOnIdle {
                    fixture.observeSessionStatus { if (it is SessionStatus.Busy) busyAfterInterrupt.complete(Unit) }
                }
                try {
                    val inboxReads = fixture.inboxReads()
                    held.close() // Deliver the pre-interrupt snapshot only after the terminal SSE has been reduced.
                    // The next poll's inbox read proves the previous status reconciliation finished.
                    compose.waitUntil(TIMEOUT_MS) { fixture.inboxReads() > inboxReads }
                    assertFalse("Stale REST must not restore Busy after the interrupt", busyAfterInterrupt.isCompleted)
                } finally {
                    observer.cancel()
                }
            }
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

    private fun configureComposerActivity() {
        compose.activityRule.scenario.onActivity {
            it.enableEdgeToEdge()
            it.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
    }

    private class Fixture(
        modelPickerChecks: Boolean = false,
        private val initialDraft: String = SAVED_DRAFT,
        private val initialAttachmentUris: List<String> = emptyList(),
        private val seedCachedSession: Boolean = true,
        private val initialView: ChatViewSnapshot? = null,
        private val revertImages: NativeChatLoopbackServer.RevertImages? = null,
    ) {
        private val context = IsolatedContext(InstrumentationRegistry.getInstrumentation().targetContext)
        val json = NetworkModule.provideJson()
        val peer = NativeChatLoopbackServer(json, modelPickerChecks, revertImages = revertImages)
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
        private val workspace = SessionWorkspaceRepository(context, json)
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
            drafts.saveDraft(key, Draft(text = initialDraft, imageUris = initialAttachmentUris))
            initialView?.let { workspace.saveSnapshot(key, it) }
            connections.updateConfigurations(listOf(server))
            if (seedCachedSession) {
                events.setSessions(server.id, listOf(V2Protocol.session(json, json.parseToJsonElement(SESSION_JSON).jsonObject)))
                reducer.mergeMessages(SESSION_ID, listOf(requireNotNull(
                    V2Protocol.message(json, json.parseToJsonElement(CACHED_MESSAGE).jsonObject, SESSION_ID),
                )), serverId = server.id)
            }
            withContext(Dispatchers.Main.immediate) { recreateViewModel() }
        }

        /** Recreate on the main thread with the same persisted workspace, not the old screen's Compose state. */
        fun recreateViewModel() {
            models.clear()
            vm = ChatViewModel(
                appContext = context,
                savedStateHandle = SavedStateHandle(mapOf(
                    "serverId" to server.id, "sessionId" to SESSION_ID,
                )),
                eventStores = events,
                api = api,
                draftRepository = drafts,
                settingsRepository = settings,
                pendingPromptRepository = PendingPromptRepository(context, json),
                connectionStateRepository = connections,
                sessionWorkspace = workspace,
                json = json,
                globalTransfers = dev.minios.ocremote.files.fixtureFileTransfers(context, api, connections, scope),
                server = server,
            )
            models.put("native-chat", vm)
        }

        fun viewSnapshot() = workspace.snapshot("${server.id}:$SESSION_ID")
        fun persistedDraft() = DraftRepository(context).getDraft("${server.id}:$SESSION_ID")
        fun seedUnrelatedDraft(draft: Draft) = drafts.saveDraft("${server.id}:another-session", draft)
        fun unrelatedDraft() = DraftRepository(context).getDraft("${server.id}:another-session")
        fun previewContext(activity: Activity): Context = object : ContextWrapper(activity) {
            override fun getCacheDir(): File = context.cacheDir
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
        fun inboxReads() = peer.requests.count { it.method == "GET" && it.uri.path == "$SESSION_PATH/inbox" }
        fun promptWrites() = peer.requests.count { it.method == "POST" && it.uri.path == "$SESSION_PATH/prompt" }

        fun observeSessionStatus(onStatus: (SessionStatus) -> Unit) = scope.launch {
            reducer.sessionStatuses.collect { it[SESSION_ID]?.let(onStatus) }
        }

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
        const val REVIEW_TAIL = "AVOID flattery"
        const val CONTROL_TAIL = "This concludes the delivery update."
        val CONTROL_SENTENCES = listOf(
            "The shipment has left the depot.",
            "The boxes contain spare parts.",
            "The labels show their contents.",
            "Please record the arrival time.",
        )
        const val SAVED_DRAFT = "Saved draft before opening chat"
        const val PROMPT = "Native composer request with controlled admission"
        const val RECONNECT_DRAFT = "Keep this draft across stream loss"
        const val OFFLINE_DRAFT = "Edited locally while disconnected"

        fun ChatUiState.hasText(messageId: String, text: String) = messages.any { message ->
            message.message.id == messageId && message.parts.any { it is Part.Text && it.text == text }
        }
    }
}

private class NativeChatMotionScale(override var scaleFactor: Float = 1f) : MotionDurationScale
