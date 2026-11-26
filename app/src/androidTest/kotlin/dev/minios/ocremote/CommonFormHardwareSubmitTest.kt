package dev.minios.ocremote

import android.view.KeyEvent
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import dev.minios.ocremote.ui.components.HardwareSubmitTextField
import dev.minios.ocremote.ui.screens.chat.NativeFormCard
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Offline UI regressions; execution requires an Android test device. */
class CommonFormHardwareSubmitTest {
    @get:Rule val compose = createComposeRule()
    private val keys by lazy { NativeHardwareKeys(compose) }

    @Test fun invalidBusyRetryAndImeShareTheSingleLineSubmitWithoutAffectingDraftNewlines() {
        var attempts = 0
        var value by mutableStateOf("")
        var busy by mutableStateOf(false)
        var draft by mutableStateOf(TextFieldValue("draft", TextRange(5)))
        val draftFocus = FocusRequester()
        compose.setContent {
            MaterialTheme {
                Column {
                    HardwareSubmitTextField(value, { value = it }, Modifier.testTag("submit"),
                        submitEnabled = value.isNotBlank() && !busy, onSubmit = {
                            if (!busy) { busy = true; attempts++ }
                        })
                    OutlinedTextField(draft, { draft = it }, Modifier.focusRequester(draftFocus).testTag("draft"))
                }
            }
        }
        keys.focus(compose.onNodeWithTag("submit"))
        keys.send(KeyEvent.KEYCODE_ENTER, KeyEvent.ACTION_DOWN)
        keys.send(KeyEvent.KEYCODE_ENTER, KeyEvent.ACTION_UP)
        compose.runOnIdle { assertEquals(0, attempts) }
        compose.onNodeWithTag("submit").performTextReplacement("retained code")
        for (repeat in listOf(0, 1, 3)) keys.send(KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.ACTION_DOWN, repeat)
        keys.send(KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.ACTION_UP)
        compose.onNodeWithTag("submit").performImeAction()
        compose.runOnIdle { assertEquals(1, attempts); assertEquals("retained code", value); busy = false }
        compose.onNodeWithTag("submit").performImeAction()
        compose.runOnIdle { assertEquals(2, attempts) }
        // Transfer focus without tapping the populated text and opening Android's editor popup.
        compose.runOnIdle { draftFocus.requestFocus() }
        compose.onNodeWithTag("draft").assertIsFocused()
        keys.send(KeyEvent.KEYCODE_ENTER, KeyEvent.ACTION_DOWN)
        keys.send(KeyEvent.KEYCODE_ENTER, KeyEvent.ACTION_UP)
        compose.runOnIdle { assertEquals("draft\n", draft.text); assertEquals(2, attempts) }
    }

    @Test fun nativeOneCodeAuthSubmitsOnceAndRetainsRequiredValidation() {
        var submissions = 0
        val form = Json.parseToJsonElement("""{"id":"auth","fields":[{"key":"code","type":"string","required":true}]}""").jsonObject
        compose.setContent {
            MaterialTheme {
                NativeFormCard(form, "", onSubmit = { answers, _ ->
                    assertEquals(listOf(listOf("123456")), answers)
                    submissions++ // Hold acknowledgement so repeat/IME/button cannot reissue.
                }, onReject = {}, singleCodeSubmit = true)
            }
        }
        val field = compose.onNode(hasSetTextAction())
        keys.focus(field)
        keys.send(KeyEvent.KEYCODE_ENTER, KeyEvent.ACTION_DOWN)
        keys.send(KeyEvent.KEYCODE_ENTER, KeyEvent.ACTION_UP)
        compose.runOnIdle { assertEquals(0, submissions) }
        field.performTextReplacement("123456")
        keys.send(KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.ACTION_DOWN)
        keys.send(KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.ACTION_DOWN, repeat = 2)
        keys.send(KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.ACTION_UP)
        compose.runOnIdle { assertEquals(1, submissions) }
    }

    @Test fun ordinaryNativeTextAnswerStillInsertsNewlineEvenInAuthHost() {
        var submissions = 0
        val form = Json.parseToJsonElement("""{"id":"auth","fields":[{"key":"instructions","type":"string"}]}""").jsonObject
        compose.setContent {
            MaterialTheme {
                NativeFormCard(form, "", onSubmit = { _, _ -> submissions++ }, onReject = {}, singleCodeSubmit = true)
            }
        }
        val field = compose.onNode(hasSetTextAction())
        keys.focus(field)
        keys.send(KeyEvent.KEYCODE_ENTER, KeyEvent.ACTION_DOWN)
        keys.send(KeyEvent.KEYCODE_ENTER, KeyEvent.ACTION_UP)
        field.assertTextContains("\n")
        compose.runOnIdle { assertEquals(0, submissions) }
    }
}
