package dev.minios.ocremote.chat

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.Message
import dev.minios.ocremote.domain.model.Part
import dev.minios.ocremote.domain.model.TimeInfo
import dev.minios.ocremote.ui.screens.chat.ChatMessage
import dev.minios.ocremote.ui.screens.chat.ChatMessageBubble
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ChatRevertButtonTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun expandedReviewPromptCanOpenRevertWithoutTriggeringCopy() {
        var reverted = 0
        var copied = 0
        val review = ChatMessage(
            Message.User("review", "session", time = TimeInfo(1000L)),
            listOf(Part.Text("text", "session", "review", "You are a code reviewer.\n\nReview the current changes.")),
        )
        compose.setContent {
            MaterialTheme {
                Box(Modifier.width(240.dp)) {
                    ChatMessageBubble(
                        listOf(review), onRevert = { reverted++ }, onCopyText = { copied++ },
                        inboxOwner = "fixture", inboxWorking = false, inboxConnected = true,
                        onInboxAction = { _, _ -> },
                    )
                }
            }
        }
        val label = compose.activity.getString(R.string.chat_revert)
        compose.onNodeWithContentDescription(label).assertIsDisplayed()
            .performTouchInput { click(center) }
        compose.onNodeWithText(compose.activity.getString(R.string.chat_revert_title)).assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, copied); assertEquals(0, reverted) }
        compose.onNodeWithText(label).performClick()
        compose.runOnIdle { assertEquals(1, reverted); assertEquals(0, copied) }
    }

    @Test fun bothFooterButtonsReceiveRealTapsAfterScrollingALongReviewPrompt() {
        var reverted = 0
        var copied = 0
        val prompt = buildString {
            append("You are a code reviewer.\n\n## What to review\n\n")
            repeat(24) { append("${it + 1}. Examine the change and describe only confirmed findings.\n") }
        }
        val review = ChatMessage(
            Message.User("long-review", "session", time = TimeInfo(1000L)),
            listOf(Part.Text("text", "session", "long-review", prompt)),
        )
        compose.setContent {
            MaterialTheme {
                LazyColumn(Modifier.width(340.dp).height(480.dp).testTag("review-timeline")) {
                    item(key = "review") {
                        ChatMessageBubble(
                            listOf(review), onRevert = { reverted++ }, onCopyText = { copied++ },
                            inboxOwner = "fixture", inboxWorking = false, inboxConnected = true,
                            onInboxAction = { _, _ -> },
                        )
                    }
                    item(key = "end") { Box(Modifier.height(1.dp)) }
                }
            }
        }
        compose.onNodeWithTag("review-timeline").performScrollToIndex(1)
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.chat_copy))
            .assertIsDisplayed().performTouchInput { click(center) }
        compose.runOnIdle { assertEquals(1, copied); assertEquals(0, reverted) }
        val label = compose.activity.getString(R.string.chat_revert)
        compose.onNodeWithContentDescription(label).assertIsDisplayed().performTouchInput { click(center) }
        compose.onNodeWithText(compose.activity.getString(R.string.chat_revert_title)).assertIsDisplayed()
        compose.onNodeWithText(label).performClick()
        compose.runOnIdle { assertEquals(1, reverted); assertEquals(1, copied) }
    }
}
