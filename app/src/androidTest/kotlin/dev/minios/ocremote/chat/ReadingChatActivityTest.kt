package dev.minios.ocremote.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.BackgroundCommand
import dev.minios.ocremote.domain.model.SessionStatus
import dev.minios.ocremote.domain.model.SubagentJob
import dev.minios.ocremote.ui.screens.chat.BackgroundCommandItem
import dev.minios.ocremote.ui.screens.chat.BackgroundCommandsState
import dev.minios.ocremote.ui.screens.chat.BackgroundCommandsStrings
import dev.minios.ocremote.ui.screens.chat.BackgroundWorkPanelState
import dev.minios.ocremote.ui.screens.chat.BackgroundWorkOverview
import dev.minios.ocremote.ui.screens.chat.fixtureCommandActions
import dev.minios.ocremote.ui.screens.chat.ChatSessionBottomBar
import dev.minios.ocremote.ui.screens.chat.ChatUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import kotlin.math.roundToInt

class ReadingChatActivityTest {
    @get:Rule val compose = createComposeRule()

    private val collapse = mutableFloatStateOf(0f)
    private val terminal = mutableStateOf(false)
    private val conversation = mutableStateOf(ChatUiState(
        sessionLoaded = true,
        activeBackgroundSubagents = listOf(
            SubagentJob("job", "root", "child", "build", "Inspect", "Inspect", "running", 1, null),
        ),
    ))
    private val runningCommand = BackgroundCommand("command", "root", "shell", "build", null, "running", 1)
    private val commands = mutableStateOf(BackgroundCommandsState(
        supported = true, connected = true, items = listOf(BackgroundCommandItem(runningCommand)),
    ))
    private val strings = BackgroundCommandsStrings(
        title = "Background commands",
        running = "Running", completed = "Completed", succeeded = "Succeeded", failed = "Failed",
        cancelled = "Cancelled", unknown = "Status unknown", unavailable = "Unsupported",
        refreshFailed = "Refresh failed", outputUnavailable = "Output unavailable",
        outputPosition = { cursor, size -> "$cursor of $size" }, empty = "No commands",
        refresh = "Refresh", back = "Back", close = "Close", previous = "Previous", next = "Next",
    )
    private val status get() = InstrumentationRegistry.getInstrumentation().targetContext
        .getString(R.string.chat_tool_thinking)
    private val canvasColor = Color(0xFF0D5163)
    private val composerColor = Color(0xFF88222F)

