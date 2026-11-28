package dev.minios.ocremote

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import android.graphics.Rect
import android.graphics.Bitmap
import android.util.Log
import android.accessibilityservice.AccessibilityServiceInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inspector.WindowInspector
import android.view.inputmethod.EditorInfo
import androidx.compose.ui.geometry.Offset
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.filters.SdkSuppress
import androidx.test.espresso.Espresso
import dev.minios.ocremote.ui.screens.chat.ChatInputBar
import dev.minios.ocremote.ui.screens.chat.ComposerExpandButton
import dev.minios.ocremote.ui.screens.chat.FullScreenComposerEditor
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.After
import java.io.File

/** Shared value/selection, real full-window editor; no chat server, recognizer or send operation. */
@OptIn(ExperimentalTestApi::class)
class ComposerEditorTest {
    private val durationScale = ComposerTestDurationScale()
    @get:Rule val compose = createComposeRule(effectContext = durationScale)
    private fun text(id: Int) = InstrumentationRegistry.getInstrumentation().targetContext.getString(id)
    private var originalAccessibilityFlags: Int? = null
    private var rotated = false

    @After fun restoreAutomation() {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        originalAccessibilityFlags?.let { original ->
            automation.serviceInfo = automation.serviceInfo.apply { flags = original }
        }
        if (rotated) automation.setRotation(android.app.UiAutomation.ROTATION_UNFREEZE)
    }

