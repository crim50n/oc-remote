package dev.minios.ocremote.voice

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.data.voice.*
import dev.minios.ocremote.ui.screens.server.*
import dev.minios.ocremote.ui.screens.chat.DictationRecordingBar
import dev.minios.ocremote.ui.screens.chat.DictationMicButton
import dev.minios.ocremote.ui.screens.chat.DictationState
import dev.minios.ocremote.ui.screens.chat.DictationPhase
import dev.minios.ocremote.ui.screens.chat.WorkActivityBadge
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Network
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt

/** Actual rendering/gestures with synthetic telemetry; no microphone, provider or coding task. */
class VoiceLiquidUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val setup = VoiceSetupState(sessionTitle = "OC Remote", preferredModel = "gpt-live-1",
        launch = VoiceSessionLaunch("server", "session", "/repo", null, 1, 0), preferencesLoaded = true)
    private val messages = listOf(
        VoiceTranscriptMessage(1, VoiceTranscriptRole.USER, "Проверь последнюю сборку", VoiceTranscriptOrigin.TEXT),
        VoiceTranscriptMessage(2, VoiceTranscriptRole.ASSISTANT, "Internal tool result", VoiceTranscriptOrigin.TEXT),
        VoiceTranscriptMessage(3, VoiceTranscriptRole.ASSISTANT, "Сборка завершена. Ошибок не обнаружено."))
    private val active = VoiceUiState(phase = VoicePhase.ACTIVE, selected = "gpt-live-1", transcript = messages)
    private fun shot(name: String, tag: String? = null) {
        val bitmap = (if (tag == null) compose.onRoot() else compose.onNodeWithTag(tag, useUnmergedTree = true))
            .captureToImage().asAndroidBitmap()
        val dir = File(compose.activity.cacheDir, "liquid-voice-ui").also { it.mkdirs() }
        File(dir,name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG,100,it) }
    }
    private fun settle() { compose.mainClock.advanceTimeBy(1200); compose.waitForIdle() }
    private fun captureLayer(layer: GraphicsLayer): Bitmap {
        // Window screenshots flatten alpha; retain the actual hardware layer on transparent pixels.
        val image = runBlocking { withContext(Dispatchers.Main) { layer.toImageBitmap() } }
        return image.asAndroidBitmap().copy(Bitmap.Config.ARGB_8888, false)
    }
    private fun alpha(bitmap: Bitmap): IntArray = IntArray(bitmap.width * bitmap.height).also { pixels ->
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        for (i in pixels.indices) pixels[i] = pixels[i] ushr 24
    }
    private fun assertOpaqueCircle(bitmap: Bitmap, label: String) {
        assertEquals("$label uses a square drawing area", bitmap.width, bitmap.height)
        val mask = alpha(bitmap)
        var farthestInside = 0f
        var nearestOutside = Float.POSITIVE_INFINITY
        fun radiusSquared(index: Int): Float {
            val x = index % bitmap.width + 0.5f - bitmap.width / 2f
            val y = index / bitmap.width + 0.5f - bitmap.height / 2f
            return x * x + y * y
        }
        for (index in mask.indices) {
            val radius = radiusSquared(index)
            if (mask[index] >= 128) farthestInside = maxOf(farthestInside, radius)
            else nearestOutside = minOf(nearestOutside, radius)
        }
        assertTrue("$label has an opaque body and transparent exterior", farthestInside > 0f && nearestOutside.isFinite())
        // A rasterized circle may differ at its one-pixel AA edge; lobes must not survive this bound.
        val radialSpread = sqrt(farthestInside) - sqrt(nearestOutside)
        assertTrue("$label must stay round; radial spread=$radialSpread px", radialSpread <= 1.25f)
        val innerRadius = (sqrt(nearestOutside) - 2f).coerceAtLeast(0f)
        assertTrue("$label blocks the transcript throughout its interior", mask.indices.all { index ->
            radiusSquared(index) >= innerRadius * innerRadius || mask[index] == 255
        })
    }

    @Test fun explicitExpansionKeepsTheCompactOrbAndCallActionsInPlace() {
        compose.mainClock.autoAdvance = false
        compose.setContent { OpenCodeTheme(darkTheme = true) { Box(Modifier.size(360.dp, 620.dp)) {
            VoiceCallSurface(active, setup)
        } } }
        settle()
        val orb = compose.onNodeWithTag("voiceCompactOrb")
        val controls = compose.onNodeWithTag("voiceCallControls")
        val before = orb.getUnclippedBoundsInRoot()
        val actions = controls.getUnclippedBoundsInRoot()
        assertEquals(56.dp, before.right - before.left)
        compose.onNodeWithTag("voiceTranscriptViewport").assertDoesNotExist()
        compose.onNodeWithTag("voiceCompactOpenConversation").performClick(); settle()
        compose.onNodeWithTag("voiceTranscriptViewport").assertIsDisplayed()
        compose.onNodeWithTag("voiceTextInput").assertIsDisplayed()
        assertEquals(before, orb.getUnclippedBoundsInRoot())
        assertEquals(actions, controls.getUnclippedBoundsInRoot())
        compose.onNodeWithTag("voiceOrbGestureSurface").assertDoesNotExist()
        shot("compact-expanded.png")
        compose.onNodeWithTag("voiceCompactOpenConversation").performClick(); settle()
        compose.onNodeWithTag("voiceTextInput").assertDoesNotExist()
        compose.onNodeWithTag("voiceTranscriptViewport").assertDoesNotExist()
        assertEquals(before, orb.getUnclippedBoundsInRoot())
    }

    @Test fun textModeSendsToTheSameConversationAndHangupRemovesEditing() {
        val state = mutableStateOf(active)
        compose.setContent { OpenCodeTheme { VoiceCallSurface(state.value,setup,
            onTextChanged = { state.value=state.value.copy(textDraft=it) },
            onSendText = { state.value=state.value.copy(textDraft="", textSentCount=state.value.textSentCount+1) }) } }
        compose.onNodeWithTag("voiceTextInput").assertDoesNotExist()
        compose.onNodeWithTag("voiceCompactOpenConversation").performClick()
        compose.onNodeWithTag("voiceTranscriptViewport").assertIsDisplayed()
        compose.onNodeWithTag("voiceTextInput").performTextInput("Проверь тесты")
        compose.onNodeWithTag("voiceTextSend").assertIsEnabled().performClick()
        compose.onAllNodesWithTag("voiceTranscriptViewport").assertCountEquals(1)
        compose.runOnIdle { state.value=state.value.copy(phase=VoicePhase.IDLE) }
        compose.onNodeWithTag("voiceTextInput").assertDoesNotExist()
        compose.onNodeWithTag("voiceTextSend").assertDoesNotExist()
        compose.onNodeWithText("Internal tool result").assertDoesNotExist()
        compose.onNodeWithText(compose.activity.getString(dev.minios.ocremote.R.string.voice_text_start_hint)).assertDoesNotExist()
        compose.onNodeWithText(compose.activity.getString(dev.minios.ocremote.R.string.voice_transcript_title)).assertDoesNotExist()
    }

    @Test fun scrollingTextNeverHidesModalDismissOrCallControls() {
        compose.setContent { OpenCodeTheme(darkTheme = true) { Box(Modifier.size(360.dp, 620.dp)) {
            VoiceCallSurface(active.copy(transcript = (1..30).map {
                VoiceTranscriptMessage(it.toLong(), if (it % 2 == 0) VoiceTranscriptRole.ASSISTANT else VoiceTranscriptRole.USER,
                    "Реплика $it. ".repeat(12)) }), setup)
        } } }
        compose.onNodeWithTag("voiceCompactOpenConversation").performClick()
        val top = compose.onNodeWithTag("voiceTopPanel")
        val controls = compose.onNodeWithTag("voiceCallControls")
        val topBounds = top.getUnclippedBoundsInRoot()
        val controlsBounds = controls.getUnclippedBoundsInRoot()
        val viewport = compose.onNodeWithTag("voiceTranscriptViewport")
        viewport.performTouchInput { swipeDown(durationMillis = 600) }
        compose.waitForIdle()
        viewport.performTouchInput { swipeUp(durationMillis = 600) }
        compose.waitForIdle()
        assertEquals(topBounds, top.getUnclippedBoundsInRoot())
        assertEquals(controlsBounds, controls.getUnclippedBoundsInRoot())
        compose.onNodeWithTag("voiceCompactCollapse").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithTag("voiceCompactEnd").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithTag("voiceTextInput").assertIsDisplayed()
    }

    @Test fun responseNeverChangesTheCircularMaskAndMicrophoneExpansionRemainsModest() {
        compose.mainClock.autoAdvance = false
        val levels = mutableStateOf(VoiceAudioLevels())
        val working = mutableStateOf(false)
        val muted = mutableStateOf(false)
        val standby = mutableStateOf(false)
        lateinit var orbLayer: GraphicsLayer
        compose.setContent { OpenCodeTheme(darkTheme = true) {
            val layer = rememberGraphicsLayer()
            SideEffect { orbLayer = layer }
            Box(Modifier.size(240.dp).drawWithContent {
                layer.record { this@drawWithContent.drawContent() }
                drawLayer(layer)
            }) {
                VoiceCallOrb(VoicePhase.ACTIVE, muted.value, Modifier.fillMaxSize(),
                    working = working.value, levels = levels.value, standby = standby.value)
            }
        } }
        settle()
        fun capture(): Bitmap = captureLayer(orbLayer)
        fun save(name: String, bitmap: Bitmap) {
            val directory = File(compose.activity.cacheDir, "liquid-voice-ui").also { it.mkdirs() }
            File(directory, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        fun assertSameMask(message: String, first: IntArray, second: IntArray) {
            assertEquals(first.size, second.size)
            // GPU snapshots can round coverage at an antialiased pixel up or down by one.
            assertTrue(message, first.indices.all { kotlin.math.abs(first[it] - second[it]) <= 1 })
        }
        val initial = capture()
        val quiet = alpha(initial)
        save("orb-quiet.png", initial)
        assertTrue("The captured orb contains nonzero alpha", quiet.any { it > 0 })
        assertTrue("Transparent capture preserves the antialiased shell", quiet.any { it in 1..254 })
        val corners = listOf(0, initial.width - 1, quiet.size - initial.width, quiet.lastIndex)
        assertTrue("No window background is included in the capture", corners.all { quiet[it] == 0 })
        assertOpaqueCircle(initial, "Idle orb")

        compose.runOnIdle { working.value = true; levels.value = VoiceAudioLevels(assistant = 1f) }
        settle()
        val busy = capture()
        assertEquals(initial.width, busy.width)
        assertEquals(initial.height, busy.height)
        val busyAlpha = alpha(busy)
        save("orb-agent.png", busy)
        assertSameMask("The response does not change the mask, including its antialiased edge", quiet, busyAlpha)
        assertFalse("The response does change the internal drawing", initial.sameAs(busy))

        compose.runOnIdle { muted.value = true }
        settle()
        val mutedReply = capture()
        assertSameMask("Muting the microphone does not suppress or enlarge the reply", quiet, alpha(mutedReply))
        save("orb-assistant-mic-off.png", mutedReply)
        compose.runOnIdle { levels.value = VoiceAudioLevels(user = 1f, assistant = 1f) }
        settle()
        assertSameMask("Muted input is ignored even if telemetry has not cleared", quiet, alpha(capture()))
        compose.runOnIdle { muted.value = false }
        settle()
        val overlap = capture()
        assertTrue("Mic input also expands the orb while the assistant is speaking",
            alpha(overlap).count { it > 0 } > quiet.count { it > 0 })
        save("orb-overlap.png", overlap)
        compose.runOnIdle {
            muted.value = false
            standby.value = true
            levels.value = VoiceAudioLevels(user = 0.35f)
        }
        settle()
        val standbyInput = capture()
        assertTrue("Your voice animates the orb even before leaving standby",
            alpha(standbyInput).count { it > 0 } > quiet.count { it > 0 })
        save("orb-user-waking.png", standbyInput)
        compose.runOnIdle { standby.value = false }

        compose.runOnIdle { levels.value = VoiceAudioLevels(user = 0.25f); working.value = false }
        settle()
        val quietUser = capture()
        save("orb-user-quiet.png", quietUser)
        assertOpaqueCircle(quietUser, "Quiet user orb")
        val quietArea = quiet.count { it > 0 }
        val quietUserArea = alpha(quietUser).count { it > 0 }
        // A modest real level must visibly expand the footprint, not only alter inner lighting.
        assertTrue("Quiet user footprint $quietUserArea must exceed idle $quietArea by at least 5%",
            quietUserArea >= quietArea * 1.05f)

        compose.runOnIdle { levels.value = VoiceAudioLevels(user = 1f, assistant = 0f); working.value = false }
        settle()
        val user = capture()
        assertEquals(initial.width, user.width)
        assertEquals(initial.height, user.height)
        save("orb-user.png", user)
        assertOpaqueCircle(user, "Full user orb")
        val fullArea = alpha(user).count { it > 0 }
        assertTrue("Only user audio enlarges the silhouette", fullArea > quietUserArea)
        assertTrue("Even full speech stays within a 6% radial expansion", fullArea <= quietArea * 1.14f)
        compose.mainClock.advanceTimeBy(400); compose.waitForIdle()
        val laterUser = capture()
        save("orb-user-later.png", laterUser)
        assertSameMask("A constant user level scales one circle without phase-driven deformation", alpha(user), alpha(laterUser))
    }

    @Test fun smallOrbKeepsItsShellWhileIdleAndReplyMoveAcrossBothThemes() {
        compose.mainClock.autoAdvance = false
        val dark = mutableStateOf(true)
        val layers = arrayOfNulls<GraphicsLayer>(2)
        compose.setContent { OpenCodeTheme(darkTheme = dark.value) {
            Surface(Modifier.testTag("smallOrbFrames"), color = MaterialTheme.colorScheme.background) {
                Row(Modifier.padding(8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    for (index in 0..1) {
                        val layer = rememberGraphicsLayer()
                        SideEffect { layers[index] = layer }
                        Box(Modifier.size(80.dp).drawWithContent {
                            layer.record { this@drawWithContent.drawContent() }
                            drawLayer(layer)
                        }) {
                            VoiceCallOrb(VoicePhase.ACTIVE, false, Modifier.fillMaxSize(),
                                working = index == 1,
                                levels = VoiceAudioLevels(assistant = if (index == 1) 0.35f else 0f))
                        }
                    }
                }
            }
        } }
        for (isDark in listOf(true, false)) {
            compose.runOnIdle { dark.value = isDark }
            settle()
            val theme = if (isDark) "dark" else "light"
            var previous: List<Bitmap>? = null
            val movingIntervals = IntArray(2)
            repeat(5) { frame ->
                if (frame > 0) { compose.mainClock.advanceTimeBy(200); compose.waitForIdle() }
                val images = layers.map { captureLayer(requireNotNull(it)) }
                images.forEachIndexed { index, bitmap -> assertOpaqueCircle(bitmap, "$theme frame $frame orb $index") }
                val quiet = alpha(images[0])
                val reply = alpha(images[1])
                assertArrayEquals("$theme frame $frame: reply keeps the complete antialiased silhouette", quiet, reply)
                assertFalse("$theme frame $frame: reply changes the inner field", images[0].sameAs(images[1]))
                previous?.let { old -> images.forEachIndexed { index, image ->
                    if (!old[index].sameAs(image)) movingIntervals[index]++
                } }
                previous = images
                // Matched phases: idle on the left, measured reply .35 plus work on the right.
                // Save a short real-render series for visual review rather than a phase-dependent ratio.
                shot("orb-small-$theme-$frame.png", "smallOrbFrames")
            }
            assertTrue("$theme: idle remains animated", movingIntervals[0] >= 3)
            assertTrue("$theme: reply remains animated across the series", movingIntervals[1] >= 3)
        }
    }

    @Test fun renderingAcrossThemesAndSmallWideWindowKeepsTextBetweenControlsAndComposer() {
        compose.mainClock.autoAdvance=false
        val mode=mutableIntStateOf(0)
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f,1.3f)) {
                OpenCodeTheme(darkTheme=mode.intValue!=0,amoledDark=mode.intValue==2) {
                    Box(Modifier.fillMaxWidth().height(400.dp)) {
                        VoiceCallSurface(active,setup)
                    }
                }
            }
        }
        compose.onNodeWithTag("voiceCompactOpenConversation").performClick()
        for (m in 0..2) {
            compose.runOnIdle { mode.intValue=m };settle()
            compose.onNodeWithTag("voiceTextInput").assertIsDisplayed()
            compose.onNodeWithTag("voiceCallControls").assertIsDisplayed()
            compose.onNodeWithText(messages[2].text).performScrollTo().assertIsDisplayed()
            val orb=compose.onNodeWithTag("voiceCompactOrb").getUnclippedBoundsInRoot()
            val list=compose.onNodeWithTag("voiceTranscriptViewport").getUnclippedBoundsInRoot()
            val composer = compose.onNodeWithTag("voiceTextComposer").getUnclippedBoundsInRoot()
            assertEquals(56.dp, orb.right - orb.left)
            assertTrue("The bounded transcript does not cover either controls or composer",
                list.top >= orb.bottom && list.bottom <= composer.top)
            shot("wide-theme-$m.png")
        }
    }

    @Test fun dictationRibbonShowsActualLevelsAndKeepsExplicitStopAndCancel() {
        compose.mainClock.autoAdvance=false
        val state = mutableStateOf(DictationState(phase = DictationPhase.LISTENING))
        val theme = mutableIntStateOf(0)
        val showStop = mutableStateOf(false)
        var stops = 0
        var cancels = 0
        compose.setContent { OpenCodeTheme(darkTheme = theme.intValue > 0, amoledDark = theme.intValue == 2) {
            Surface {
                Column(Modifier.width(360.dp).padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        DictationRecordingBar(state.value, { cancels++ }, { stops++ },
                            Modifier.weight(1f), showStop = showStop.value)
                        DictationMicButton(
                            state.value, enabled = true, readState = { state.value },
                            onStart = { error("Visual fixture must not start capture") },
                            onRelease = {}, onCancel = {}, onActivate = { false }, onAccessibilityCancel = { false },
                            toggleMode = true,
                        )
                    }
                    WorkActivityBadge("Агенты · 2", "Работают два агента", Lucide.Network, true)
                }
            }
        } }
        settle()
        val waveform = compose.onNodeWithTag("dictationWaveform")
        val quiet = waveform.captureToImage().asAndroidBitmap()
        compose.runOnIdle { state.value = state.value.copy(audioLevel = 0.8f) }
        settle()
        assertFalse(quiet.sameAs(waveform.captureToImage().asAndroidBitmap()))
        for ((index, name) in listOf("light", "dark", "amoled").withIndex()) {
            compose.runOnIdle {
                theme.intValue = index
                state.value = state.value.copy(phase = DictationPhase.LISTENING, audioLevel = 0.8f)
            }
            settle()
            shot("dictation-listening-$name.png")
            compose.runOnIdle { state.value = state.value.copy(phase = DictationPhase.MODEL_PREPARING) }
            settle()
            val preparing = waveform.captureToImage().asAndroidBitmap()
            shot("dictation-preparing-$name.png")
            compose.runOnIdle { state.value = state.value.copy(audioLevel = 0f, phase = DictationPhase.FINISHING) }
            settle()
            assertFalse(preparing.sameAs(waveform.captureToImage().asAndroidBitmap()))
            shot("dictation-finishing-$name.png")
        }
        val stop = compose.onNodeWithContentDescription(compose.activity.getString(dev.minios.ocremote.R.string.dictation_stop))
        compose.runOnIdle { showStop.value = true }
        settle()
        stop.assertIsNotEnabled()
        compose.runOnIdle { state.value = state.value.copy(phase = DictationPhase.LISTENING) }
        settle()
        stop.performClick()
        compose.onNodeWithContentDescription(compose.activity.getString(dev.minios.ocremote.R.string.dictation_cancel)).performClick()
        compose.runOnIdle { assertEquals(1,stops);assertEquals(1,cancels) }
    }
    @Test fun shortPortraitWithLongDraftKeepsInputAndCallControlsInsideTheWindow() {
        compose.mainClock.autoAdvance=false
        compose.setContent {
            val d=LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(d.density,1.3f)) {
                OpenCodeTheme(darkTheme=true) {
                    Box(Modifier.size(320.dp,280.dp).testTag("shortWindow")) {
                        VoiceCallSurface(active.copy(textDraft="Long draft\n".repeat(12)),setup)
                    }
                }
            }
        }
        compose.onNodeWithTag("voiceCompactOpenConversation").performClick()
        settle()
        val window=compose.onNodeWithTag("shortWindow").getUnclippedBoundsInRoot()
        val input=compose.onNodeWithTag("voiceTextInput").getUnclippedBoundsInRoot()
        val controls=compose.onNodeWithTag("voiceCallControls").getUnclippedBoundsInRoot()
        assertTrue("Input stays below call actions",input.top>=controls.bottom)
        assertTrue("Input stays in short window",input.bottom<=window.bottom)
        assertTrue("Call actions stay in short window",controls.bottom<=window.bottom)
        compose.onNodeWithTag("voiceTextSend").assertIsDisplayed().assertIsEnabled()
        shot("short-portrait.png")
    }

    @Test fun canceledFloatingDragKeepsReleasePositionAndNeverOpensControls() {
        compose.mainClock.autoAdvance = false
        val placement = VoiceOrbPlacement().apply { bind("call") }
        var opens = 0
        compose.setContent { OpenCodeTheme { Box(Modifier.size(360.dp, 620.dp)) {
            VoiceFloatingOrb(active, placement, null, { opens++ })
        } } }
        settle()
        val orb = compose.onNodeWithTag("voiceInAppOverlay")
        val before = orb.fetchSemanticsNode().boundsInRoot
        val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
        compose.onRoot().performTouchInput { down(before.center - root.topLeft); moveBy(Offset(-60f, -80f), 100) }
        compose.mainClock.advanceTimeByFrame()
        compose.onRoot().performTouchInput { cancel() }
        settle()
        val after = orb.fetchSemanticsNode().boundsInRoot
        assertTrue(after.center.x < before.center.x && after.center.y < before.center.y)
        assertEquals(before.width, after.width, 1f)
        compose.runOnIdle { assertEquals(0, opens) }
    }


}
