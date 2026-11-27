package dev.minios.ocremote.voice

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.data.voice.VoiceApprovalRequest
import dev.minios.ocremote.ui.screens.server.VoiceApprovalDialog
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class VoiceApprovalDialogTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun label(id: Int, vararg args: String) = compose.activity.getString(id, *args)

    @Test fun permissionNeverAcceptsUntilUserTapsExplicitConfirmation() {
        val accepted = mutableListOf<Boolean>()
        val server = "server_" + "a".repeat(90) + "_exact"
        val session = "ses_" + "b".repeat(90) + "_exact"
        val permission = "per_" + "c".repeat(90) + "_exact"
        val request = VoiceApprovalRequest("nonce", server, session, permission, "always",
            "Permission: command. This can authorize future operations.")
        compose.setContent { MaterialTheme { VoiceApprovalDialog(request) { accepted += it } } }
        compose.onNodeWithTag("voiceUserApprovalDialog").assertIsDisplayed()
        compose.onNodeWithText(label(R.string.details_ux_server, server)).assertExists()
        compose.onNodeWithText(label(R.string.side_question_session, session)).assertExists()
        compose.onNodeWithText(label(R.string.voice_backend_answer_request, permission)).assertExists()
        compose.onNodeWithText(label(R.string.permission_always_confirm_message)).assertExists()
        compose.onNodeWithTag("voiceApprovalConfirm").assert(hasText(label(R.string.permission_allow_always)))
        compose.runOnIdle { assertTrue(accepted.isEmpty()) }
        compose.onNodeWithTag("voiceApprovalCancel").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf(false), accepted) }
    }

    @Test fun androidBackRejectsAnInterruptWithoutConfirmingIt() {
        val decisions = mutableListOf<Boolean>()
        val visible = mutableStateOf(true)
        val request = VoiceApprovalRequest("nonce", "server", "ses_interrupt", "operation",
            "interrupt_session", "Untrusted request text is not the interrupt warning.")
        compose.setContent {
            MaterialTheme {
                if (visible.value) VoiceApprovalDialog(request) { decision ->
                    decisions += decision
                    visible.value = false
                }
            }
        }
        compose.onNodeWithText(label(R.string.voice_interrupt_warning)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.side_question_session, request.sessionId)).assertExists()
        compose.onNodeWithTag("voiceApprovalConfirm").assert(hasText(label(R.string.chat_abort)))
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        compose.waitForIdle()
        compose.onNodeWithTag("voiceUserApprovalDialog").assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf(false), decisions) }
    }

    @Test fun confirmationIsBoundToCurrentlyRenderedRequest() {
        val decisions = mutableListOf<Pair<String, Boolean>>()
        val first = VoiceApprovalRequest("first", "server", "ses_a", "per_a", "always", "Permission details")
        val second = VoiceApprovalRequest("second", "server", "ses_b", "form_b", "answer_question",
            "Answer two questions")
        val request = mutableStateOf(first)
        compose.setContent {
            MaterialTheme {
                val current = request.value
                VoiceApprovalDialog(current) { decisions += current.id to it }
            }
        }
        compose.onNodeWithTag("voiceApprovalConfirm").assert(hasText(label(R.string.permission_allow_always)))
        compose.runOnIdle { request.value = second }
        compose.onNodeWithText(label(R.string.side_question_session, first.sessionId)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.side_question_session, second.sessionId)).assertExists()
        compose.onNodeWithText(label(R.string.permission_always_confirm_message)).assertDoesNotExist()
        compose.onNodeWithTag("voiceApprovalConfirm").assert(hasText(label(R.string.question_submit)))
            .assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf(second.id to true), decisions) }
    }
}
