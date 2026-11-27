package dev.minios.ocremote.chat

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.minios.ocremote.R
import dev.minios.ocremote.ui.screens.chat.ChatHistoryField
import dev.minios.ocremote.ui.screens.chat.ChatHistoryOverlay
import dev.minios.ocremote.ui.screens.chat.ChatUiState
import dev.minios.ocremote.ui.screens.chat.PrepareChatHistoryHandoff
import dev.minios.ocremote.ui.screens.chat.RunChatHistoryHandoff
import dev.minios.ocremote.ui.screens.chat.historyItem
import dev.minios.ocremote.ui.screens.chat.rememberChatHistoryHandoff
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs
import kotlin.math.roundToInt

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class ColdHistoryPaintedHandoffTest {
    private val motion = object : MotionDurationScale {
        override val scaleFactor = 1f
    }
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>(effectContext = motion)

    @Test
    fun liveTopPaddingChangeWhileRestoringAnchorKeepsPaintedSkeletonThroughDissolve() = withClockRestored {
        val fixture = Probe(Stage.COLD)
        compose.setContent { HistoryPanel(fixture) }
        val loading = captureLoading()

        compose.runOnIdle { fixture.stage = Stage.RESTORING }
        advanceFrame()
        advanceFrame() // Enter the handoff effect while the older page is still held.
        assertStillLoading(loading)
        val oldTop = bounds(MESSAGE_TAG).top

        compose.runOnIdle { fixture.topPadding = 108.dp }
        advanceFrame()
        advanceFrame()
        assertTrue("The scoped padding change must move the measured list while the anchor is pending",
            bounds(MESSAGE_TAG).top > oldTop)
        assertStillLoading(loading)

        // The anchor can become ready a frame before the older-page loading marker is removed.
        compose.runOnIdle { fixture.anchorReady = true }
        repeat(4) { advanceFrame() }
        assertStillLoading(loading)

        compose.runOnIdle { fixture.stage = Stage.READY }
        assertPaintedMorphAndDissolve(loading)
    }

    @Test
    fun savedWarmPresentationAllowsNewColdSkeletonToPaintMorphAndDissolve() = withClockRestored {
        val fixture = Probe(Stage.READY)
        val restoration = StateRestorationTester(compose)
        restoration.setContent { HistoryPanel(fixture) }
        compose.onNodeWithText(SHELL_TEXT).assertIsDisplayed()
        compose.onNodeWithTag(SKELETON_TAG).assertDoesNotExist()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText(SHELL_TEXT).assertIsDisplayed()

        // The restored session has lost its in-memory history despite previously presenting it.
        // A second cold entry in the same composition also checks that completed animators reset.
        repeat(2) {
            compose.runOnIdle { fixture.stage = Stage.COLD }
            advanceFrame()
            val loading = captureLoading()
            compose.runOnIdle { fixture.stage = Stage.READY }
            assertPaintedMorphAndDissolve(loading)
        }
    }

    private fun withClockRestored(block: () -> Unit) {
        try {
            block()
        } finally {
            compose.mainClock.autoAdvance = true
            compose.waitForIdle()
        }
    }

    private fun captureLoading(): LoadingFrame {
        compose.onNodeWithTag(SKELETON_TAG).assertIsDisplayed()
        compose.onNodeWithText(SHELL_TEXT).assertDoesNotExist()
        compose.mainClock.autoAdvance = false
        advanceFrame()
        val origin = bounds(PANEL_TAG).topLeft
        val shape = compose.onAllNodesWithTag("chat-history-skeleton-bubble", useUnmergedTree = true)[0]
            .fetchSemanticsNode().boundsInRoot
        val probe = shape.center - origin
        val pixels = capturePanel()
        assertTrue("Loading must actually paint a neutral placeholder", pixels.sample(probe).isSkeletonGray())
        return LoadingFrame(probe, pixels)
    }

    private fun assertStillLoading(loading: LoadingFrame) {
        compose.onNodeWithTag(SKELETON_TAG).assertIsDisplayed()
        compose.onNodeWithTag(MORPH_TAG).assertDoesNotExist()
        compose.onNodeWithText(SHELL_TEXT, useUnmergedTree = true).assertDoesNotExist()
        val loadingEarlier = compose.activity.getString(R.string.chat_loading_earlier)
        compose.onNodeWithText(loadingEarlier, useUnmergedTree = true).assertDoesNotExist()
        assertEquals("Pending placement must leave the already-painted loading slot in place",
            loading.pixels.sample(loading.probe), capturePanel().sample(loading.probe))
    }

    private fun assertPaintedMorphAndDissolve(loading: LoadingFrame) {
        val morph = compose.onNodeWithTag(MORPH_TAG)
        val shell = compose.onNodeWithText(SHELL_TEXT, useUnmergedTree = true)
        val origin = bounds(PANEL_TAG).topLeft
        val deadline = compose.mainClock.currentTime + 4_000L
        var paintedExtension = false
        var partialShellProbe: Offset? = null
        var sawMorph = false
        val expansionX = with(compose.density) { 9.dp.toPx() }.roundToInt().toFloat()

        while (compose.mainClock.currentTime < deadline) {
            advanceFrame()
            if (!morph.isDisplayed()) {
                if (sawMorph || shell.isDisplayed()) break
                continue
            }
            sawMorph = true
            val field = bounds(MESSAGE_TAG).translate(-origin)
            if (!paintedExtension) {
                val shape = bounds(PLACEHOLDER_TAG).translate(-origin)
                // The real field fills the row; source slots all start away from this outer strip.
                // Sample only while the moving edge is still clearly short of its final position.
                if (shape.left > field.left + 2f && shape.left + 2f < expansionX &&
                    shape.right > expansionX + 2f && shape.height > 4f) {
                    val probe = Offset(expansionX, shape.center.y)
                    assertEquals("The extension sample must be outside all loading paint",
                        Color.White, loading.pixels.sample(probe))
                    assertTrue("The intermediate extension should paint skeleton, not the final shell",
                        capturePanel().sample(probe).isSkeletonGray())
                    shell.assertDoesNotExist()
                    paintedExtension = true
                }
            }
            if (partialShellProbe == null && shell.isDisplayed()) {
                val probe = field.shellPaintProbe()
                val color = capturePanel().sample(probe)
                // The running shell field is pure green. A partly composited shell has nonzero
                // red/blue from the backing panel but a measurably stronger green channel.
                if (color.red in 0.08f..0.82f && color.green > color.red + 0.08f &&
                    abs(color.red - color.blue) < 0.02f) {
                    partialShellProbe = probe
                }
            }
        }

        assertTrue("A painted skeleton must not snap directly to content", sawMorph && paintedExtension)
        val probe = checkNotNull(partialShellProbe) { "The shell field never visibly dissolved" }
        morph.assertDoesNotExist()
        shell.assertIsDisplayed()
        val finalProbe = bounds(MESSAGE_TAG).translate(-origin).shellPaintProbe()
        assertTrue("The shell moved at the end of the dissolve", (finalProbe - probe).getDistance() <= 1f)
        assertEquals("The same pixel must end in the opaque shell field", Color.Green, capturePanel().sample(probe))
    }

    private fun advanceFrame() {
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
    }

    private fun bounds(tag: String): Rect = compose.onNodeWithTag(tag, useUnmergedTree = true)
        .fetchSemanticsNode().boundsInRoot

    private fun capturePanel() = compose.onNodeWithTag(PANEL_TAG).captureToImage().toPixelMap()

    private fun PixelMap.sample(point: Offset) = this[point.x.roundToInt(), point.y.roundToInt()]

    // Probe below the shell label, clear of anti-aliased text.
    private fun Rect.shellPaintProbe() = Offset(center.x, bottom - height / 4)

    private fun Color.isSkeletonGray() =
        red in 0.6f..0.97f && abs(red - green) < 0.02f && abs(red - blue) < 0.02f

    private data class LoadingFrame(val probe: Offset, val pixels: PixelMap)

    private enum class Stage { COLD, RESTORING, READY }

    private class Probe(initialStage: Stage) {
        var stage by mutableStateOf(initialStage)
        var topPadding by mutableStateOf(12.dp)
        var anchorReady by mutableStateOf(initialStage == Stage.READY)
        val phase = mutableStateOf(0f)
    }

    @Composable
    private fun HistoryPanel(probe: Probe) {
        val cold = probe.stage == Stage.COLD
        val live = ChatUiState(isLoading = cold, isLoadingOlder = probe.stage == Stage.RESTORING)
        val handoff = rememberChatHistoryHandoff("painted-handoff-fixture")
        PrepareChatHistoryHandoff(handoff, showGeneric = cold, hasMessages = !cold, abandon = false)
        val keepOverlay = handoff.armed && handoff.sourceGeometry != null
        val active = keepOverlay && !cold
        val padding = PaddingValues(top = probe.topPadding)
        val list = rememberLazyListState()
        RunChatHistoryHandoff(
            handoff = handoff,
            active = active,
            anchorReady = probe.anchorReady,
            following = false,
            conversation = live,
            historyLoaded = !cold,
            listState = list,
            contentPadding = padding,
        )
        MaterialTheme(colorScheme = lightColorScheme(onSurface = Color.Black)) {
            Box(Modifier.size(260.dp, 250.dp).background(Color.White).testTag(PANEL_TAG)) {
                if (!cold) {
                    val shown = handoff.frozen?.conversation ?: live
                    val gated = handoff.takeIf { active }
                    LazyColumn(
                        state = list,
                        userScrollEnabled = !active,
                        contentPadding = handoff.frozen?.padding ?: padding,
                    ) {
                        historyItem(gated, "load_older") {
                            Box(Modifier.fillMaxWidth().height(24.dp)) {
                                if (shown.isLoadingOlder) Text(stringResource(R.string.chat_loading_earlier))
                            }
                        }
                        item(MESSAGE_KEY) {
                            ChatHistoryField(gated, MESSAGE_KEY) {
                                Box(Modifier.fillMaxWidth().height(76.dp).background(Color.Green)) {
                                    Text(SHELL_TEXT)
                                }
                            }
                        }
                    }
                }
                if (cold || keepOverlay) {
                    ChatHistoryOverlay(
                        handoff = handoff,
                        announceLoading = true,
                        blockHistoryInput = active,
                        phase = probe.phase,
                        padding = padding,
                        maxContentWidth = null,
                        modifier = Modifier.matchParentSize(),
                    )
                }
            }
        }
    }

    private companion object {
        const val PANEL_TAG = "painted-history-panel"
        const val SKELETON_TAG = "chat-history-skeleton"
        const val MORPH_TAG = "chat-history-measured"
        const val MESSAGE_KEY = "t_shell-fixture"
        const val MESSAGE_TAG = "chat-history-message:$MESSAGE_KEY"
        const val PLACEHOLDER_TAG = "chat-history-placeholder:$MESSAGE_KEY"
        const val SHELL_TEXT = "Shell result fixture"
    }
}
