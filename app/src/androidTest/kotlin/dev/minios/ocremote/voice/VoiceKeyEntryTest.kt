package dev.minios.ocremote.voice

import android.widget.EditText
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.matcher.ViewMatchers.withTagValue
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.minios.ocremote.ui.screens.server.VoiceKeyEntry
import org.hamcrest.CoreMatchers.equalTo
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Inert UI fixtures only: no store, permissions, account, provider request or real key. */
@RunWith(AndroidJUnit4::class)
class VoiceKeyEntryTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun clipboardIsReadOnlyByPasteClickAndEntryIsNotSavedByAndroid() {
        var reads = 0
        var submitted: CharArray? = null
        var saved: Boolean? = null
        compose.setContent {
            MaterialTheme {
                VoiceKeyEntry(enabled = true, hasSavedKey = false,
                    submit = { chars, persist -> submitted = chars; saved = persist },
                    clipboardRead = { reads++; "fixture-not-a-real-key" })
            }
        }
        compose.onNodeWithTag("voice_key_once").assertIsNotEnabled()
        compose.runOnIdle {
            assertEquals(0, reads)
            val field = compose.activity.window.decorView.findViewWithTag<EditText>("voice_native_key")
            assertNotNull(field)
            assertFalse(field.isSaveEnabled)
            assertFalse(field.isSaveFromParentEnabled)
            assertNotNull(field.transformationMethod)
        }
        compose.onNodeWithTag("voice_key_paste").performClick()
        compose.onNodeWithTag("voice_key_once").assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(1, reads)
            assertArrayEquals("fixture-not-a-real-key".toCharArray(), submitted)
            assertEquals(false, saved)
            submitted?.fill('\u0000')
            assertEquals("", compose.activity.window.decorView.findViewWithTag<EditText>("voice_native_key").text.toString())
        }
        compose.onNodeWithTag("voice_key_once").assertIsNotEnabled()
    }

    @Test fun ordinaryManualEntryUsesTheSameExplicitSaveActionWithoutClipboardRead() {
        var reads = 0
        var submitted: CharArray? = null
        var saved = false
        compose.setContent {
            MaterialTheme {
                VoiceKeyEntry(true, true, submit = { chars, persist -> submitted = chars; saved = persist },
                    clipboardRead = { reads++; null })
            }
        }
        onView(withTagValue(equalTo("voice_native_key"))).perform(replaceText("fixture-manual-entry"))
        compose.onNodeWithTag("voice_key_save").assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(0, reads)
            assertTrue(saved)
            assertArrayEquals("fixture-manual-entry".toCharArray(), submitted)
            submitted?.fill('\u0000')
        }
    }
}
