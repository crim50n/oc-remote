package dev.minios.ocremote.voice

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.data.api.PermissionRequest
import dev.minios.ocremote.data.voice.VoiceCredentialSource
import dev.minios.ocremote.data.voice.VoiceTranscriptMessage
import dev.minios.ocremote.data.voice.VoiceTranscriptRole
import dev.minios.ocremote.data.voice.VoiceModel
import dev.minios.ocremote.ui.screens.server.VoiceCallSurface
import dev.minios.ocremote.ui.screens.server.VoiceCallOrb
import dev.minios.ocremote.ui.screens.server.VoicePhase
import dev.minios.ocremote.ui.screens.server.VoiceSessionLaunch
import dev.minios.ocremote.ui.screens.server.VoiceSetupState
import dev.minios.ocremote.ui.screens.server.VoiceUiState
import dev.minios.ocremote.ui.screens.server.VoicePhoneAccessState
import dev.minios.ocremote.ui.screens.server.VoiceSetupSurface
import dev.minios.ocremote.ui.screens.server.VoiceSavedKeyStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import kotlin.math.abs

/** Synthetic call state only: never grants microphone access or contacts a model/provider. */
class VoiceCallSurfaceTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val setup = VoiceSetupState(sessionTitle = "Calling session",
        launch = VoiceSessionLaunch("a", "ses_a", "/repo", null, 1, 0,
            sessionCreatedAt = 10, sessionProjectId = "project-a"),
        preferencesLoaded = true, preferredModel = "gpt-live", sessionNavigationAvailable = true)
    private fun text(id: Int) = compose.onNodeWithText(context.getString(id))

    @Test fun sessionNavigationIconIsAvailableIdleActiveAndEndedAndOnlyRequestsLinkedChat() {
        val state = mutableStateOf(VoiceUiState())
        val attempted = mutableStateOf(false)
        var chatRequests = 0
        var mediaActions = 0
        compose.setContent {
            MaterialTheme {
                VoiceCallSurface(
                    state.value,
                    setup,
                    attempted = attempted.value,
                    onOpenSession = { chatRequests++ },
                    onStart = { mediaActions++ },
                    onEnd = { mediaActions++ },
                    onClose = { mediaActions++ },
                    onMute = { mediaActions++ },
                    onSpeaker = { mediaActions++ },
                )
            }
        }
        // The coding callback defaults to the existing exact-session handoff, not Back.
        compose.onNodeWithTag("voiceOpenCodingSession").assertIsDisplayed().assertIsEnabled()
            .assertHeightIsAtLeast(48.dp).performClick()
        compose.runOnIdle { state.value = state.value.copy(phase = VoicePhase.ACTIVE) }
        compose.onNodeWithTag("voiceOpenCodingSession").assertIsDisplayed().assertIsEnabled().performClick()
        compose.runOnIdle {
            state.value = state.value.copy(phase = VoicePhase.IDLE)
            attempted.value = true
        }
        compose.onNodeWithTag("voiceOpenCodingSession").assertIsDisplayed().assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(3, chatRequests)
            assertEquals(0, mediaActions)
        }
    }

    @Test fun idleAudioAndMessagesAreEnabledWhileUnavailableLinkedChatStaysDisabled() {
        val state = mutableStateOf(VoiceUiState())
        val target = mutableStateOf(setup.copy(sessionNavigationAvailable = false))
        var mute = 0
        var speaker = 0
        var session = 0
        var collapse = 0
        var close = 0
        var start = 0
        compose.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Box(Modifier.background(MaterialTheme.colorScheme.surface)) {
                    VoiceCallSurface(state.value, target.value, canStart = true,
                        onMute = { mute++ }, onSpeaker = { speaker++ }, onOpenSession = { session++ },
                        onCollapse = { collapse++ }, onClose = { close++ }, onStart = { start++ })
                }
            }
        }
        fun brightestIcon(tag: String): Float {
            val pixels = compose.onNodeWithTag(tag).captureToImage().toPixelMap()
            var brightest = 0f
            for (y in 0 until pixels.height) for (x in 0 until pixels.width) {
                val pixel = pixels[x, y]
                brightest = maxOf(brightest, pixel.red, pixel.green, pixel.blue)
            }
            return brightest
        }
        for (tag in listOf("voiceCompactMute", "voiceCompactSpeaker")) {
            compose.onNodeWithTag(tag).assertIsDisplayed().assertIsEnabled().performClick()
        }
        compose.onNodeWithTag("voiceOpenCodingSession").assertIsDisplayed().assertIsNotEnabled()
            .performTouchInput { click(center) }
        val disabledLinkedChat = brightestIcon("voiceOpenCodingSession")
        compose.onNodeWithTag("voiceTextInput").assertDoesNotExist()
        compose.onNodeWithTag("voiceCompactOpenConversation").assertIsDisplayed().assertIsEnabled().performClick()
        compose.onNodeWithTag("voiceTextInput").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithTag("voiceCompactCollapse").assertIsEnabled().performClick()
        compose.onNodeWithTag("voiceCompactClose").assertIsEnabled().performClick()
        compose.onNodeWithTag("voiceCompactEnd").assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(1, mute)
            assertEquals(1, speaker)
            assertEquals(0, session)
            assertEquals(1, collapse)
            assertEquals(1, close)
            assertEquals(1, start)
            state.value = state.value.copy(phase = VoicePhase.ACTIVE, speakerAvailable = true)
            target.value = target.value.copy(sessionNavigationAvailable = true)
        }
        compose.onNodeWithTag("voiceCompactClose").assertDoesNotExist()
        for (tag in listOf("voiceCompactMute", "voiceCompactSpeaker",
            "voiceCompactOpenConversation", "voiceOpenCodingSession")) {
            compose.onNodeWithTag(tag).assertIsEnabled()
        }
        assertTrue("Unavailable linked chat must be visibly dimmer than its enabled state",
            disabledLinkedChat + 0.15f < brightestIcon("voiceOpenCodingSession"))
        compose.onNodeWithTag("voiceCompactMute").performClick()
        compose.onNodeWithTag("voiceCompactSpeaker").performClick()
        compose.onNodeWithTag("voiceOpenCodingSession").performClick()
        compose.runOnIdle { assertEquals(2, mute); assertEquals(2, speaker); assertEquals(1, session) }
    }

    @Test fun activeCallSettingsTogglePreservesTheCallAndFullSetupRemainsExplicit() {
        val state = mutableStateOf(VoiceUiState(selected = "gpt-live-1", phase = VoicePhase.ACTIVE,
            callGeneration = 42))
        val shown = mutableStateOf(false)
        var toggles = 0
        var setupRequests = 0
        var mediaActions = 0
        compose.setContent {
            MaterialTheme {
                VoiceCallSurface(state.value, setup,
                    showBackendAnswers = shown.value,
                    onShowBackendAnswers = { shown.value = it; toggles++ },
                    onSetup = { setupRequests++ },
                    onStart = { mediaActions++ }, onEnd = { mediaActions++ },
                    onClose = { mediaActions++ }, onMute = { mediaActions++ },
                    onSpeaker = { mediaActions++ })
            }
        }
        fun captureSettings(name: String) {
            val bitmap = compose.onNode(isPopup()).captureToImage().asAndroidBitmap()
            val directory = java.io.File(context.cacheDir, "voice-ui-verification").also { it.mkdirs() }
            java.io.File(directory, name).outputStream().use {
                assertTrue(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
        }
        val settings = compose.onNodeWithTag("voiceCallSettings")
        settings.assertIsDisplayed().assertHeightIsAtLeast(48.dp).performClick()
        compose.onNodeWithTag("voiceCallBackendAnswers").assertIsOff()
        compose.waitForIdle()
        captureSettings("call-settings-backend-off.png")
        compose.onNodeWithTag("voiceCallBackendAnswers").performClick()
        compose.waitForIdle()
        compose.runOnIdle {
            assertTrue(shown.value)
            assertEquals(1, toggles)
            assertEquals(0, setupRequests)
            assertEquals(0, mediaActions)
            assertEquals(VoicePhase.ACTIVE, state.value.phase)
            assertEquals(42L, state.value.callGeneration)
        }
        settings.performClick()
        compose.onNodeWithTag("voiceCallBackendAnswers").assertIsOn()
        compose.waitForIdle()
        captureSettings("call-settings-backend-on.png")
        compose.onNodeWithTag("voiceCallBackendAnswers").performClick()
        compose.waitForIdle()
        compose.runOnIdle {
            assertEquals(false, shown.value)
            assertEquals(2, toggles)
            assertEquals(0, setupRequests)
            assertEquals(0, mediaActions)
        }
        settings.performClick()
        compose.onNodeWithTag("voiceCallBackendAnswers").assertIsDisplayed()
        compose.runOnIdle { state.value = state.value.copy(phase = VoicePhase.STOPPING) }
        compose.waitForIdle()
        compose.onNodeWithTag("voiceCallBackendAnswers").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(0, setupRequests)
            assertEquals(2, toggles)
            state.value = state.value.copy(phase = VoicePhase.ACTIVE)
        }
        settings.performClick()
        compose.onNodeWithTag("voiceCallFullSetup").assertIsDisplayed().performClick()
        compose.waitForIdle()
        compose.runOnIdle {
            assertEquals(1, setupRequests)
            assertEquals(0, mediaActions)
            state.value = state.value.copy(phase = VoicePhase.IDLE)
        }
        settings.performClick()
        compose.onNodeWithTag("voiceCallBackendAnswers").assertDoesNotExist()
        compose.runOnIdle { assertEquals(2, setupRequests) }
    }

    @Test fun expandedLongTranscriptScrollsBelowFixedCompactCallControls() {
        val dark = mutableStateOf(false)
        val reply = (1..18).joinToString("\n\n") { section ->
            "Раздел $section. Проверяю структуру проекта и текущее состояние сессии. ".repeat(4)
        }
        val messages = listOf(
            VoiceTranscriptMessage(1, VoiceTranscriptRole.USER, "Расскажи о текущей сессии и плане проверки."),
            VoiceTranscriptMessage(2, VoiceTranscriptRole.ASSISTANT, reply))
        compose.setContent {
            MaterialTheme(colorScheme = if (dark.value) androidx.compose.material3.darkColorScheme()
                else androidx.compose.material3.lightColorScheme()) {
                Box(Modifier.size(360.dp, 640.dp)) {
                    VoiceCallSurface(VoiceUiState(selected = "gpt-live-1", phase = VoicePhase.ACTIVE,
                        transcript = messages), setup)
                }
            }
        }
        compose.onNodeWithTag("voiceCompactOpenConversation").performClick()
        val orb = compose.onNodeWithTag("voiceCallOrb", useUnmergedTree = true)
        val viewport = compose.onNodeWithTag("voiceTranscriptViewport")
        val controls = compose.onNodeWithTag("voiceCallControls")
        val fixedOrb = orb.getUnclippedBoundsInRoot()
        val fixedControls = controls.getUnclippedBoundsInRoot()
        assertEquals(56.dp, fixedOrb.right - fixedOrb.left)
        assertTrue(viewport.getUnclippedBoundsInRoot().top >= fixedControls.bottom)
        fun axis() = viewport.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        fun scrollTo(position: Float) {
            val delta = position - axis().value()
            if (abs(delta) >= 1f) viewport.performSemanticsAction(SemanticsActions.ScrollBy) { assertTrue(it(0f, delta)) }
            compose.waitUntil(5_000) { abs(axis().value() - position) < 1f }
        }
        for (isDark in listOf(false, true)) {
            compose.runOnIdle { dark.value = isDark }
            compose.waitForIdle()
            assertTrue("The fixture must really scroll", axis().maxValue().isFinite() && axis().maxValue() > 0f)
            scrollTo(0f)
            compose.onNodeWithTag("voiceTranscriptMessage-1").assertIsDisplayed()
            scrollTo(axis().maxValue() / 2f)
            assertTrue(axis().value() > 0f && axis().value() < axis().maxValue())
            assertEquals(fixedOrb, orb.getUnclippedBoundsInRoot())
            assertEquals(fixedControls, controls.getUnclippedBoundsInRoot())
            compose.onNodeWithTag("voiceCompactEnd").assertIsDisplayed().assertIsEnabled()
            compose.onNodeWithTag("voiceCompactCollapse").assertIsDisplayed().assertIsEnabled()
            compose.onNodeWithTag("voiceTextInput").assertIsDisplayed()
        }
    }

    @Test fun visibleOrbKeepsMovingBeforeDuringAndAfterTheCall() {
        compose.mainClock.autoAdvance = false
        val phase = mutableStateOf(VoicePhase.ACTIVE)
        compose.setContent {
            MaterialTheme {
                Box(Modifier.size(200.dp).background(Color.Magenta).testTag("voiceOrbFixture")) {
                    VoiceCallOrb(phase.value, muted = false, modifier = Modifier.fillMaxSize())
                }
            }
        }
        fun dialSamples(): List<Color> {
            val pixels = compose.onNodeWithTag("voiceOrbFixture").captureToImage().toPixelMap()
            return buildList {
                for (x in 10..40) for (y in 10..40) add(pixels[pixels.width * x / 50, pixels.height * y / 50])
            }
        }
        for (live in listOf(VoicePhase.ACTIVE, VoicePhase.CONNECTING)) {
            compose.runOnIdle { phase.value = live }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            val before = dialSamples()
            compose.mainClock.advanceTimeBy(2_000)
            compose.waitForIdle()
            assertNotEquals("$live must animate the rendered dial", before, dialSamples())
        }
        for (inactive in listOf(VoicePhase.IDLE, VoicePhase.LOADING, VoicePhase.STOPPING)) {
            compose.runOnIdle { phase.value = inactive }
            // Allow the glyph crossfade to finish, then check that the remaining orbit still moves.
            compose.mainClock.advanceTimeBy(600)
            compose.waitForIdle()
            val before = dialSamples()
            assertTrue("$inactive keeps a visible dial", before.any { it != Color.Magenta })
            compose.mainClock.advanceTimeBy(2_000)
            compose.waitForIdle()
            assertNotEquals("$inactive must keep a moving orbit", before, dialSamples())
        }
    }

    @Test fun activeCallHasCompactControlsAndExplicitTextExpansionWithoutSetupClutter() {
        var ends = 0
        compose.setContent {
            MaterialTheme {
                VoiceCallSurface(VoiceUiState(selected = "gpt-live", phase = VoicePhase.ACTIVE,
                    transcript = listOf(VoiceTranscriptMessage(1, VoiceTranscriptRole.ASSISTANT, "Private transcript fixture"))), setup, onEnd = { ends++ })
            }
        }
        compose.onNodeWithText("Calling session").assertIsDisplayed()
        text(R.string.voice_active).assertDoesNotExist()
        text(R.string.voice_access).assertDoesNotExist()
        text(R.string.voice_data_flow_hint).assertDoesNotExist()
        text(R.string.voice_coding_choice).assertDoesNotExist()
        compose.onNodeWithText("Private transcript fixture").assertDoesNotExist()
        compose.onNodeWithTag("voiceCompactOpenConversation").performClick()
        compose.onNodeWithText("Private transcript fixture").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription(context.getString(R.string.voice_mute)).assertIsEnabled().assertHeightIsAtLeast(48.dp)
        compose.onNodeWithContentDescription(context.getString(R.string.voice_end)).assertIsEnabled().assertHeightIsAtLeast(48.dp).performClick()
        compose.runOnIdle { assertEquals(1, ends) }
    }

    @Test fun pendingPermissionUsesAnExplicitSessionHandoffNotASecondApprovalForm() {
        var opens = 0
        compose.setContent {
            MaterialTheme {
                VoiceCallSurface(VoiceUiState(selected = "gpt-live", phase = VoicePhase.ACTIVE,
                    pendingPermissions = listOf(PermissionRequest("per_1", "ses_a", "edit"))),
                    setup, onOpenSession = { opens++ })
            }
        }
        text(R.string.voice_review_permissions).assertIsDisplayed().assertIsEnabled().assertHasClickAction().performClick()
        compose.runOnIdle { assertEquals(1, opens) }
        text(R.string.voice_access).assertDoesNotExist()
        compose.onNodeWithContentDescription(context.getString(R.string.voice_end)).assertIsDisplayed().assertIsEnabled()
    }

    @Test fun settingsConfigurationHasNoScopeOrServerCredentialPicker() {
        compose.setContent {
            MaterialTheme {
                VoiceSetupSurface(VoiceUiState(), VoiceSetupState(preferencesLoaded = true),
                    VoicePhoneAccessState(), onClose = {}, onModel = {},
                    onRefresh = {}, onKey = { _ -> }, onDeleteKey = {}, onDone = {})
            }
        }
        text(R.string.voice_data_flow_hint).assertDoesNotExist()
        text(R.string.voice_reasoning_choose_source).assertDoesNotExist()
        text(R.string.voice_scope_application).assertDoesNotExist()
        text(R.string.voice_scope_server_select).assertDoesNotExist()
        text(R.string.voice_start).assertDoesNotExist()
        text(R.string.voice_choose_session).assertDoesNotExist()
        text(R.string.voice_coding_choice).assertDoesNotExist()
        text(R.string.voice_setup_done).assertIsNotEnabled()
        text(R.string.settings_show_voice_backend_answers).assertExists().performScrollTo().assertIsDisplayed()
        compose.waitForIdle()
        val image = compose.onRoot().captureToImage().asAndroidBitmap()
        val directory = java.io.File(context.cacheDir, "voice-ui-verification").also { it.mkdirs() }
        java.io.File(directory, "voice-setup-backend-answer-toggle.png").outputStream().use {
            assertTrue(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    @Test fun phoneSetupDoneWaitsForAutomaticSavedKeyAndModelReadinessWithoutManualUseStep() {
        val model = VoiceModel("gpt-live-1", "openai", listOf("webrtc"), true)
        val state = mutableStateOf(VoiceUiState(loaded = true, selected = model.model,
            models = listOf(model), transport = "webrtc", credentialReady = false,
            credentialSource = VoiceCredentialSource.PHONE_OPENAI_KEY))
        val phone = mutableStateOf(VoicePhoneAccessState(busy = true))
        var done = 0
        compose.setContent {
            MaterialTheme {
                VoiceSetupSurface(state.value, setup.copy(preferredModel = model.model), phone.value,
                    onClose = {}, onModel = {}, onRefresh = {}, onKey = { _ -> },
                    onDeleteKey = {}, onDone = { done++ })
            }
        }
        text(R.string.voice_setup_done).assertIsNotEnabled()
        text(R.string.voice_key_loading).performScrollTo().assertIsDisplayed()
        compose.runOnIdle {
            phone.value = VoicePhoneAccessState(saved = VoiceSavedKeyStatus.AVAILABLE, useSaved = true)
            state.value = state.value.copy(credentialReady = true)
        }
        text(R.string.voice_saved_selected).performScrollTo().assertIsDisplayed()
        text(R.string.voice_setup_done).assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, done) }
        compose.runOnIdle { phone.value = VoicePhoneAccessState(saved = VoiceSavedKeyStatus.CORRUPT) }
        text(R.string.voice_setup_done).assertIsNotEnabled()
    }

    @Test fun playbackSaturationIsVisibleWithoutDisablingActiveCallControls() {
        var ends = 0
        var mutes = 0
        compose.setContent {
            MaterialTheme {
                VoiceCallSurface(VoiceUiState(phase = VoicePhase.ACTIVE, playbackLimited = true), setup,
                    onEnd = { ends++ }, onMute = { mutes++ })
            }
        }
        text(R.string.voice_playback_limited_short).assertIsDisplayed()
        text(R.string.voice_playback_limited).assertDoesNotExist()
        val end = compose.onNodeWithContentDescription(context.getString(R.string.voice_end))
        val mute = compose.onNodeWithContentDescription(context.getString(R.string.voice_mute))
        end.assertIsDisplayed().assertIsEnabled()
        mute.assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithTag("voiceCallErrorSummary").assertHasClickAction().performClick()
        compose.onNodeWithTag("voiceCallErrorDetails").assertIsDisplayed()
        text(R.string.voice_playback_limited).assertIsDisplayed()
        text(R.string.close).performClick()
        compose.onNodeWithTag("voiceCallErrorDetails").assertDoesNotExist()
        text(R.string.voice_playback_limited_short).assertIsDisplayed()
        mute.assertIsDisplayed().assertIsEnabled().performClick()
        end.assertIsDisplayed().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, mutes); assertEquals(1, ends) }
    }
}
