package dev.minios.ocremote

import android.view.KeyEvent
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.minios.ocremote.ui.components.hardwareSubmit
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class HardwareSubmitTest {
    @get:Rule val compose = createComposeRule()
    private val keys by lazy { NativeHardwareKeys(compose) }

    @Test fun enterAndNumpadSubmitOnInitialDownOnlyAndConsumeDefaultFieldAction() {
        var submitted = 0
        var defaultActions = 0
        val received = AtomicInteger()
        val value = mutableStateOf("")
        compose.setContent {
            MaterialTheme {
                OutlinedTextField(value.value, { value.value = it }, singleLine = true,
                    keyboardActions = KeyboardActions(onDone = { defaultActions++ }),
                    modifier = Modifier.testTag("field").onPreviewKeyEvent { received.incrementAndGet(); false }
                        .hardwareSubmit(singleLine = true) { submitted++ })
            }
        }
        keys.focus(compose.onNodeWithTag("field"))
        for (code in listOf(KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER)) {
            for ((action, repeat) in listOf(KeyEvent.ACTION_DOWN to 0, KeyEvent.ACTION_DOWN to 1,
                    KeyEvent.ACTION_DOWN to 4, KeyEvent.ACTION_UP to 0)) {
                val before = received.get()
                keys.throughSystem(code, action, repeat)
                compose.waitUntil(5_000) { received.get() > before }
            }
        }
        compose.runOnIdle {
            assertEquals(2, submitted)
            assertEquals(0, defaultActions)
            assertEquals("", value.value)
            assertEquals(8, received.get())
        }
    }

    @Test fun modifiersDoNotSubmitAndBusyStateUsesLatestEnabledValue() {
        var submitted = 0
        val receivedModifiers = mutableListOf<Int>()
        val enabled = mutableStateOf(true)
        val value = mutableStateOf("")
        compose.setContent {
            MaterialTheme {
                OutlinedTextField(value.value, { value.value = it }, singleLine = true,
                    modifier = Modifier.testTag("field").onPreviewKeyEvent {
                        if (it.nativeKeyEvent.action == KeyEvent.ACTION_DOWN) receivedModifiers += it.nativeKeyEvent.metaState
                        false
                    }.hardwareSubmit(singleLine = true,
                        enabled = enabled.value) { submitted++ })
            }
        }
        keys.focus(compose.onNodeWithTag("field"))
        val modifiers = listOf(KeyEvent.META_SHIFT_ON, KeyEvent.META_CTRL_ON, KeyEvent.META_ALT_ON,
            KeyEvent.META_META_ON, KeyEvent.META_SYM_ON, KeyEvent.META_FUNCTION_ON)
        for (modifier in modifiers) {
            keys.send(KeyEvent.KEYCODE_ENTER, KeyEvent.ACTION_DOWN, modifiers = modifier)
            keys.send(KeyEvent.KEYCODE_ENTER, KeyEvent.ACTION_UP, modifiers = modifier)
        }
        compose.runOnIdle {
            assertEquals(modifiers, receivedModifiers)
            assertEquals(0, submitted)
            enabled.value = false
        }
        keys.send(KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.ACTION_DOWN)
        keys.send(KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.ACTION_UP)
        compose.runOnIdle { assertEquals(0, submitted); enabled.value = true }
        keys.send(KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.ACTION_DOWN)
        keys.send(KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.ACTION_UP)
        compose.runOnIdle { assertEquals(1, submitted) }
    }

    @Test fun multilineKeepsNewlineAndComposingTextIsNotSubmitted() {
        var submitted = 0
        val singleLine = mutableStateOf(false)
        val value = mutableStateOf(TextFieldValue(""))
        val composingDowns = mutableListOf<Boolean>()
        compose.setContent {
            MaterialTheme {
                OutlinedTextField(value.value, { value.value = it }, singleLine = singleLine.value,
                    modifier = Modifier.testTag("field").onPreviewKeyEvent {
                        if (it.nativeKeyEvent.action == KeyEvent.ACTION_DOWN) composingDowns += value.value.composition != null
                        false
                    }.hardwareSubmit(singleLine = singleLine.value,
                        isComposing = value.value.composition != null) { submitted++ })
            }
        }
        keys.focus(compose.onNodeWithTag("field"))
        keys.send(KeyEvent.KEYCODE_ENTER, KeyEvent.ACTION_DOWN)
        keys.send(KeyEvent.KEYCODE_ENTER, KeyEvent.ACTION_UP)
        compose.runOnIdle {
            assertEquals(0, submitted)
            assertEquals("\n", value.value.text)
            singleLine.value = true
            value.value = TextFieldValue("draft", composition = TextRange(0, 5))
        }
        keys.send(KeyEvent.KEYCODE_ENTER, KeyEvent.ACTION_DOWN)
        keys.send(KeyEvent.KEYCODE_ENTER, KeyEvent.ACTION_UP)
        compose.runOnIdle {
            assertEquals(0, submitted)
            assertEquals(listOf(false, true), composingDowns)
        }
    }
}
