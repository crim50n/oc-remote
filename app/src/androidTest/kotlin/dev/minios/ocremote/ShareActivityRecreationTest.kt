package dev.minios.ocremote

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test

class ShareActivityRecreationTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun pendingShareSurvivesRecreationButDismissedShareNeedsAnotherDelivery() = checkRecreation(isText = false)

    @Test fun textShareSurvivesRecreationWithoutImportingItsPreview() = checkRecreation(isText = true)

    private fun checkRecreation(isText: Boolean) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(
                context.packageName, android.Manifest.permission.POST_NOTIFICATIONS,
            )
        }
        // ActivityScenario adds CLEAR_TASK to its launch intent in place. Never reuse it for redelivery.
        fun shareIntent() = Intent(context, MainActivity::class.java).apply {
            action = Intent.ACTION_SEND
            val attachment = Uri.parse("content://share-fixture/attachment")
            if (isText) {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, "https://example.com/shared")
                clipData = ClipData.newRawUri("Preview", attachment)
            } else {
                type = "image/png"
                putExtra(Intent.EXTRA_STREAM, attachment)
            }
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        ActivityScenario.launch<MainActivity>(shareIntent()).use { scenario ->
            // MainActivity applies the saved app locale independently of targetContext.
            fun label(id: Int): String {
                lateinit var value: String
                scenario.onActivity { value = it.getString(id) }
                return value
            }

            fun pickerTitle() = hasText(label(
                if (isText) R.string.voice_choose_session else R.string.share_send_attachments_to,
            )) and hasAnyAncestor(isDialog())

            fun awaitPicker() {
                val title = pickerTitle()
                compose.waitUntil(15_000) {
                    compose.onAllNodes(title, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNode(title, useUnmergedTree = true).assertIsDisplayed()
                if (isText) compose.onNodeWithText(label(R.string.attachment_count_single)).assertDoesNotExist()
            }

            fun awaitHomeWithoutPicker() {
                val title = pickerTitle()
                val serversTitle = label(R.string.sync_conflict_area_servers)
                val desktopServers = label(R.string.menu_servers_sessions)
                compose.waitUntil(15_000) {
                    scenario.state == Lifecycle.State.RESUMED &&
                        compose.onAllNodes(title, useUnmergedTree = true).fetchSemanticsNodes().isEmpty() &&
                        (compose.onAllNodesWithText(serversTitle).fetchSemanticsNodes().isNotEmpty() ||
                            compose.onAllNodesWithContentDescription(desktopServers).fetchSemanticsNodes().isNotEmpty())
                }
            }

            awaitPicker()
            scenario.recreate()
            awaitPicker()
            Espresso.pressBack()
            awaitHomeWithoutPicker()
            scenario.recreate()
            awaitHomeWithoutPicker()
            lateinit var warmActivity: MainActivity
            scenario.onActivity {
                warmActivity = it
                it.startActivity(shareIntent())
            }
            awaitPicker()
            assertEquals(Lifecycle.State.RESUMED, scenario.state)
            scenario.onActivity { assertSame("Warm share must reuse the resumed Activity", warmActivity, it) }
        }
    }
}
