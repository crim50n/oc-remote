package dev.minios.ocremote.voice

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import dev.minios.ocremote.data.voice.VoiceApprovalRequest
import dev.minios.ocremote.ui.screens.server.VoiceApprovalDialog
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class VoiceApprovalDialogTest {
    @get:Rule val compose = createComposeRule()

    @Test fun permissionNeverAcceptsUntilUserTapsExplicitConfirmation() {
        val accepted = mutableListOf<Boolean>()
        val request = VoiceApprovalRequest("nonce", "server", "ses_a", "per_a", "always",
            "Permission: command. This can authorize future operations.")
        compose.setContent { MaterialTheme { VoiceApprovalDialog(request) { accepted += it } } }
        compose.onNodeWithTag("voiceUserApprovalDialog").assertIsDisplayed()
        compose.onNodeWithText("ses_a", substring = true).assertExists()
        compose.runOnIdle { assertTrue(accepted.isEmpty()) }
        compose.onNodeWithTag("voiceApprovalCancel").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf(false), accepted) }
    }

    @Test fun confirmationIsBoundToCurrentlyRenderedRequest() {
        val accepted = mutableListOf<Boolean>()
        val request = VoiceApprovalRequest("nonce", "server", "ses_b", "form_b", "answer_question",
            "Answer two questions")
        compose.setContent { MaterialTheme { VoiceApprovalDialog(request) { accepted += it } } }
        compose.waitUntil(timeoutMillis = 10_000) {
            compose.onAllNodesWithTag("voiceApprovalConfirm", useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("voiceApprovalConfirm", useUnmergedTree = true)
            .assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf(true), accepted) }
    }
}
