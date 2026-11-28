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
        repeat(2) {
            advanceFrame()
            assertStillLoading(loading)
        }
        val oldTop = bounds(MESSAGE_TAG).top

        compose.runOnIdle { fixture.topPadding = 108.dp }
        repeat(2) {
            advanceFrame()
            assertStillLoading(loading)
        }
        assertTrue("The scoped padding change must move the measured list while the anchor is pending",
            bounds(MESSAGE_TAG).top > oldTop)

        // The anchor can become ready a frame before the older-page loading marker is removed.
        compose.runOnIdle { fixture.anchorReady = true }
        repeat(4) {
            advanceFrame()
            assertStillLoading(loading)
        }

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

    private fun captureLoading(): PixelMap {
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
        return pixels
    }

    private fun assertStillLoading(loading: PixelMap) {
        compose.onNodeWithTag(SKELETON_TAG).assertIsDisplayed()
        compose.onNodeWithTag(MORPH_TAG).assertDoesNotExist()
        // Measured children can appear in the unmerged tree before they paint. With the pulse
        // fixed, the entire panel must match the loading image: no shifted slots, shell or label.
        val current = capturePanel()
        assertEquals(loading.width, current.width)
        assertEquals(loading.height, current.height)
        for (y in 0 until current.height) {
            for (x in 0 until current.width) {
                val before = loading[x, y]
                val now = current[x, y]
                if (before != now) {
                    throw AssertionError("Pending older history changed pixel ($x, $y): $before -> $now")
                }
            }
        }
    }

    private fun assertPaintedMorphAndDissolve(loading: PixelMap) {
        val morph = compose.onNodeWithTag(MORPH_TAG)
        val shell = compose.onNodeWithText(SHELL_TEXT)
        val origin = bounds(PANEL_TAG).topLeft
        val deadline = compose.mainClock.currentTime + 4_000L
        var paintedExtension = false
        var partialShellProbe: Offset? = null
        var sawMorph = false

        while (compose.mainClock.currentTime < deadline) {
            advanceFrame()
            if (!morph.isDisplayed()) {
                if (sawMorph || shell.isDisplayed()) break
                continue
            }
            sawMorph = true
            if (paintedExtension && partialShellProbe != null) continue

            val field = bounds(MESSAGE_TAG).translate(-origin)
            val shape = bounds(PLACEHOLDER_TAG).translate(-origin)
            val atDestination = shape.matchesField(field)
            val current = capturePanel()
            val shellProbe = field.shellPaintProbe()
            val shellColor = current.sample(shellProbe)
            if (!atDestination) {
                assertTrue("The shell painted before the placeholder reached the field: $shellColor",
                    abs(shellColor.green - shellColor.red) < 0.02f)
                if (!paintedExtension && abs(shape.width - field.width) > 2f) {
                    paintedExtension = hasPaintedExtension(loading, current, shape)
                }
            } else if (partialShellProbe == null && shellColor.isPartiallyPaintedShell()) {
                partialShellProbe = shellProbe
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

    private fun hasPaintedExtension(loading: PixelMap, current: PixelMap, shape: Rect): Boolean {
        // Look across the moving shape instead of requiring it to intersect a fixed probe on a
        // specific animation frame. The new gray paint must be inside the intermediate bounds
        // and outside every source slot, so finding a stationary skeleton alone cannot pass.
        val y = shape.center.y.roundToInt().coerceIn(0, current.height - 1)
        val left = (shape.left.roundToInt() + 2).coerceAtLeast(0)
        val right = (shape.right.roundToInt() - 2).coerceAtMost(current.width - 1)
        return (left..right).any { x -> loading[x, y] == Color.White && current[x, y].isSkeletonGray() }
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

    private fun Rect.matchesField(field: Rect) =
        maxOf(abs(left - field.left), abs(right - field.right), abs(top - field.top), abs(bottom - field.bottom)) <= 2f

    private fun Color.isSkeletonGray() =
        red in 0.6f..0.97f && abs(red - green) < 0.02f && abs(red - blue) < 0.02f

    // An opaque shell is pure green. A partially composited one still has red/blue from
    // the neutral backdrop, with a measurably stronger green channel.
    private fun Color.isPartiallyPaintedShell() =
        red in 0.08f..0.92f && green > red + 0.08f && abs(red - blue) < 0.02f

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