    @Test fun newlyLoadedSessionSlidesBottomPanelUpFromTheScreenEdge() {
        conversation.value = conversation.value.copy(sessionLoaded = false)
        show()
        compose.onNodeWithTag("fixture-composer").assertDoesNotExist()
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { conversation.value = conversation.value.copy(sessionLoaded = true) }
            compose.mainClock.advanceTimeBy(96)
            val during = bounds("fixture-bottom-bar")
            compose.mainClock.advanceTimeBy(400)
            val settled = bounds("fixture-bottom-bar")
            assertTrue(during.height > 0f && during.top > settled.top)
            assertEquals(settled.bottom, during.bottom, 1f)
            compose.onNodeWithTag("fixture-composer").assertIsDisplayed()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test fun rootStatusAndConcurrentBadgesStayVisibleThroughCollapseAndExpansion() {
        val selected = mutableListOf<String>()
        show(onOpenAgent = { selected += it }, onOpenCommand = { selected += it.id })
        compose.onNodeWithTag("fixture-composer").assertIsDisplayed()
        assertSingleBadges()
        compose.onNodeWithText(status).assertDoesNotExist()

        compose.runOnIdle { conversation.value = conversation.value.copy(sessionStatus = SessionStatus.Busy) }
        compose.onNodeWithText(status).assertIsDisplayed()
        assertSingleBadges()
        val expandedHeight = bounds("fixture-bottom-bar").height

        compose.runOnIdle { collapse.floatValue = 0.5f }
        compose.onNodeWithTag("fixture-composer").assertIsDisplayed()
        compose.onNodeWithText(status).assertIsDisplayed()
        compose.onAllNodesWithTag("background-work-activity", useUnmergedTree = true).assertCountEquals(1)
        val intermediateHeight = bounds("fixture-bottom-bar").height

        compose.runOnIdle { collapse.floatValue = 1f }
        compose.onNodeWithTag("fixture-composer").assertIsNotDisplayed()
        compose.onAllNodesWithText(status, useUnmergedTree = true).assertCountEquals(1)
        compose.onNodeWithText(status).assertIsDisplayed()
        assertSingleBadges()
        assertEquals((expandedHeight + bounds("fixture-bottom-bar").height) / 2f, intermediateHeight, 2f)
        val collapsedHeight = bounds("fixture-bottom-bar").height
        for (row in listOf("background-agent-child", "background-work-command-command")) {
            compose.onNodeWithTag("background-work-activity").performTouchInput { click(center) }
            compose.onNodeWithTag("background-work-popover").assertIsDisplayed()
            assertEquals(collapsedHeight, bounds("fixture-bottom-bar").height, 1f)
            compose.onNodeWithTag(row).assertIsDisplayed().performClick()
            if (row.contains("command")) {
                compose.onNodeWithTag("background-commands-list").assertIsDisplayed()
                compose.onNodeWithTag("background-work-close").performClick()
            }
            compose.onNodeWithTag("background-work-popover").assertDoesNotExist()
        }
        compose.runOnIdle { assertEquals(listOf("child", "command"), selected) }
        compose.runOnIdle { collapse.floatValue = 0.5f }
        compose.onNodeWithText(status).assertIsDisplayed()
        compose.onAllNodesWithTag("background-work-activity", useUnmergedTree = true).assertCountEquals(1)
        assertEquals(intermediateHeight, bounds("fixture-bottom-bar").height, 1f)
        compose.runOnIdle { collapse.floatValue = 0f }
        compose.onNodeWithTag("fixture-composer").assertIsDisplayed()
        compose.onNodeWithText(status).assertIsDisplayed()
        assertSingleBadges()
        assertEquals(expandedHeight, bounds("fixture-bottom-bar").height, 1f)

        compose.runOnIdle {
            conversation.value = conversation.value.copy(
                activeBackgroundSubagents = emptyList(), sessionStatus = SessionStatus.Idle,
            )
            commands.value = commands.value.copy(items = listOf(
                BackgroundCommandItem(runningCommand.copy(status = "completed")),
            ))
        }
        assertTrue(bounds("fixture-composer").top > bounds("fixture-bottom-bar").top)
        compose.runOnIdle { collapse.floatValue = 1f }
        compose.onNodeWithText(status).assertDoesNotExist()
        compose.onNodeWithTag("background-work-activity").assertDoesNotExist()
        compose.onNodeWithTag("fixture-bottom-bar").assertHeightIsEqualTo(0.dp)
    }

    @Test fun singleBadgeFloatsWithoutBackingAndKeepsLastMessageReachableAtLargeFontSize() {
        var outsideTaps = 0
        show(width = 170, fontScale = 1.8f, onOutsideTap = { outsideTaps++ })
        assertSingleBadges()
        val row = bounds("background-work-activity")
        scrollToLastMessage()
        assertTrue("The final message must end above the badges", bounds("last-message").bottom <= row.top)
        // The row's semantics sit inside its 4.dp bottom padding.
        assertTrue("The badges must not overlap the composer", row.bottom <= bounds("fixture-composer").top)

        val scene = compose.onNodeWithTag("scene")
        val sceneBounds = bounds("scene")
        val pixels = scene.captureToImage().toPixelMap()
        val y = ((row.top + row.bottom) / 2 - sceneBounds.top).roundToInt()
        val x = pixels.width - 2
        assertEquals(canvasColor, pixels[x, y])
        scene.performTouchInput { click(Offset(x.toFloat(), y.toFloat())) }
        compose.runOnIdle {
            assertEquals(1, outsideTaps)
            collapse.floatValue = 1f
        }
        assertSingleBadges()
        compose.onNodeWithTag("fixture-composer").assertIsNotDisplayed()
        scrollToLastMessage()
        assertTrue(bounds("last-message").bottom <= bounds("background-work-activity").top)
        compose.runOnIdle { commands.value = commands.value.copy(supported = null) }
        compose.onNodeWithTag("background-work-activity").assertIsDisplayed().assertTextContains("1 subagent")
        compose.runOnIdle { terminal.value = true }
        compose.onNodeWithTag("fixture-bottom-bar").assertDoesNotExist()
    }

    private fun show(
        width: Int = 320,
        fontScale: Float = 1f,
        onOutsideTap: () -> Unit = {},
        onOpenAgent: (String) -> Unit = {},
        onOpenCommand: (dev.minios.ocremote.ui.screens.chat.BackgroundCommandKey) -> Unit = {},
    ) {
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                MaterialTheme {
                    Box(Modifier.width(width.dp).height(360.dp).testTag("scene")) {
                        Scaffold(Modifier.fillMaxSize(), bottomBar = {
                             val panel = androidx.compose.runtime.remember { BackgroundWorkPanelState() }
                             val actions = androidx.compose.runtime.remember { fixtureCommandActions(commands, onOpenCommand) }
                             BackgroundWorkOverview(
                                panel, conversation.value.activeBackgroundSubagents, commands.value, strings,
                                actions, "parent", onRefresh = {}, onOpenAgent = onOpenAgent,
                            )
                            ChatSessionBottomBar(
                                conversation = conversation.value,
                                terminalMode = terminal.value,
                                 collapse = collapse.floatValue,
                                 commands = commands.value,
                                  backgroundWork = panel,
                                backgroundModifier = Modifier.background(composerColor),
                                chatWidthModifier = Modifier.fillMaxWidth(),
                                modifier = Modifier.testTag("fixture-bottom-bar"),
                            ) {
                                Box(Modifier.fillMaxWidth().navigationBarsPadding()) {
                                    Box(Modifier.fillMaxWidth().height(96.dp).testTag("fixture-composer"))
                                }
                            }
                        }) { padding ->
                            Box(Modifier.fillMaxSize().background(canvasColor).clickable(onClick = onOutsideTap)) {
                                LazyColumn(Modifier.fillMaxSize().testTag("history"), contentPadding = padding) {
                                    items(MessageCount) { index ->
                                        Text("Message $index",
                                            if (index == MessageCount - 1) Modifier.testTag("last-message") else Modifier)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun bounds(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true)
        .fetchSemanticsNode().boundsInRoot

    private fun scrollToLastMessage() {
        compose.onNodeWithTag("history", useUnmergedTree = true).performScrollToIndex(MessageCount - 1)
        compose.onNodeWithTag("last-message", useUnmergedTree = true).assertIsDisplayed()
    }

    private fun assertSingleBadges() {
        compose.onAllNodesWithTag("background-work-activity", useUnmergedTree = true).assertCountEquals(1)
        compose.onNodeWithTag("background-work-activity").assertIsDisplayed().assertHasClickAction()
    }

    private companion object {
        const val MessageCount = 30
    }
}
