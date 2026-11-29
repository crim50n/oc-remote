package dev.minios.ocremote.voice

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.FloatingWindow
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.espresso.Espresso
import dev.minios.ocremote.R
import dev.minios.ocremote.data.api.MessageImageCache
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.repository.*
import dev.minios.ocremote.data.voice.*
import dev.minios.ocremote.di.NetworkModule
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.ui.navigation.Screen
import dev.minios.ocremote.ui.navigation.voiceDialogDestination
import dev.minios.ocremote.ui.navigation.voiceRouteForRequest
import dev.minios.ocremote.ui.screens.server.*
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.After
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Real navigation dialogs + retained registry/controller; only FGS and media I/O are fakes. */
class VoiceModalNavigationUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var nav: NavHostController
    private var dialogView: View? = null
    private var clearDialogFocus: () -> Unit = {}
    private var underlyingDisposals = 0
    private val mainHandler = Handler(Looper.getMainLooper())
    private val nativeWorker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "voice-modal-test-native").apply { isDaemon = true }
    }
    private val evidenceDirectory by lazy { File(compose.activity.cacheDir, "voice-modal-ui").also { it.mkdirs() } }

    @After fun stopNativeWorker() { nativeWorker.shutdownNow() }

    @Test fun settingsBackWithoutCredentialsReturnsHomeWithoutCreatingAssistantOrCall() {
        val call = runBlocking {
            RetainedModalCall.create(compose.activity, linked = false, startCall = false, configured = false)
        }
        try {
            host(call, "home")
            compose.onNodeWithTag("openSettings").performClick()
            awaitIdleSettings(call)
            assertSettingsPage(showTopBar = true)
            compose.onNodeWithContentDescription(compose.activity.getString(R.string.back)).performClick()
            compose.onNodeWithTag("home").assertIsDisplayed()
            compose.onNodeWithTag("openSettings").performClick()
            awaitIdleSettings(call)
            compose.onNodeWithTag("voiceCompactCallPanel").assertDoesNotExist()
            Espresso.pressBack()
            compose.onNodeWithTag("voiceModalPanel").assertDoesNotExist()
            compose.onNodeWithTag("voiceInAppOverlay").assertDoesNotExist()
            compose.onNodeWithTag("home").assertIsDisplayed()
            compose.runOnIdle {
                assertEquals("home", nav.currentDestination?.route)
                assertNull(call.registry.idlePresentation.value)
            }
            call.assertNeverStarted()
            screenshot("settings-back-no-assistant.png")
        } finally { close(call) }
    }

    @Test fun tabHostedSettingsDoesNotDuplicateBackOrCloseAndSystemBackReturns() {
        val call = runBlocking {
            RetainedModalCall.create(compose.activity, linked = false, startCall = false, configured = false)
        }
        try {
            host(call, "home", showSettingsTopBar = false)
            compose.onNodeWithTag("openSettings").performClick()
            assertSettingsPage(showTopBar = false)
            Espresso.pressBack()
            compose.onNodeWithTag("home").assertIsDisplayed()
            call.assertNeverStarted()
        } finally { close(call) }
    }

    @Test fun idleMinimizeRetainsOrbAndSettingsThenReopenAndCloseNeverStartAudio() {
        val call = runBlocking { RetainedModalCall.create(compose.activity, linked = false, startCall = false) }
        try {
            host(call, "home")
            compose.onNodeWithTag("openVoice").performClick()
            awaitIdleSettings(call, requireStartReady = true)
            assertModalOver("home")
            compose.onNodeWithTag("voiceCompactMute").assertIsEnabled().assertIsOff().performClick()
            compose.onNodeWithTag("voiceCompactSpeaker").assertIsEnabled().assertIsOff().performClick()
            compose.onNodeWithTag("voiceCompactMute").assertIsOn()
            compose.onNodeWithTag("voiceCompactSpeaker").assertIsOn()
            compose.onNodeWithTag("voiceTextInput").assertDoesNotExist()
            compose.onNodeWithTag("voiceCompactOpenConversation").assertIsEnabled().performClick()
            compose.onNodeWithTag("voiceTextInput").assertIsDisplayed().assertIsEnabled()
            compose.runOnIdle { call.controller.textDraft("Retained unsent text") }
            compose.onNodeWithTag("voiceTextSend").assertIsEnabled()
            compose.onNodeWithTag("voiceCompactOpenConversation").assertIsEnabled()
            compose.onNodeWithTag("voiceCompactClose").assertIsDisplayed()
            compose.onNodeWithTag("voiceCompactCollapse").performClick()
            compose.onNodeWithTag("voiceModalPanel").assertDoesNotExist()
            compose.onNodeWithTag("voiceInAppOverlay").assertIsDisplayed()
            val retainedId = call.registry.idlePresentation.value?.id
            assertNotNull(retainedId)
            call.assertNeverStarted()
            screenshot("idle-minimized.png")

            // The page borrows the idle configuration without replacing its presentation.
            compose.onNodeWithTag("openSettings").performClick()
            awaitIdleSettings(call)
            assertSettingsPage(showTopBar = true)
            compose.onNodeWithTag("voiceCompactCallPanel").assertDoesNotExist()
            Espresso.pressBack()
            compose.onNodeWithTag("voiceModalPanel").assertDoesNotExist()
            compose.onNodeWithTag("voiceInAppOverlay").assertIsDisplayed()
            val disposalsAfterSettings = assertReturnedFromSettings("home")
            compose.runOnIdle { assertEquals(retainedId, call.registry.idlePresentation.value?.id) }

            compose.onNodeWithTag("voiceInAppOverlay").performTouchInput { click(center) }
            awaitIdleSettings(call, requireStartReady = true)
            assertModalOver("home", disposalsAfterSettings)
            compose.onNodeWithTag("voiceCompactMute").assertIsOn()
            compose.onNodeWithTag("voiceCompactSpeaker").assertIsOn()
            compose.onNodeWithTag("voiceTextInput").assertDoesNotExist()
            compose.onNodeWithTag("voiceCompactOpenConversation").performClick()
            compose.onNodeWithTag("voiceTextInput").assertTextContains("Retained unsent text")
            compose.runOnIdle { assertTrue(call.attachments.all { it.controller === call.controller }) }
            compose.onNodeWithTag("voiceCompactClose").performClick()
            compose.onNodeWithTag("voiceModalPanel").assertDoesNotExist()
            compose.onNodeWithTag("voiceInAppOverlay").assertDoesNotExist()
            compose.runOnIdle { assertNull(call.registry.idlePresentation.value) }
            call.assertNeverStarted()
            screenshot("idle-closed.png")
        } finally { close(call) }
    }

    @Test fun secondPresentationCannotReplaceThePendingFirstMessage() {
        val call = runBlocking { RetainedModalCall.create(compose.activity, linked = false, startCall = false) }
        try {
            host(call, "home")
            compose.onNodeWithTag("openVoice").performClick()
            awaitIdleSettings(call, requireStartReady = true)
            onMainWithin("request call twice through the shared owner") {
                val first = call.attachments.last()
                val secondStore = ViewModelStore()
                try {
                    val second = call.attach().also { secondStore.put("voice", it) }
                    assertSame(first.controller, second.controller)
                    assertTrue("The first presentation must be able to start", first.canStart())
                    first.controller.textDraft("Retain my first message")
                    var token: Long? = null
                    first.requestStartWithText { token = it }
                    assertNotNull("Text-first start must request microphone permission", token)
                    second.requestStart { error("Must not replace the pending text-first start") }
                    first.permissionResult(requireNotNull(token), granted = false)
                    assertTrue(first.controller.state.value.permissionDenied)
                    assertEquals("Retain my first message", first.controller.state.value.textDraft)
                } finally {
                    secondStore.clear()
                }
            }
            call.assertNeverStarted()
        } finally { close(call) }
    }

    private fun awaitIdleSettings(call: RetainedModalCall, requireStartReady: Boolean = false) {
        fun model() = if (requireStartReady || call.registry.idlePresentation.value != null) {
            call.attachments.lastOrNull()
        } else call.settingsAttachment
        try {
            compose.waitUntil(10_000) {
                model()?.let { model ->
                    val setup = model.setup.value
                    val phone = model.phoneState.value
                    setup.preferencesLoaded && !setup.targetLoading && !phone.busy &&
                        phone.saved != VoiceSavedKeyStatus.UNKNOWN && model.controller.state.value.phase == VoicePhase.IDLE &&
                        (!requireStartReady || model.canStart())
                } == true
            }
        } catch (error: ComposeTimeoutException) {
            val model = model()
                ?: throw AssertionError("Voice dialog did not attach to the retained owner", error)
            val ui = model.controller.state.value
            val phone = model.phoneState.value
            throw AssertionError(
                "Voice settings did not settle: phase=${ui.phase}, catalogLoaded=${ui.loaded}, " +
                    "preferencesLoaded=${model.setup.value.preferencesLoaded}, setupBusy=${model.setup.value.targetLoading}, " +
                    "keyStatus=${phone.saved}, keyBusy=${phone.busy}, keyProblem=${phone.problem}, " +
                    "startReady=${model.canStart()}, requireStartReady=$requireStartReady",
                error,
            )
        }
    }

    @Test fun sessionStaysUnderModalAndMinimizeBackAndReopenRetainOneAdmittedCall() {
        val call = runBlocking { RetainedModalCall.create(compose.activity, linked = true) }
        try {
            host(call, "session")
            compose.onNodeWithTag("openVoice").performClick()
            assertModalOver("session")
            compose.onNodeWithTag("voiceCompactOrb").assertWidthIsEqualTo(56.dp)
            compose.onNodeWithTag("voiceTextInput").assertDoesNotExist()
            compose.onNodeWithTag("voiceCompactOpenConversation").performClick()
            compose.onNodeWithTag("voiceTextInput").performTextInput("Retained draft")
            compose.onNodeWithTag("voiceTextInput").assertTextContains("Retained draft")
            hideKeyboard()
            screenshot("session-expanded.png")
            compose.onNodeWithTag("voiceCompactCollapse").performClick()
            compose.onNodeWithTag("voiceModalPanel").assertDoesNotExist()
            call.assertRetained()
            compose.onNodeWithTag("openSettings").performClick()
            assertSettingsPage(showTopBar = true)
            compose.onNodeWithTag("voiceCompactCallPanel").assertDoesNotExist()
            compose.onNodeWithTag("voiceOutputVoiceField").assertIsNotEnabled()
            Espresso.pressBack()
            compose.onNodeWithTag("voiceModalPanel").assertDoesNotExist()
            call.assertRetained()
            val disposalsAfterSettings = assertReturnedFromSettings("session")
            compose.onNodeWithTag("voiceInAppOverlay").performTouchInput { click(center) }
            assertModalOver("session", disposalsAfterSettings)
            compose.onNodeWithTag("voiceTextInput").assertTextContains("Retained draft")
            // Dialog has its own dispatcher. The Activity's dispatcher would bypass the
            // focused dialog and can finish this one-destination test Activity instead.
            Espresso.pressBack()
            compose.onNodeWithTag("voiceModalPanel").assertDoesNotExist()
            compose.onNodeWithTag("session").assertIsDisplayed()
            compose.runOnUiThread { assertFalse(compose.activity.isFinishing) }
            call.assertRetained()
            // Same entry route used by notification resume, including its frozen launch.
            compose.runOnUiThread { nav.navigate(voiceRouteForRequest(call.runtime.state.value)) { launchSingleTop = true } }
            assertModalOver("session", disposalsAfterSettings)
            compose.onNodeWithTag("voiceTextInput").assertTextContains("Retained draft")
            compose.runOnIdle {
                assertEquals(disposalsAfterSettings, underlyingDisposals)
                assertTrue(call.attachments.size >= 3)
                assertTrue(call.attachments.all { it.controller === call.controller })
            }
            screenshot("session-reopened.png")
        } finally { close(call) }
    }

    @Test fun contextualSettingsKeepsCallAndExpandedDraftOnDoneAndBack() {
        val call = runBlocking { RetainedModalCall.create(compose.activity, linked = true) }
        try {
            host(call, "session")
            val original = requireNotNull(call.runtime.state.value)
            compose.onNodeWithTag("openVoice").performClick()
            compose.onNodeWithTag("voiceCompactOpenConversation").performClick()
            compose.runOnIdle { call.controller.textDraft("Keep this unsent") }
            val dismissActions: List<() -> Unit> = listOf(
                { compose.onNodeWithTag("voiceSetupDone").performClick() },
                { Espresso.pressBack() },
            )
            for (dismiss in dismissActions) {
                compose.onNodeWithTag("voiceCallSettings").performClick()
                compose.onNodeWithTag("voiceCallFullSetup").performClick()
                compose.onNodeWithTag("voiceContextSettings").assertIsDisplayed()
                compose.onNodeWithTag("voiceOutputVoiceField").assertIsNotEnabled()
                compose.onNode(
                    hasContentDescription(compose.activity.getString(R.string.close)) and
                        hasAnyAncestor(hasTestTag("voiceContextSettings")),
                ).assertDoesNotExist()
                call.assertRetained()
                dismiss()
                compose.onNodeWithTag("voiceContextSettings").assertDoesNotExist()
                compose.onNodeWithTag("voiceTextInput").assertTextContains("Keep this unsent")
                compose.runOnIdle {
                    assertTrue(nav.currentDestination is FloatingWindow)
                    assertEquals(original.id, call.runtime.state.value?.id)
                    assertEquals(original.ownerCallId, call.runtime.state.value?.ownerCallId)
                }
            }
            call.assertRetained()
        } finally { close(call) }
    }

    @Test fun idleSettingsBackReturnsToSameExpandedCallPanelWithoutStartingAudio() {
        val call = runBlocking { RetainedModalCall.create(compose.activity, linked = true, startCall = false) }
        try {
            host(call, "session")
            compose.onNodeWithTag("openVoice").performClick()
            awaitIdleSettings(call, requireStartReady = true)
            compose.onNodeWithTag("voiceCompactOpenConversation").performClick()
            compose.runOnIdle { call.controller.textDraft("Retain the idle draft") }
            val before = compose.runOnIdle { requireNotNull(nav.currentBackStackEntry) }
            compose.onNodeWithTag("voiceCallSettings").performClick()
            compose.onNodeWithTag("voiceContextSettings").assertIsDisplayed()
            compose.onNodeWithTag("voiceOutputVoiceField").assertIsEnabled()
            Espresso.pressBack()
            compose.onNodeWithTag("voiceContextSettings").assertDoesNotExist()
            compose.onNodeWithTag("voiceTextInput").assertTextContains("Retain the idle draft")
            compose.runOnIdle { assertSame(before, nav.currentBackStackEntry) }
            call.assertNeverStarted()
        } finally { close(call) }
    }

    @Test fun leavingSettingsDoesNotOverwriteNewerOutputChoiceMadeInAssistantOverDesktopPage() {
        val call = runBlocking { RetainedModalCall.create(compose.activity, linked = false, startCall = false) }
        try {
            host(call, "home", showSettingsTopBar = false)
            compose.onNodeWithTag("openSettings").performClick()
            awaitIdleSettings(call)
            val originalVoice = runBlocking { call.preferences.read().options.voice }
            val nextVoice = VoiceOptions.SUPPORTED_VOICES.first { it.id != originalVoice }
            compose.onNodeWithTag("openVoiceFromSettings").performClick()
            awaitIdleSettings(call, requireStartReady = true)
            compose.onNodeWithTag("voiceCallSettings").performClick()
            val inContext = hasAnyAncestor(hasTestTag("voiceContextSettings"))
            compose.onNode(hasTestTag("voiceOutputVoiceField") and inContext).performScrollTo().performClick()
            val choiceIndex = VoiceOptions.SUPPORTED_VOICES.indexOf(nextVoice)
            compose.onNodeWithTag("voiceSettingsChoices").performScrollToIndex(choiceIndex)
            compose.onNodeWithTag("voiceChoice_${nextVoice.id}").performClick()
            compose.onNode(hasTestTag("voiceSetupDone") and inContext).performClick()
            compose.onNodeWithTag("voiceCompactClose").performClick()
            compose.onNodeWithTag("voiceSettingsPage").assertIsDisplayed()
            val inPage = hasAnyAncestor(hasTestTag("voiceSettingsPage"))
            val field = compose.onNode(hasTestTag("voiceOutputVoiceField") and inPage)
            compose.waitUntil(5_000) {
                field.fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text)
                    ?.any { it.text == nextVoice.label } == true
            }
            compose.onNode(hasTestTag("voiceSetupDone") and inPage).assertDoesNotExist()
            Espresso.pressBack()
            compose.onNodeWithTag("home").assertIsDisplayed()
            assertEquals(nextVoice.id, runBlocking { call.preferences.read().options.voice })
            call.assertNeverStarted()
        } finally { close(call) }
    }

    @Test fun globalCallKeepsHomeVisibleAndOutsideDismissDoesNotEndIt() {
        val call = runBlocking { RetainedModalCall.create(compose.activity, linked = false) }
        try {
            host(call, "home")
            compose.onNodeWithTag("openVoice").performClick()
            assertModalOver("home")
            val compactHeight = compose.onNodeWithTag("voiceModalPanel").getUnclippedBoundsInRoot().let { it.bottom - it.top }
            compose.onNodeWithTag("voiceCompactOpenConversation").performClick()
            compose.onNodeWithTag("voiceCompactEnd").assertIsDisplayed()
            compose.onNodeWithTag("voiceTextSend").assertIsDisplayed()
            val expandedHeight = compose.onNodeWithTag("voiceModalPanel").getUnclippedBoundsInRoot().let { it.bottom - it.top }
            assertTrue(expandedHeight >= compactHeight)
            showKeyboardAndEnterDraft("A global draft")
            screenshot("home-text-keyboard.png")
            hideKeyboard()
            stage("post-IME Compose assertions: before")
            bounded("post-IME Compose assertions", 10_000) {
                compose.onNodeWithTag("voiceTextInput").assertTextContains("A global draft")
                compose.onNodeWithTag("voiceCompactEnd").assertIsDisplayed()
                compose.onNodeWithTag("voiceTextSend").assertIsDisplayed().assertIsEnabled()
            }
            stage("post-IME Compose assertions: after")
            // A native touch outside the actual dialog content, not a direct dismiss callback.
            tapOutsideDialog()
            compose.onNodeWithTag("voiceModalPanel").assertDoesNotExist()
            compose.onNodeWithTag("home").assertIsDisplayed()
            call.assertRetained()
            compose.runOnIdle {
                assertNull(call.runtime.state.value?.launch)
                assertEquals(Screen.Voice.createRoute(), voiceRouteForRequest(call.runtime.state.value,
                    VoiceSessionLaunch("different", "ses_other", "/other", null, 0, 0)))
                assertEquals(0, underlyingDisposals)
            }
            screenshot("home-dismissed.png")
        } finally { close(call) }
    }

    @Test fun reopeningTheBubbleKeepsTheBottomAnchorAndDisablesTheNativeEntrance() {
        val call = runBlocking { RetainedModalCall.create(compose.activity, linked = false) }
        try {
            host(call, "home")
            compose.onNodeWithTag("voiceInAppOverlay").assertIsDisplayed()
            compose.mainClock.autoAdvance = false
            compose.onNodeWithTag("voiceInAppOverlay").performTouchInput { click(center) }
            compose.mainClock.advanceTimeBy(64L)
            compose.waitForIdle()
            val entrance = onMainWithin("read native entrance window") {
                val window = requireNotNull(generateSequence(dialogView) { it.parent as? View }
                    .filterIsInstance<DialogWindowProvider>().firstOrNull()?.window)
                assertEquals("The OS must not translate this dialog on entry", 0, window.attributes.windowAnimations)
                nativeLayout().also {
                    assertTrue("The target of the in-place fade is already docked",
                        kotlin.math.abs(it.window.bottom - it.viewport.bottom) <= 2)
                }
            }
            val entrancePanel = compose.onNodeWithTag("voiceModalPanel").fetchSemanticsNode().boundsInRoot
            screenshot("bubble-entry-fade.png")
            compose.mainClock.advanceTimeBy(220L)
            compose.waitForIdle()
            assertModalOver("home")
            assertEquals(entrance.window, onMainWithin("read settled entrance window") { nativeLayout().window })
            val settledPanel = compose.onNodeWithTag("voiceModalPanel").fetchSemanticsNode().boundsInRoot
            assertEquals("The visible panel must not slide while its opacity changes",
                settledPanel.top, entrancePanel.top, 1f)
            screenshot("bubble-entry-settled.png")
            call.assertRetained()
        } finally {
            compose.mainClock.autoAdvance = true
            close(call)
        }
    }

    @Test fun shortWideModalAndResizedTextModeKeepNativeControlsAndComposerInsideTheCard() {
        val height = mutableStateOf(360.dp)
        val state = mutableStateOf(VoiceUiState(phase = VoicePhase.ACTIVE,
            textDraft = "Long draft\n".repeat(12), transcript = (1..20).map {
                VoiceTranscriptMessage(it.toLong(), VoiceTranscriptRole.ASSISTANT, "A readable reply $it. ".repeat(5))
            }))
        compose.setContent {
            OpenCodeTheme(darkTheme = true) {
                nav = rememberNavController()
                NavHost(nav, startDestination = "session") {
                    composable("session") { Text("Underlying session", Modifier.testTag("session")) }
                    voiceDialogDestination {
                        CompositionLocalProvider(LocalDensity provides Density(1f, 1.3f)) {
                            Box(Modifier.width(560.dp).height(height.value)) {
                                VoiceModalFrame { VoiceCallSurface(state.value, VoiceSetupState(), onClose = { nav.popBackStack() }) }
                            }
                        }
                    }
                }
            }
        }
        compose.runOnUiThread { nav.navigate(Screen.Voice.createRoute()) }
        compose.onNodeWithTag("voiceCompactOpenConversation").performClick()
        for (available in listOf(360.dp, 280.dp, 360.dp)) {
            compose.runOnIdle { height.value = available }
            compose.waitForIdle()
            val panel = compose.onNodeWithTag("voiceModalPanel").getUnclippedBoundsInRoot()
            val controls = compose.onNodeWithTag("voiceCallControls").getUnclippedBoundsInRoot()
            val input = compose.onNodeWithTag("voiceTextInput").getUnclippedBoundsInRoot()
            assertTrue(panel.bottom - panel.top < available)
            assertTrue(controls.top >= panel.top && controls.bottom <= input.top)
            assertTrue(input.bottom <= panel.bottom)
            val hide = compose.onNodeWithTag("voiceCompactCollapse").assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue(hide.top >= input.bottom && hide.bottom <= panel.bottom)
            compose.onNodeWithTag("voiceCompactEnd").assertIsDisplayed()
            compose.onNodeWithTag("voiceTextSend").assertIsDisplayed().assertIsEnabled()
            compose.onNodeWithTag("voiceOrbGestureSurface").assertDoesNotExist()
        }
        screenshot("short-wide-resized.png")
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun phoneImeSizedViewportKeepsDraftAndSendWhileCallActionsRemainReachable() {
        val height = mutableStateOf(340.dp)
        var state by mutableStateOf(VoiceUiState())
        var draft by mutableStateOf("")
        var starts = 0
        val startsWithText = mutableListOf<String>()
        val activeSends = mutableListOf<String>()
        val actions = mutableListOf<String>()
        compose.setContent {
            OpenCodeTheme(darkTheme = true) {
                nav = rememberNavController()
                NavHost(nav, startDestination = "session") {
                    composable("session") { Text("Underlying session") }
                    voiceDialogDestination {
                        CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.3f)) {
                            Box(Modifier.width(340.dp).height(height.value)) {
                                VoiceModalFrame {
                                    // Exercise real focus with a deterministic keyboard-sized viewport.
                                    InterceptPlatformTextInput(interceptor = { _, _ -> awaitCancellation() }) {
                                        VoiceCallSurface(
                                            state.copy(textDraft = draft), VoiceSetupState(),
                                            canStart = true, onStart = { starts++ }, onStartWithText = { startsWithText += draft },
                                            onTextChanged = { draft = it },
                                            onMute = { actions += "mute"; state = state.copy(muted = !state.muted) },
                                            onSpeaker = { actions += "speaker"; state = state.copy(speaker = !state.speaker) },
                                            onSetup = { actions += "settings" },
                                            onCollapse = { actions += "hide" },
                                            onClose = { actions += "close" },
                                            onSendText = { activeSends += draft },
                                            onEnd = { actions += "end" },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        compose.runOnUiThread { nav.navigate(Screen.Voice.createRoute()) }
        compose.onNodeWithTag("voiceCompactOpenConversation").performClick()
        val editor = compose.onNodeWithTag("voiceTextInput")
        val send = compose.onNodeWithTag("voiceTextSend")
        val panel = compose.onNodeWithTag("voiceModalPanel")
        editor.performTouchInput { click() }.assertIsFocused()
        editor.performSemanticsAction(SemanticsActions.SetText) { it(AnnotatedString("Retain this draft")) }

        fun assertWholeTouchTarget(button: SemanticsNodeInteraction, container: SemanticsNodeInteraction = panel) {
            button.assertIsDisplayed().assertIsEnabled().assertHasClickAction()
                .assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
            val bounds = button.getUnclippedBoundsInRoot()
            val viewport = container.getUnclippedBoundsInRoot()
            assertTrue("Control $bounds must fit inside $viewport",
                bounds.left >= viewport.left && bounds.right <= viewport.right &&
                    bounds.top >= viewport.top && bounds.bottom <= viewport.bottom)
        }
        val chrome = compose.onNodeWithTag("voiceCallChromeScroll")
        fun scrollToButton(tag: String): SemanticsNodeInteraction = compose.onNodeWithTag(tag).performScrollTo()
            .also { assertWholeTouchTarget(it, chrome) }
        fun assertUsableComposer(text: String) {
            editor.assertIsDisplayed().assertIsFocused().assertTextContains(text).assertHeightIsAtLeast(48.dp)
            assertWholeTouchTarget(send)
            assertTrue(editor.getUnclippedBoundsInRoot().right <= send.getUnclippedBoundsInRoot().left)
        }

        compose.runOnIdle { height.value = 200.dp }
        assertUsableComposer("Retain this draft")
        val sendBounds = send.getUnclippedBoundsInRoot()
        chrome.assert(hasScrollAction())
        scrollToButton("voiceCompactMute").performTouchInput { click() }.assertIsOn()
        scrollToButton("voiceCompactSpeaker").performTouchInput { click() }.assertIsOn()
        scrollToButton("voiceCompactEnd")
        scrollToButton("voiceCompactOpenConversation")
        scrollToButton("voiceCallSettings").performTouchInput { click() }
        listOf("voiceCompactCollapse", "voiceCompactClose").forEach { tag ->
            val button = compose.onNodeWithTag(tag)
            assertWholeTouchTarget(button)
            assertTrue(button.getUnclippedBoundsInRoot().top >= editor.getUnclippedBoundsInRoot().bottom)
        }
        assertEquals(sendBounds, send.getUnclippedBoundsInRoot())

        // If even less height remains, Hide/Close are reachable through the same chrome scroll.
        compose.runOnIdle { height.value = 160.dp }
        listOf("voiceCompactCollapse", "voiceCompactClose").forEach { tag ->
            scrollToButton(tag).performTouchInput { click() }
        }
        assertUsableComposer("Retain this draft")
        editor.performSemanticsAction(SemanticsActions.SetText) { it(AnnotatedString("Edited at 160 dp")) }
        assertUsableComposer("Edited at 160 dp")
        compose.runOnIdle {
            assertEquals(listOf("mute", "speaker", "settings", "hide", "close"), actions)
            assertEquals(0, starts)
            assertTrue(startsWithText.isEmpty())
            assertTrue(activeSends.isEmpty())
        }
        send.performTouchInput { click() }
        compose.runOnIdle {
            assertEquals(listOf("Edited at 160 dp"), startsWithText)
            assertEquals(0, starts)
            state = state.copy(phase = VoicePhase.ACTIVE, speakerAvailable = true)
        }

        // The active call reaches End without exposing the idle Close or sending/ending on resize.
        scrollToButton("voiceCompactOpenConversation").performTouchInput { click() }
        editor.performTouchInput { click() }
        assertUsableComposer("Edited at 160 dp")
        compose.onNodeWithTag("voiceCompactClose").assertDoesNotExist()
        send.performTouchInput { click() }
        compose.runOnIdle { assertFalse("Sending text must not end the call", "end" in actions) }
        scrollToButton("voiceCompactEnd").performTouchInput { click() }
        compose.runOnIdle {
            assertEquals(0, starts)
            assertEquals(listOf("Edited at 160 dp"), startsWithText)
            assertEquals(listOf("Edited at 160 dp"), activeSends)
            assertEquals(listOf("mute", "speaker", "settings", "hide", "close", "end"), actions)
        }
    }

    private fun host(call: RetainedModalCall, base: String, showSettingsTopBar: Boolean = true) {
        underlyingDisposals = 0
        compose.setContent {
            OpenCodeTheme(darkTheme = true) {
                nav = rememberNavController()
                val active by call.runtime.state.collectAsState()
                val idle by call.registry.idlePresentation.collectAsState()
                val entry by nav.currentBackStackEntryAsState()
                Box(Modifier.fillMaxSize()) {
                    NavHost(nav, startDestination = base) {
                        composable(base) {
                            DisposableEffect(Unit) { onDispose { underlyingDisposals++ } }
                            Column(Modifier.fillMaxSize().background(Color(0xFF253A45)).testTag(base)
                                .padding(20.dp), verticalArrangement = Arrangement.SpaceBetween) {
                                Text(if (base == "session") "Current coding session" else "Application home")
                                Text("The current page remains under the voice card.")
                                Button(onClick = {
                                    nav.navigate(Screen.VoiceSettings.route) { launchSingleTop = true }
                                }, modifier = Modifier.testTag("openSettings")) { Text("Assistant settings") }
                                Button(onClick = { nav.navigate(voiceRouteForRequest(active, idle = idle)) { launchSingleTop = true } },
                                    modifier = Modifier.testTag("openVoice")) { Text("Voice") }
                            }
                        }
                        composable(Screen.VoiceSettings.route) { backStackEntry ->
                            val model = retainedModel(call, backStackEntry, settingsPage = true)
                            VoiceSettingsScreen(
                                onNavigateBack = { nav.popBackStack() },
                                showTopBar = showSettingsTopBar,
                                viewModel = model,
                            )
                        }
                        voiceDialogDestination { backStackEntry ->
                            val model = retainedModel(call, backStackEntry)
                            val view = LocalView.current
                            val focus = LocalFocusManager.current
                            DisposableEffect(view) {
                                dialogView = view
                                clearDialogFocus = { focus.clearFocus() }
                                onDispose { if (dialogView === view) dialogView = null }
                            }
                            VoiceScreen(onNavigateBack = { nav.popBackStack() }, onOpenSession = { nav.popBackStack() },
                                viewModel = model, callSnapshot = active)
                        }
                    }
                    if (entry?.destination?.route !in setOf(Screen.Voice.routePattern, Screen.VoiceSettings.route)) VoiceInAppOverlay(
                        active, call.registry,
                        onOpen = { nav.navigate(voiceRouteForRequest(it)) { launchSingleTop = true } },
                        onOpenIdle = { nav.navigate(voiceRouteForRequest(null, it.launch)) { launchSingleTop = true } })
                    if (!showSettingsTopBar && entry?.destination?.route == Screen.VoiceSettings.route) {
                        Button(onClick = { nav.navigate(voiceRouteForRequest(active, idle = idle)) },
                            modifier = Modifier.align(androidx.compose.ui.Alignment.TopEnd)
                                .testTag("openVoiceFromSettings")) { Text("Voice") }
                    }
                }
            }
        }
    }

    @Composable
    private fun retainedModel(
        call: RetainedModalCall,
        entry: androidx.navigation.NavBackStackEntry,
        settingsPage: Boolean = false,
    ): VoiceViewModel {
        val factory = remember(call, entry, settingsPage) {
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    (if (settingsPage) call.attachSettings() else call.attach()) as T
            }
        }
        return viewModel(viewModelStoreOwner = entry, factory = factory)
    }

    private fun assertSettingsPage(showTopBar: Boolean) {
        compose.onNodeWithTag("voiceSettingsPage").assertIsDisplayed()
        compose.onNodeWithTag("voiceModalPanel").assertDoesNotExist()
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.close)).assertDoesNotExist()
        compose.onNodeWithTag("voiceSetupDone").assertDoesNotExist()
        val refresh = compose.onNodeWithTag("voiceSetupRefresh").assertIsDisplayed()
        val form = compose.onNode(hasScrollAction() and hasAnyAncestor(hasTestTag("voiceSettingsPage")))
        assertTrue(refresh.getUnclippedBoundsInRoot().bottom <= form.getUnclippedBoundsInRoot().top)
        val back = compose.onNodeWithContentDescription(compose.activity.getString(R.string.back))
        if (showTopBar) back.assertIsDisplayed() else back.assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(Screen.VoiceSettings.route, nav.currentDestination?.route)
            assertFalse(nav.currentDestination is FloatingWindow)
        }
    }

    private fun assertReturnedFromSettings(base: String): Int {
        compose.onNodeWithTag("voiceSettingsPage").assertDoesNotExist()
        compose.onNodeWithTag(base).assertIsDisplayed()
        return compose.runOnIdle {
            assertEquals(base, nav.currentDestination?.route)
            // The settings page replaces the base composition once. A subsequent
            // FloatingWindow must stay over the new composition without disposing it.
            assertEquals(1, underlyingDisposals)
            underlyingDisposals
        }
    }

    private fun assertModalOver(base: String, expectedBaseDisposals: Int = 0) {
        compose.onNode(isDialog()).assertExists()
        compose.onNodeWithTag(base).assertIsDisplayed()
        compose.onNodeWithTag("voiceModalPanel").assertIsDisplayed()
        compose.onNodeWithTag("voiceOrbGestureSurface").assertDoesNotExist()
        compose.runOnIdle {
            assertTrue(nav.currentDestination is FloatingWindow)
            assertEquals("The call modal must not dispose its underlying page", expectedBaseDisposals, underlyingDisposals)
        }
        val panel = compose.onNodeWithTag("voiceModalPanel").getUnclippedBoundsInRoot()
        val page = compose.onNodeWithTag(base).getUnclippedBoundsInRoot()
        assertTrue("The session must remain visible around the card", panel.bottom - panel.top < (page.bottom - page.top) * 0.96f)
        val owner = requireNotNull(compose.onNodeWithTag("voiceModalPanel").fetchSemanticsNode().root).semanticsOwner
        assertBottomAnchored(onMainWithin("read compact bottom alignment") { nativeLayout(owner) })
    }

    private fun showKeyboardAndEnterDraft(draft: String) {
        // Capture the owner before showing the IME. Its fresh semantic nodes can be read on
        // the main thread without Espresso's idle loop while Android is resizing the window.
        val owner = bounded("capture dialog semantics", 10_000) {
            requireNotNull(compose.onNodeWithTag("voiceModalPanel").fetchSemanticsNode().root).semanticsOwner
        }
        try {
            val initial = onMainWithin("read editor touch point") { nativeLayout(owner) }
            val editor = initial.nodes.getValue("voiceTextInput")
            nativeTap(editor.centerX(), editor.centerY(), "focus editor")
            onMainWithin("request native IME") {
                requireNotNull(ViewCompat.getWindowInsetsController(requireNotNull(dialogView)))
                    .show(WindowInsetsCompat.Type.ime())
            }
            val opened = awaitNativeLayout("IME visible and focused", owner) {
                it.imeVisible && it.imeBottom > 0 && it.editorFocused
            }
            assertFitsNativeViewport(opened)
            assertBottomAnchored(opened)
            onMainWithin("enter draft in focused editor") {
                val input = owner.getAllSemanticsNodes(mergingEnabled = true)
                    .single { it.config.getOrNull(SemanticsProperties.TestTag) == "voiceTextInput" }
                assertTrue(requireNotNull(input.config.getOrNull(SemanticsActions.SetText)?.action)(AnnotatedString(draft)))
            }
            val typed = awaitNativeLayout("typed draft with IME", owner) {
                it.imeVisible && it.imeBottom > 0 && it.editorFocused && it.editorText == draft
            }
            assertFitsNativeViewport(typed)
            assertBottomAnchored(typed)
            assertTrue("Send stays enabled with a focused draft", typed.sendEnabled)
            stage("IME acceptance passed: $typed")
        } catch (error: Throwable) {
            stage("IME acceptance failed: ${error.javaClass.simpleName}: ${error.message}")
            runCatching { screenshot("home-ime-failure.png") }
            throw error
        }
    }

    private data class NativeLayout(
        val viewport: Rect,
        val window: Rect,
        val imeVisible: Boolean,
        val imeBottom: Int,
        val nodes: Map<String, RectF>,
        val editorFocused: Boolean,
        val editorText: String?,
        val sendEnabled: Boolean,
    )

    /** Runs on main; all coordinates are physical screen pixels, including native window pan. */
    private fun nativeLayout(owner: SemanticsOwner? = null): NativeLayout {
        val view = requireNotNull(dialogView)
        val window = requireNotNull(generateSequence(view as View?) { it.parent as? View }
            .filterIsInstance<DialogWindowProvider>().firstOrNull()?.window)
        val rootInsets = ViewCompat.getRootWindowInsets(view)
        val bounds: Rect
        val insets: WindowInsetsCompat
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = window.windowManager.currentWindowMetrics
            bounds = Rect(metrics.bounds)
            insets = WindowInsetsCompat.toWindowInsetsCompat(metrics.windowInsets)
        } else {
            bounds = Rect(0, 0, view.resources.displayMetrics.widthPixels, view.resources.displayMetrics.heightPixels)
            insets = requireNotNull(rootInsets)
        }
        val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        val ime = WindowInsetsCompat.Type.ime()
        val imeBottom = maxOf(insets.getInsets(ime).bottom, rootInsets?.getInsets(ime)?.bottom ?: 0)
        val viewport = Rect(bounds.left + bars.left, bounds.top + bars.top,
            bounds.right - bars.right, bounds.bottom - maxOf(bars.bottom, imeBottom))
        val decor = window.decorView
        val location = IntArray(2).also { decor.getLocationOnScreen(it) }
        val nativeWindow = Rect(location[0], location[1], location[0] + decor.width, location[1] + decor.height)
        val rootLocation = IntArray(2).also { view.getLocationOnScreen(it) }
        val allNodes = owner?.getAllSemanticsNodes(mergingEnabled = false).orEmpty()
        val tags = setOf("voiceModalPanel", "voiceTopPanel", "voiceCallControls", "voiceTextInput", "voiceTextSend",
            "voiceCompactEnd", "voiceCompactCollapse", "voiceCallChromeScroll")
        val nodes = allNodes.mapNotNull { node ->
            val tag = node.config.getOrNull(SemanticsProperties.TestTag)?.takeIf { it in tags } ?: return@mapNotNull null
            val rect = node.boundsInRoot
            tag to RectF(rootLocation[0] + rect.left, rootLocation[1] + rect.top,
                rootLocation[0] + rect.right, rootLocation[1] + rect.bottom)
        }.toMap()
        val mergedNodes = owner?.getAllSemanticsNodes(mergingEnabled = true).orEmpty()
        val input = mergedNodes.singleOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == "voiceTextInput" }
        val send = mergedNodes.singleOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == "voiceTextSend" }
        return NativeLayout(viewport, nativeWindow, insets.isVisible(ime) || rootInsets?.isVisible(ime) == true,
            imeBottom, nodes, input?.config?.getOrNull(SemanticsProperties.Focused) == true,
            input?.config?.getOrNull(SemanticsProperties.EditableText)?.text,
            send != null && !send.config.contains(SemanticsProperties.Disabled))
    }

    private fun assertFitsNativeViewport(layout: NativeLayout) {
        assertTrue("Actual IME must occupy screen space: $layout", layout.imeVisible && layout.imeBottom > 0)
        val viewport = RectF(layout.viewport)
        fun inside(name: String, rect: RectF) {
            assertTrue("$name must have nonzero native bounds: $layout", rect.width() > 0f && rect.height() > 0f)
            assertTrue("$name must fit above IME and below system bars: bounds=$rect viewport=$viewport; $layout",
                rect.left >= viewport.left - 1f && rect.top >= viewport.top - 1f &&
                    rect.right <= viewport.right + 1f && rect.bottom <= viewport.bottom + 1f)
        }
        inside("native dialog window", RectF(layout.window))
        val scrollsChrome = "voiceCallChromeScroll" in layout.nodes
        val chromeTags = if (scrollsChrome) listOf("voiceCallChromeScroll")
            else listOf("voiceTopPanel", "voiceCallControls", "voiceCompactEnd", "voiceCompactCollapse")
        for (tag in listOf("voiceModalPanel", "voiceTextInput", "voiceTextSend") + chromeTags) {
            inside(tag, layout.nodes.getValue(tag))
        }
        val headerOrChrome = if (scrollsChrome) "voiceCallChromeScroll" else "voiceTopPanel"
        assertTrue("Chrome remains above the editor: $layout",
            layout.nodes.getValue(headerOrChrome).bottom <= layout.nodes.getValue("voiceTextInput").top)
        assertTrue("The editor and Send have separate touch areas above the keyboard: $layout",
            layout.nodes.getValue("voiceTextInput").right <= layout.nodes.getValue("voiceTextSend").left)
        if (!scrollsChrome) assertTrue("Phone Hide remains below the editor and above the IME: $layout",
            layout.nodes.getValue("voiceCompactCollapse").top >= layout.nodes.getValue("voiceTextInput").bottom)
    }

    private fun assertBottomAnchored(layout: NativeLayout) {
        val panel = layout.nodes.getValue("voiceModalPanel")
        assertTrue("Native dialog must end at the available viewport bottom: $layout",
            kotlin.math.abs(layout.window.bottom - layout.viewport.bottom) <= 2)
        assertTrue("Card must occupy the bottom of its native window: $layout",
            kotlin.math.abs(panel.bottom - layout.window.bottom) <= 2f)
    }

    private fun awaitNativeLayout(
        label: String,
        owner: SemanticsOwner? = null,
        ready: (NativeLayout) -> Boolean,
    ): NativeLayout {
        val deadline = SystemClock.uptimeMillis() + 10_000L
        var previous: NativeLayout? = null
        var stableSince = 0L
        stage("$label: polling begins")
        while (SystemClock.uptimeMillis() < deadline) {
            // Explicit bounded frame advancement allows Compose remeasurement without waiting
            // indefinitely for the whole floating window/IME interaction to become Espresso-idle.
            bounded("$label frame") { compose.mainClock.advanceTimeByFrame() }
            val current = onMainWithin("$label native bounds") { nativeLayout(owner) }
            val now = SystemClock.uptimeMillis()
            if (!ready(current)) stableSince = 0L
            else if (current != previous || stableSince == 0L) stableSince = now
            else if (now - stableSince >= 350L) {
                stage("$label: settled $current")
                return current
            }
            previous = current
            SystemClock.sleep(40L)
        }
        throw AssertionError("$label did not settle within 10 seconds; last=$previous")
    }

    private fun hideKeyboard() {
        onMainWithin("hide native IME") {
            clearDialogFocus()
            dialogView?.let { ViewCompat.getWindowInsetsController(it)?.hide(WindowInsetsCompat.Type.ime()) }
        }
        awaitNativeLayout("IME hidden and window settled") { !it.imeVisible && it.imeBottom == 0 }
    }

    private fun stage(message: String) {
        val line = "${SystemClock.uptimeMillis()} $message"
        Log.i("VoiceModalUiTest", line)
        File(evidenceDirectory, "modal-ime-stages.log").appendText(line + "\n")
    }

    private fun <T> onMainWithin(label: String, action: () -> T): T {
        stage("$label: before main dispatch")
        val task = FutureTask(Callable(action))
        mainHandler.post(task)
        return awaitBounded(label, task, 3_000L)
    }

    private fun <T> bounded(label: String, timeoutMs: Long = 5_000L, action: () -> T): T {
        stage("$label: before worker dispatch")
        return awaitBounded(label, nativeWorker.submit(Callable(action)), timeoutMs)
    }

    private fun <T> awaitBounded(label: String, task: Future<T>, timeoutMs: Long): T = try {
        task.get(timeoutMs, TimeUnit.MILLISECONDS).also { stage("$label: complete") }
    } catch (error: TimeoutException) {
        task.cancel(false)
        stage("$label: TIMEOUT after $timeoutMs ms")
        throw AssertionError("$label exceeded $timeoutMs ms; see modal-ime-stages.log", error)
    } catch (error: ExecutionException) {
        stage("$label: failed ${error.cause}")
        throw (error.cause ?: error)
    }

    private fun nativeTap(x: Float, y: Float, label: String) {
        bounded(label) {
            val downTime = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0)
                    .apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                try { assertTrue(InstrumentationRegistry.getInstrumentation().uiAutomation.injectInputEvent(event, true)) }
                finally { event.recycle() }
            }
        }
    }

    private fun tapOutsideDialog() {
        val point = onMainWithin("outside dismiss point") {
            val view = requireNotNull(dialogView)
            val window = requireNotNull(generateSequence(view as View?) { it.parent as? View }
                .filterIsInstance<DialogWindowProvider>().firstOrNull()?.window)
            val decor = window.decorView
            val location = IntArray(2).also { decor.getLocationOnScreen(it) }
            val left = location[0].toFloat()
            val top = location[1].toFloat()
            val right = left + decor.width
            val bottom = top + decor.height
            val visible = Rect().also { compose.activity.window.decorView.getWindowVisibleDisplayFrame(it) }
            val slop = ViewConfiguration.get(decor.context).scaledWindowTouchSlop.toFloat()
            // A point just outside the card can still be inside Android's native window
            // touch slop. Choose exposed app content beyond the actual dialog window + slop,
            // away from the system's edge gesture region and outside the status/navigation bars.
            val candidates = listOf(
                (left + right) / 2f to top - slop - 8f,
                (left + right) / 2f to bottom + slop + 8f,
                left - slop - 8f to (top + bottom) / 2f,
                right + slop + 8f to (top + bottom) / 2f,
            )
            val outside = requireNotNull(candidates.firstOrNull { (x, y) ->
                x > visible.left && x < visible.right && y > visible.top && y < visible.bottom
            }) { "No exposed app point outside dialog bounds and touch slop: $left,$top,$right,$bottom slop=$slop visible=$visible" }
            assertTrue(outside.first < left - slop || outside.first > right + slop ||
                outside.second < top - slop || outside.second > bottom + slop)
            outside
        }
        nativeTap(point.first, point.second, "outside dismiss tap")
        bounded("outside dismiss Compose settle", 10_000) { compose.waitForIdle() }
    }

    private fun screenshot(name: String) {
        bounded("screenshot $name") {
            val bitmap = requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
            try { File(evidenceDirectory, name).outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
            finally { bitmap.recycle() }
        }
    }

    private fun close(call: RetainedModalCall) {
        onMainWithin("dismiss fixture dialog") { if (nav.currentDestination is FloatingWindow) nav.popBackStack() }
        bounded("close retained call fixture") { runBlocking { call.close() } }
    }
}

