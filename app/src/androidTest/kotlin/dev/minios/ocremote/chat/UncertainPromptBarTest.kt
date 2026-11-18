package dev.minios.ocremote.chat

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import android.graphics.Bitmap
import java.io.File
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.data.api.PromptPart
import dev.minios.ocremote.data.repository.PendingPromptRecord
import dev.minios.ocremote.ui.screens.chat.UncertainPromptBar
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Production recovery UI with synthetic records only. No real draft, server or microphone access. */
class UncertainPromptBarTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun record(id: String, text: String, session: String = "session") = PendingPromptRecord(
        id, session, listOf(PromptPart("text", text = text)), createdAt = 1L, serverId = "fixture", uncertain = true)
    private fun label(id: Int, vararg args: Any) = context.getString(id, *args)
    private fun saveScreenshot(name: String) {
        val roots = compose.onAllNodes(isRoot())
        val image = roots[roots.fetchSemanticsNodes().lastIndex].captureToImage().asAndroidBitmap()
        val dir = File(context.cacheDir, "uncertain-prompt-verification").also { it.mkdirs() }
        File(dir, name).outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
    private fun summary(count: Int) = compose.onNodeWithText(label(R.string.chat_delivery_uncertain_count, count))

    @Test fun collapsedBarNeverCrowdsOutChatOrShowsDraftActionsUntilOpened() {
        val records = listOf(record("one", "first local request"), record("two", "second local request"))
        var mutations = 0
        compose.setContent { MaterialTheme(colorScheme = darkColorScheme()) {
            Column(Modifier.width(320.dp).height(320.dp)) {
                Text("Conversation stays visible", Modifier.weight(1f))
                Box(Modifier.testTag("recoveryBar")) {
                    UncertainPromptBar(records, { mutations++ }, { mutations++ })
                }
                TextField("", {}, Modifier.testTag("composer"))
            }
        } }
        summary(2).assertIsDisplayed()
        val bounds = compose.onNodeWithTag("recoveryBar").getUnclippedBoundsInRoot()
        assertTrue("Recovery bar must stay compact", bounds.bottom - bounds.top <= 64.dp)
        compose.onNodeWithTag("composer").assertIsDisplayed()
        compose.onNodeWithText("first local request").assertDoesNotExist()
        compose.onNodeWithText(label(R.string.chat_pending_discard)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.chat_pending_copy)).assertDoesNotExist()
        saveScreenshot("collapsed.png")
        summary(2).performClick()
        compose.onNodeWithText(label(R.string.chat_delivery_uncertain)).assertIsDisplayed()
        compose.onNodeWithText("first local request").assertIsDisplayed()
        saveScreenshot("review.png")
        compose.onNodeWithText(label(R.string.close)).performClick()
        compose.runOnIdle { assertEquals(0, mutations) }
        compose.onNodeWithTag("composer").assertIsDisplayed()
    }

    @Test fun explicitMenuCopiesOnlyChosenRecordAndDoesNotDiscardOrSendIt() {
        val copied = mutableListOf<String>(); val discarded = mutableListOf<String>()
        compose.setContent { MaterialTheme {
            UncertainPromptBar(listOf(record("one", "first"), record("two", "second")), copied::add, discarded::add)
        } }
        summary(2).performClick()
        compose.onAllNodesWithContentDescription(label(R.string.more_options))[1].performClick()
        compose.onNodeWithText(label(R.string.chat_pending_copy)).performClick()
        compose.runOnIdle {
            assertEquals(listOf("two"), copied)
            assertTrue(discarded.isEmpty())
        }
        // Copying is not confirmation of delivery and must not remove the recovery record.
        summary(2).assertIsDisplayed()
        compose.onNodeWithText("second").assertDoesNotExist()
    }

    @Test fun discardOnlySelectedCopyAndReconciliationClosesEmptyDialog() {
        val records = mutableStateOf(listOf(record("one", "first"), record("two", "second")))
        val discarded = mutableListOf<String>()
        compose.setContent { MaterialTheme {
            UncertainPromptBar(records.value, { error("Unexpected copy") }, { id ->
                discarded += id; records.value = records.value.filterNot { it.messageId == id }
            })
        } }
        summary(2).performClick()
        compose.onAllNodesWithContentDescription(label(R.string.more_options))[0].performClick()
        compose.onNodeWithText(label(R.string.chat_pending_discard)).performClick()
        compose.runOnIdle { assertEquals(listOf("one"), discarded) }
        compose.onNodeWithText("second").assertIsDisplayed()
        compose.onNodeWithText("first").assertDoesNotExist()
        // Server reconciliation, not UI policy, decides whether a local record disappears.
        compose.runOnIdle { records.value = emptyList() }
        compose.onNodeWithText(label(R.string.close)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.chat_delivery_uncertain)).assertDoesNotExist()
    }

    @Test fun largeFontLongTextAndSessionChangeDoNotRestoreAnotherChatsDialog() {
        val records = mutableStateOf(listOf(record("one", "Long local request ".repeat(120))))
        compose.setContent { MaterialTheme {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.6f)) {
                Column(Modifier.width(280.dp)) {
                    UncertainPromptBar(records.value, {}, {})
                    Text("Composer remains reachable")
                }
            }
        } }
        summary(1).assertIsDisplayed().performClick()
        compose.onNodeWithText(label(R.string.close)).assertIsDisplayed().performClick()
        compose.onNodeWithText("Composer remains reachable").assertIsDisplayed()
        summary(1).performClick()
        compose.runOnIdle { records.value = listOf(record("other", "Different chat", "other-session")) }
        compose.onNodeWithText(label(R.string.close)).assertDoesNotExist()
        compose.onNodeWithText("Different chat").assertDoesNotExist()
        summary(1).assertIsDisplayed()
    }
}