    @Test fun focusedEmptyComposerExpandsAndDoneRestoresInlineFocus() {
        var value by mutableStateOf(TextFieldValue(""))
        compose.setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Bottom) {
                    ChatInputBar(
                        textFieldValue = value,
                        onTextFieldValueChange = { value = it },
                        onSend = { fail("Expanding and collapsing must never send") },
                        onStop = {},
                        isSending = false,
                    )
                }
            }
        }
        val expand = compose.onNodeWithContentDescription(text(R.string.composer_expand))
        val collapse = compose.onNodeWithContentDescription(text(R.string.composer_collapse))
        val inline = compose.onNodeWithTag("chat-composer-field")
        val editor = compose.onNodeWithTag("composer_fullscreen_text")
        expand.assertDoesNotExist()
        inline.performTouchInput { click() }
        inline.assertIsFocused()
        expand.assertIsDisplayed().performClick()
        editor.assertIsDisplayed().assertIsFocused()
            .assert(hasContentDescription(text(R.string.composer_editor_title)))
        compose.onNodeWithText(text(R.string.composer_editor_title), useUnmergedTree = true).assertDoesNotExist()
        collapse.assertHasClickAction().performClick()
        editor.assertDoesNotExist()
        inline.assertIsFocused()
        expand.assertIsDisplayed()
        compose.runOnIdle { assertEquals("", value.text) }
    }

    @Test fun collapseRetainsEditedDraftAndSelection() {
        var value by mutableStateOf(TextFieldValue("hello\nworld"))
        compose.setContent {
            MaterialTheme {
                var expanded by remember { mutableStateOf(false) }
                ComposerExpandButton { expanded = true }
                if (expanded) FullScreenComposerEditor(value, { value = it }, false, { expanded = false })
            }
        }
        compose.runOnIdle { value = value.copy(selection = TextRange(2, 8)) }
        compose.onNodeWithContentDescription(text(R.string.composer_expand)).assertIsDisplayed().performClick()
        compose.onNodeWithTag("composer_fullscreen_text").assertIsDisplayed()
        compose.runOnIdle { assertEquals(TextRange(2, 8), value.selection) }
        compose.onNodeWithTag("composer_fullscreen_text").performTextInput(" replacement\n")
        compose.onNodeWithTag("composer_fullscreen_text").performSemanticsAction(SemanticsActions.SetSelection) {
            it(1, 4, true)
        }
        compose.onNodeWithContentDescription(text(R.string.composer_collapse)).performClick()
        compose.onNodeWithTag("composer_fullscreen_text").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals("he replacement\nrld", value.text)
            assertEquals(TextRange(1, 4), value.selection)
        }
        compose.onNodeWithContentDescription(text(R.string.composer_expand)).performClick()
        compose.runOnIdle {
            assertEquals("he replacement\nrld", value.text)
            assertEquals(TextRange(1, 4), value.selection)
        }
    }

    @Test fun clearedTextDoesNotDismissAnEditorOrLoseItsCurrentValue() {
        var value by mutableStateOf(TextFieldValue("draft"))
        var amoled by mutableStateOf(false)
        compose.setContent {
            OpenCodeTheme(darkTheme = amoled, amoledDark = amoled) {
                var expanded by remember { mutableStateOf(false) }
                if (value.text.isNotEmpty()) ComposerExpandButton { expanded = true }
                if (expanded) FullScreenComposerEditor(value, { value = it }, false, { expanded = false })
            }
        }
        compose.onNodeWithContentDescription(text(R.string.composer_expand)).performClick()
        compose.onNodeWithTag("composer_fullscreen_text").performTextClearance()
        compose.onNodeWithTag("composer_fullscreen_text").assertIsDisplayed()
        compose.onNodeWithText(text(R.string.chat_input_hint)).assertIsDisplayed()
        captureDraftEditor("light")
        compose.runOnIdle { amoled = true }
        captureDraftEditor("amoled")
        compose.onNodeWithContentDescription(text(R.string.composer_collapse)).performClick()
        compose.onNodeWithContentDescription(text(R.string.composer_expand)).assertDoesNotExist()
        compose.runOnIdle { assertEquals("", value.text) }
    }

    private fun captureDraftEditor(theme: String) {
        if (InstrumentationRegistry.getArguments().getString("captureComposerUi") != "true") return
        compose.waitForIdle()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(instrumentation.targetContext.cacheDir, "chat-composer-editor-$theme.png").outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            bitmap.recycle()
        }
    }

    @Test fun touchSelectedWordRetainsSelectionWhenCollapsingAndReopening() {
        val draft = "alpha beta gamma\nsecond line"
        var value by mutableStateOf(TextFieldValue(draft, TextRange(draft.length)))
        compose.setContent {
            MaterialTheme {
                var expanded by remember { mutableStateOf(false) }
                ComposerExpandButton { expanded = true }
                if (expanded) FullScreenComposerEditor(value, { value = it }, false, { expanded = false })
            }
        }
        compose.onNodeWithContentDescription(text(R.string.composer_expand)).performClick()
        compose.onNodeWithTag("composer_fullscreen_text").performTouchInput {
            longClick(Offset(40f, 30f))
        }
        compose.waitUntil(10_000) { !value.selection.collapsed }
        compose.runOnIdle { assertEquals(TextRange(0, 5), value.selection) }
        compose.onNodeWithContentDescription(text(R.string.composer_collapse)).performClick()
        compose.runOnIdle {
            assertEquals(draft, value.text)
            assertEquals(TextRange(0, 5), value.selection)
        }
        compose.onNodeWithContentDescription(text(R.string.composer_expand)).performClick()
        compose.runOnIdle { assertEquals(TextRange(0, 5), value.selection) }
    }

    @Test fun changingSessionClosesEditorWithoutCopyingTheOldDraftToTheNewOwner() {
        var session by mutableStateOf("first")
        val drafts = mutableStateMapOf(
            "first" to TextFieldValue("first draft"),
            "second" to TextFieldValue("second draft"),
        )
        compose.setContent {
            MaterialTheme {
                var expanded by remember(session) { mutableStateOf(false) }
                val owner = session
                ComposerExpandButton { expanded = true }
                if (expanded) FullScreenComposerEditor(
                    drafts.getValue(owner), { drafts[owner] = it }, false, { expanded = false },
                )
            }
        }
        compose.onNodeWithContentDescription(text(R.string.composer_expand)).performClick()
        compose.onNodeWithTag("composer_fullscreen_text").performTextReplacement("changed first draft")
        compose.runOnIdle { session = "second" }
        compose.onNodeWithTag("composer_fullscreen_text").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals("changed first draft", drafts.getValue("first").text)
            assertEquals("second draft", drafts.getValue("second").text)
        }
    }

    @Test fun collapseKeepsTheModalUntilItsExitFinishes() {
        verifyExitTiming(expectAnimation = true)
    }

    @Test fun disabledAnimationScaleDoesNotHoldTheModalOpen() {
        durationScale.scaleFactor = 0f
        verifyExitTiming(expectAnimation = false)
    }

    @SdkSuppress(minSdkVersion = 29)
    @Test fun doneKeepsLateImeCommitButNotSelectionCleanup() {
        var value by mutableStateOf(TextFieldValue("teh", TextRange(3)))
        var transferred: TextFieldValue? = null
        compose.setContent {
            MaterialTheme {
                var expanded by remember { mutableStateOf(false) }
                ComposerExpandButton { expanded = true }
                if (expanded) {
                    FullScreenComposerEditor(value, { value = it }, false, {
                        transferred = value
                        expanded = false
                    })
                }
            }
        }
        compose.onNodeWithContentDescription(text(R.string.composer_expand)).performClick()
        compose.onNodeWithTag("composer_fullscreen_text").assertIsFocused()
        val connection = compose.runOnIdle {
            val root = WindowInspector.getGlobalWindowViews().single { it.hasWindowFocus() }
            val focused = requireNotNull(root.findFocus())
            requireNotNull(focused.onCreateInputConnection(EditorInfo()))
        }
        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithContentDescription(text(R.string.composer_collapse)).performClick()
            compose.mainClock.advanceTimeBy(64)
            compose.runOnIdle {
                assertNull("Done should still own the IME before transfer", transferred)
                assertTrue(connection.setComposingRegion(0, 3))
                assertTrue(connection.commitText("the", 1))
                assertTrue(connection.setSelection(0, 0))
            }
            compose.runOnIdle {
                assertEquals("the", value.text)
                assertEquals(TextRange(3), value.selection)
            }
            compose.mainClock.advanceTimeBy(320)
            compose.onNode(isDialog()).assertDoesNotExist()
            compose.runOnIdle {
                assertEquals("the", transferred?.text)
                assertEquals(TextRange(3), transferred?.selection)
            }
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    private fun verifyExitTiming(expectAnimation: Boolean) {
        var closed = 0
        compose.setContent {
            MaterialTheme {
                var expanded by remember { mutableStateOf(false) }
                ComposerExpandButton { expanded = true }
                if (expanded) {
                    FullScreenComposerEditor(TextFieldValue("test"), {}, false, { restoreKeyboard ->
                        assertTrue(restoreKeyboard)
                        closed++
                        expanded = false
                    })
                }
            }
        }
        compose.onNodeWithContentDescription(text(R.string.composer_expand)).performClick()
        compose.onNodeWithTag("composer_fullscreen_text").assertIsDisplayed()
        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithContentDescription(text(R.string.composer_collapse)).performClick()
            compose.mainClock.advanceTimeBy(96)
            compose.runOnIdle { assertEquals(if (expectAnimation) 0 else 1, closed) }
            if (expectAnimation) {
                compose.onNode(isDialog()).assertExists()
                compose.mainClock.advanceTimeBy(260)
            }
            compose.onNode(isDialog()).assertDoesNotExist()
            compose.runOnIdle { assertEquals(1, closed) }
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @SdkSuppress(minSdkVersion = 29)
    @Test fun longDraftKeepsCaretAboveRealKeyboardDuringInsertionPasteAndReopen() {
        verifyLongDraftWithRealKeyboard()
    }

    @SdkSuppress(minSdkVersion = 29)
    @Test fun landscapeLongDraftKeepsCaretAboveRealKeyboard() {
        rotated = true
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        assertTrue(automation.setRotation(android.app.UiAutomation.ROTATION_FREEZE_90))
        compose.waitUntil(10_000) {
            val screenshot = automation.takeScreenshot() ?: return@waitUntil false
            try {
                screenshot.width > screenshot.height
            } finally {
                screenshot.recycle()
            }
        }
        verifyLongDraftWithRealKeyboard()
    }

    private fun verifyLongDraftWithRealKeyboard() {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        originalAccessibilityFlags = automation.serviceInfo.flags
        automation.serviceInfo = automation.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        val initial = (1..80).joinToString("\n") { "Line $it: a sufficiently long draft entry" }
        var value by mutableStateOf(TextFieldValue(initial, TextRange(initial.length)))
        var clipboard: androidx.compose.ui.platform.ClipboardManager? = null
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme(primary = Color.Magenta)) {
                clipboard = LocalClipboardManager.current
                var expanded by remember { mutableStateOf(false) }
                ComposerExpandButton { expanded = true }
                if (expanded) FullScreenComposerEditor(value, { value = it }, false, { expanded = false })
            }
        }
        compose.onNodeWithContentDescription(text(R.string.composer_expand)).performClick()
        val editor = compose.onNodeWithTag("composer_fullscreen_text")

        fun keyboardTop(): Int? {
            val window = automation.windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
                ?: return null
            val bounds = Rect()
            window.getBoundsInScreen(bounds)
            return bounds.top
        }

        compose.waitUntil(10_000) { keyboardTop() != null }

        fun assertVisibleCaret(stage: String, expectedOffset: Int) {
            var measured = "no focused editor with a visible IME"
            try {
                compose.waitUntil(10_000) {
                    val imeTop = keyboardTop() ?: return@waitUntil false
                    val node = editor.fetchSemanticsNode()
                    val done = compose.onNodeWithContentDescription(text(R.string.composer_collapse)).fetchSemanticsNode()
                    compose.runOnUiThread {
                        val window = WindowInspector.getGlobalWindowViews().singleOrNull { it.hasWindowFocus() }
                            ?: return@runOnUiThread false
                        val selection = node.config.getOrNull(SemanticsProperties.TextSelectionRange)
                        measured = "focused=${node.config.getOrNull(SemanticsProperties.Focused)}, selection=$selection, imeTop=$imeTop"
                        if (node.config.getOrNull(SemanticsProperties.Focused) != true ||
                            selection != TextRange(expectedOffset)
                        ) return@runOnUiThread false
                        val layouts = mutableListOf<TextLayoutResult>()
                        val layoutAction = node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action
                        if (layoutAction?.invoke(layouts) != true) return@runOnUiThread false
                        val layout = layouts.single()
                        if (layout.layoutInput.text.text != value.text) return@runOnUiThread false
                        val origin = IntArray(2).also(window::getLocationOnScreen)
                        val windowOffset = Offset(origin[0].toFloat(), origin[1].toFloat())
                        // Clipped viewport versus caret at the actual, scrolled text origin. The real
                        // IME sets the screen-space boundary; cursor blink phase cannot hide a regression.
                        val field = node.boundsInWindow.translate(windowOffset)
                        val action = done.boundsInWindow.translate(windowOffset)
                        if (action.top < field.bottom || action.bottom > imeTop + 1) {
                            measured = "Done must be below the editor and above the IME: $action, field=$field, imeTop=$imeTop"
                            return@runOnUiThread false
                        }
                        val caret = layout.getCursorRect(expectedOffset).translate(node.positionInWindow + windowOffset)
                        measured = "field=$field caret=$caret imeTop=$imeTop offset=$expectedOffset"
                        // In short landscape the entire viewport can be shorter than one line.
                        // In that case the caret should span the viewport instead of fitting inside it.
                        val visibleHeight = minOf(caret.bottom, field.bottom, imeTop.toFloat()) -
                            maxOf(caret.top, field.top)
                        field.bottom <= imeTop + 1 && visibleHeight > 0f &&
                            visibleHeight >= minOf(caret.height, field.height) - 2f
                    }
                }
            } catch (error: ComposeTimeoutException) {
                throw AssertionError("$stage caret was not visible: $measured", error)
            }
            Log.i("ComposerEditorTest", "$stage $measured")
            automation.takeScreenshot()?.let { screenshot ->
                try {
                    val context = InstrumentationRegistry.getInstrumentation().targetContext
                    val orientation = if (rotated) "landscape" else "portrait"
                    File(context.cacheDir, "composer-$orientation-${stage.replace(' ', '-')}.png")
                        .outputStream().use { screenshot.compress(Bitmap.CompressFormat.PNG, 100, it) }
                } finally {
                    screenshot.recycle()
                }
            }
        }

        assertVisibleCaret("initial end", initial.length)
        val insertedEnd = "\nadded end line\nanother end line"
        editor.performTextInput(insertedEnd)
        assertVisibleCaret("after end insertion", initial.length + insertedEnd.length)
        val pasted = (1..20).joinToString("\n", prefix = "\n") { "Pasted line $it" }
        compose.runOnIdle { clipboard!!.setText(AnnotatedString(pasted)) }
        editor.performSemanticsAction(SemanticsActions.PasteText)
        compose.runOnIdle { assertTrue(value.text.endsWith(pasted)) }
        assertVisibleCaret("after paste", initial.length + insertedEnd.length + pasted.length)

        val middle = initial.indexOf("Line 40")
        // Match performTextInputSelection: offsets in the original text, not TalkBack's
        // transformed-text/selection-toolbar mode.
        editor.performSemanticsAction(SemanticsActions.SetSelection) { it(middle, middle, true) }
        val insertedMiddle = "middle insertion "
        editor.performTextInput(insertedMiddle)
        assertVisibleCaret("after middle insertion", middle + insertedMiddle.length)
        editor.performSemanticsAction(SemanticsActions.SetSelection) { it(middle, middle + 6, true) }
        compose.onNodeWithContentDescription(text(R.string.composer_collapse)).performClick()
        compose.runOnIdle { assertEquals(TextRange(middle, middle + 6), value.selection) }
        compose.onNodeWithContentDescription(text(R.string.composer_expand)).performClick()
        compose.runOnIdle {
            assertEquals(TextRange(middle, middle + 6), value.selection)
            assertTrue(value.text.contains(insertedMiddle))
            assertTrue(value.text.endsWith(pasted))
        }
        compose.waitUntil(10_000) {
            keyboardTop() != null &&
                editor.fetchSemanticsNode().config.getOrNull(SemanticsProperties.Focused) == true
        }
        val end = compose.runOnIdle { value.text.length }
        editor.performSemanticsAction(SemanticsActions.SetSelection) {
            assertTrue("Reopened editor must accept the new caret position", it(end, end, true))
        }
        assertVisibleCaret("reopened end", end)
        val retained = value
        Espresso.pressBack()
        compose.waitUntil(10_000) { keyboardTop() == null }
        editor.assertIsDisplayed()
        compose.runOnIdle { assertEquals(retained.text, value.text) }
        Espresso.pressBack()
        editor.assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(retained.text, value.text)
            assertEquals(retained.selection, value.selection)
        }
    }
}

private class ComposerTestDurationScale(override var scaleFactor: Float = 1f) : MotionDurationScale