private class RetainedModalCall private constructor(
    val runtime: VoiceCallRuntime,
    val registry: VoiceSessionOwners,
    val preferences: VoicePreferences,
    private val factory: (Boolean) -> VoiceViewModel,
    val controller: VoiceController,
    private val promotions: () -> Int,
    private val mediaStarts: () -> Int,
    private val cleanup: suspend () -> Unit,
) {
    @Volatile var attachments = emptyList<VoiceViewModel>()
        private set
    @Volatile var settingsAttachment: VoiceViewModel? = null
        private set
    fun attach(): VoiceViewModel = factory(false).also { attachments = attachments + it }
    fun attachSettings(): VoiceViewModel = factory(true).also { settingsAttachment = it }
    fun assertRetained() = runBlocking {
        withContext(Dispatchers.Main.immediate) {
            val snapshot = requireNotNull(runtime.state.value)
            assertTrue(runtime.isAdmitted(snapshot.id))
            assertEquals(VoicePhase.ACTIVE, controller.state.value.phase)
            assertEquals(1, promotions())
            assertEquals(1, mediaStarts())
        }
    }
    fun assertNeverStarted() = runBlocking {
        withContext(Dispatchers.Main.immediate) {
            assertNull(runtime.state.value)
            assertEquals(0, promotions())
            assertEquals(0, mediaStarts())
        }
    }
    suspend fun close() = cleanup()

    companion object {
        suspend fun create(context: Context, linked: Boolean, startCall: Boolean = true,
            configured: Boolean = true): RetainedModalCall = withContext(Dispatchers.Main.immediate) {
            val privateFiles = File(context.cacheDir, "voice-modal-${java.util.UUID.randomUUID()}").apply { mkdirs() }
            val fixtureContext = object : ContextWrapper(context) {
                override fun getNoBackupFilesDir() = privateFiles
            }
            val json = NetworkModule.provideJson()
            val data = object : DataStore<Preferences> {
                override val data = MutableStateFlow(emptyPreferences())
                override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
                    transform(data.value).also { data.value = it }
            }
            val settings = SettingsRepository(data, json, fixtureContext)
            val client = NetworkModule.provideHttpClient(json)
            val api = OpenCodeApi(client, json, settings, MessageImageCache(fixtureContext))
            val servers = ServerRepository(data, api, json)
            val server = servers.addServer("https://modal-fixture.invalid", username = "")
            val connections = ServerConnectionStateRepository().apply { updateConfigurations(listOf(server)) }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val events = ServerEventStore(scope)
            val launch = if (linked) VoiceSessionLaunch(server.id, "ses_modal", "/project", null,
                connections.configurationRevision(server.id), 0, VoiceLaunchProcess.identity, 1, "project") else null
            if (launch != null) events.setSessions(server.id, listOf(Session(launch.sessionId, projectId = "project",
                directory = "/project", time = Session.Time(1, 1), serverId = server.id)))
            var promotions = 0
            var mediaStarts = 0
            val foreground = object : VoiceCallForeground {
                override fun start(id: String) { promotions++ }
                override suspend fun awaitReady(id: String) = Unit
                override fun finished(id: String) = Unit
            }
            val runtime = VoiceCallRuntime(foreground, scope) { "modal-call" }
            val preferences = VoicePreferences(data)
            val location = VoiceAppLocationHub()
            val appTools = VoiceAppTools(servers, events, settings, location, VoiceAppNavigation(),
                VoiceAppReadTools(api, servers, events, connections))
            val registry = VoiceSessionOwners(json, connections, fixtureContext, servers, events, preferences, runtime, location, appTools)
            fun handle() = SavedStateHandle(mapOf(
                "serverId" to launch?.serverId.orEmpty(), "sessionId" to launch?.sessionId.orEmpty(),
                "directory" to launch?.directory.orEmpty(), "workspaceId" to launch?.workspaceId.orEmpty(),
                "configurationRevision" to (launch?.configurationRevision ?: -1L),
                "locationRevision" to (launch?.locationRevision ?: -1L),
                "launchProcess" to launch?.processIdentity.orEmpty(),
                "sessionCreatedAt" to (launch?.sessionCreatedAt ?: -1L), "sessionProjectId" to launch?.sessionProjectId.orEmpty(),
            ))
            val model = VoiceModel("gpt-live-1", "openai", listOf("webrtc"), true)
            val models: suspend (() -> Boolean) -> VoiceModels = { VoiceModels(listOf(model), model.model) }
            fun attachment(settingsPage: Boolean) = VoiceViewModel(
                json, connections, if (settingsPage) SavedStateHandle() else handle(), fixtureContext,
                servers, events, preferences, registry, settings,
            ).also {
                VoiceController::class.java.getDeclaredField("models").apply { isAccessible = true }.set(it.controller, models)
            }
            val bootstrapStore = ViewModelStore()
            val original = attachment(false).also { bootstrapStore.put("voice", it) }
            withTimeout(2_000) { original.setup.first { it.preferencesLoaded } }
            val media: suspend (VoiceModel, String, String, Boolean, () -> Boolean, () -> Unit,
                (VoiceTranscriptUpdate) -> Unit) -> Unit = { _, _, _, _, current, ready, _ ->
                mediaStarts++
                assertTrue(current())
                val identity = requireNotNull(original.controller.activeCallIdentity())
                runtime.run(launch, MutableStateFlow(VoiceCallStatus(VoiceCallPhase.ACTIVE)),
                    original.controller::stop, { true }, ownerCallId = identity.id) { ready(); awaitCancellation() }
            }
            VoiceController::class.java.getDeclaredField("call").apply { isAccessible = true }.set(original.controller, media)
            original.controller.executionMode(false)
            original.controller.open()
            withTimeout(2_000) { original.controller.state.first { it.loaded && it.phase == VoicePhase.IDLE } }
            if (startCall) {
                original.controller.credentialReady(true)
                original.controller.permissionResult(requireNotNull(original.controller.permissionRequest()), true)
                withTimeout(2_000) { original.controller.state.first { it.phase == VoicePhase.ACTIVE } }
                bootstrapStore.clear()
            } else if (configured) {
                // Synthetic local key storage only; catalog and all media I/O above stay fakes.
                original.useKey("fixture-saved-key".toCharArray())
                withTimeout(5_000) { original.phoneState.first { it.ready } }
                withTimeout(5_000) { original.controller.state.first { it.loaded && it.phase == VoicePhase.IDLE && it.credentialReady } }
                val saved = CompletableDeferred<Unit>()
                original.finishSetup { saved.complete(Unit) }
                withTimeout(5_000) { saved.await() }
            }
            RetainedModalCall(runtime, registry, preferences, ::attachment, original.controller, { promotions }, { mediaStarts }) {
                withContext(Dispatchers.Main.immediate) {
                    runtime.state.value?.let { runtime.end(it.id) }
                    withTimeout(2_000) { runtime.state.first { it == null } }
                    original.closePresentation()
                    bootstrapStore.clear()
                    scope.cancel()
                    client.close()
                    privateFiles.deleteRecursively()
                }
            }
        }
    }
}
