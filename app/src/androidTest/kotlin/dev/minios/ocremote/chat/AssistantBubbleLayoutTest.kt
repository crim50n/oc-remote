package dev.minios.ocremote.chat

import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.Message
import dev.minios.ocremote.domain.model.Part
import dev.minios.ocremote.domain.model.TimeInfo
import dev.minios.ocremote.domain.model.ToolState
import dev.minios.ocremote.ui.screens.chat.ChatMessage
import dev.minios.ocremote.ui.screens.chat.ChatMessageBubble
import java.io.File
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class AssistantBubbleLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun failedMarkdownImageDoesNotLeaveAFullSizeHoleBelowTheAnswer() {
        val thumbnail = imageFile("read-thumbnail.png", 16, 16)
        val missingUrl = Uri.fromFile(File(compose.activity.cacheDir, "unavailable-markdown-image.png"))
        val read = Part.Tool(
            id = "tool", sessionId = SESSION, messageId = "read", callId = "call", tool = "read",
            state = ToolState.Completed(
                title = "Read fixture", input = mapOf("filePath" to JsonPrimitive("/fixture/read-thumbnail.png")),
                output = "Fixture tool output",
                attachments = listOf(ToolState.Completed.Attachment(
                    mime = "image/png", filename = thumbnail.name, url = Uri.fromFile(thumbnail).toString(),
                )),
            ),
        )
        val answer = "First visible line\n\nSecond visible line\n\n$LAST_LINE\n\n![Read result]($missingUrl)"
        showBubble(mutableStateOf(listOf(
            message("read", read),
            message("answer", Part.Text("answer-text", SESSION, "answer", answer)),
        )))

        compose.onNodeWithText("Read fixture").assertIsDisplayed()
        compose.onNodeWithText("Fixture tool output").assertDoesNotExist()
        compose.onNodeWithContentDescription(thumbnail.name).assertIsDisplayed()
            .assertWidthIsEqualTo(80.dp).assertHeightIsEqualTo(80.dp)
        compose.onNodeWithText("First visible line").assertIsDisplayed()
        compose.onNodeWithText("Second visible line").assertIsDisplayed()
        compose.onNodeWithText(LAST_LINE).assertIsDisplayed()
        compose.onNodeWithText(MODEL).assertIsDisplayed()
        val gap = footerGap()
        assertTrue("Unexpected blank space before footer: $gap", gap in 0.dp..48.dp)
    }

    @Test fun successfulMarkdownImageStillUsesItsDecodedHeightAndOpensPreview() {
        val image = Uri.fromFile(imageFile("markdown-image.png", 480, 300))
        val answer = message("answer", Part.Text("answer-text", SESSION, "answer", "$LAST_LINE\n\n![Read result]($image)"))
        showBubble(mutableStateOf(listOf(answer)))

        val imageNode = compose.onNodeWithContentDescription(compose.activity.getString(R.string.chat_image))
        compose.waitUntil(5_000) {
            val bounds = imageNode.getUnclippedBoundsInRoot()
            bounds.bottom - bounds.top > 80.dp
        }
        imageNode.assertIsDisplayed().performClick()
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.close)).assertIsDisplayed()
    }

    @Test fun nonRenderingTurnsDoNotAddDividersOrFooterSpacing() {
        val answer = message("answer", Part.Text("answer-text", SESSION, "answer", LAST_LINE))
        val hidden = message(
            "hidden",
            Part.Text("blank", SESSION, "hidden", " \n\t"),
            Part.Text("synthetic", SESSION, "hidden", "Hidden synthetic prose", synthetic = true),
            Part.Text("ignored", SESSION, "hidden", "Hidden ignored prose", ignored = true),
            Part.Reasoning("empty-reasoning", SESSION, "hidden", " "),
            Part.Tool("empty-tool", SESSION, "hidden", "hidden-call", "todoread", ToolState.Completed()),
        )
        val messages = mutableStateOf(listOf(answer))
        showBubble(messages)
        val initialGap = footerGap()

        compose.runOnIdle { messages.value = listOf(answer, hidden) }

        compose.onNodeWithText("Hidden synthetic prose").assertDoesNotExist()
        compose.onNodeWithText("Hidden ignored prose").assertDoesNotExist()
        assertEquals("Non-rendering turns must not move the footer", initialGap, footerGap())
    }

    private fun imageFile(name: String, width: Int, height: Int): File {
        val cache = File(compose.activity.cacheDir, "message-images").apply { mkdirs() }
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.RED)
        return File(cache, name).apply {
            outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
    }

    private fun showBubble(messages: State<List<ChatMessage>>) {
        compose.setContent {
            MaterialTheme {
                Box(Modifier.width(330.dp)) {
                    ChatMessageBubble(
                        messages.value, inboxOwner = "fixture", inboxWorking = false, inboxConnected = true,
                        onInboxAction = { _, _ -> },
                    )
                }
            }
        }
    }

    private fun footerGap() = compose.onNodeWithText(MODEL).getUnclippedBoundsInRoot().top -
        compose.onNodeWithText(LAST_LINE).getUnclippedBoundsInRoot().bottom

    private fun message(id: String, vararg parts: Part) = ChatMessage(
        Message.Assistant(id, SESSION, time = TimeInfo(1000L), parentId = "user", modelId = MODEL),
        parts.toList(),
    )

    private companion object {
        const val SESSION = "session"
        const val MODEL = "fixture-model"
        const val LAST_LINE = "Third visible line"
    }
}
