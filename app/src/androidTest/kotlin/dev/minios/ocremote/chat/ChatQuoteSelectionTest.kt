package dev.minios.ocremote.chat

import android.graphics.Rect
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.filters.SdkSuppress
import dev.minios.ocremote.R
import dev.minios.ocremote.data.repository.DraftQuote
import dev.minios.ocremote.ui.screens.chat.ChatInputBar
import dev.minios.ocremote.ui.screens.chat.MarkdownContent
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
@SdkSuppress(minSdkVersion = 29)
class ChatQuoteSelectionTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun nativeToolbarQuotesOnlyTheSelectedAssistantFragmentAndKeepsTheDraft() = withToolbar { automation ->
        val displayed = "Prefix alpha Béta suffix."
        val expected = "alpha Béta"
        var quote by mutableStateOf<DraftQuote?>(null)
        val draft = "Existing reply"
        val clipboard = SelectionTestClipboard()
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalClipboardManager provides clipboard) {
                    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.SpaceBetween) {
                        MarkdownContent("Prefix alpha **Béta** suffix.", MaterialTheme.colorScheme.onSurface, isUser = false,
                            onQuote = { quote = DraftQuote("assistant-quote", it) })
                        ChatInputBar(
                            textFieldValue = TextFieldValue(draft),
                            onTextFieldValueChange = {},
                            onSend = {},
                            onStop = {},
                            isSending = false,
                            quotes = listOfNotNull(quote),
                            onRemoveQuote = { quote = null },
                        )
                    }
                }
            }
        }
        val message = compose.onNodeWithText(displayed)
        val layout = message.textLayout()
        val start = layout.getBoundingBox(displayed.indexOf("alpha") + 2).center
        val after = layout.getBoundingBox(displayed.indexOf(" suffix"))
        message.longPressAndDrag(start, Offset(after.left + 1f, after.center.y))

        val copy = android.R.string.copy.label()
        val quoteAction = R.string.chat_quote_action.label()
        val selectAll = android.R.string.selectAll.label()
        compose.waitUntil(5_000) {
            listOf(copy, quoteAction, selectAll).all { automation.find(it) != null }
        }
        val itemBounds = listOf(copy, quoteAction, selectAll).map {
            requireNotNull(automation.find(it)).bounds
        }
        assertTrue("Native selection actions are in order", itemBounds.zipWithNext().all { (a, b) -> a.left < b.left })
        assertTrue(requireNotNull(automation.find(quoteAction)).click())

        compose.waitUntil(5_000) { automation.find(quoteAction) == null && quote != null }
        assertEquals(expected, quote?.text)
        assertNotEquals(displayed, quote?.text)
        assertNull(clipboard.contents)
        compose.onNodeWithText(expected).assertExists()
        compose.onNodeWithText(R.string.chat_quote_add_comment.label()).assertExists()
        compose.onNodeWithTag("chat-composer-field").assertTextEquals(draft).assertIsNotFocused()
        compose.onNodeWithContentDescription(R.string.chat_quote_remove.label()).performClick()
        compose.onNodeWithTag("chat-composer-quote-assistant-quote").assertDoesNotExist()
        compose.onNodeWithTag("chat-composer-field").assertTextEquals(draft).assertIsNotFocused()
        assertNull(quote)

        message.longPressAndDrag(start)
        compose.waitUntil(5_000) { automation.find(copy) != null }
        assertTrue(requireNotNull(automation.find(copy)).click())
        compose.waitUntil(5_000) { automation.find(copy) == null }
        compose.runOnIdle {
            assertEquals("alpha", clipboard.contents?.text)
            assertNull(quote)
        }
    }

    @Test fun nativeUserSelectionCanSelectAllAcrossParagraphsAndQuoteUnicodeWithoutClipboard() = withToolbar { automation ->
        val first = "Первая строка"
        val second = "Second paragraph 🖖🏽"
        val clipboard = SelectionTestClipboard(AnnotatedString("keep clipboard"))
        var quote by mutableStateOf<String?>(null)
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalClipboardManager provides clipboard) {
                    MarkdownContent("$first\n\n$second", MaterialTheme.colorScheme.onPrimaryContainer, isUser = true,
                        onQuote = { quote = it })
                }
            }
        }
        val paragraph = compose.onNodeWithText(first)
        paragraph.longPressAndDrag(paragraph.textLayout().getBoundingBox(2).center)
        val selectAll = android.R.string.selectAll.label()
        compose.waitUntil(5_000) { automation.find(selectAll) != null }
        assertTrue(requireNotNull(automation.find(selectAll)).click())
        compose.waitForIdle()
        val quoteAction = R.string.chat_quote_action.label()
        compose.waitUntil(5_000) { automation.find(quoteAction) != null }
        assertTrue(requireNotNull(automation.find(quoteAction)).click())
        compose.runOnIdle {
            assertEquals("$first\n\n$second", quote)
            assertEquals("keep clipboard", clipboard.contents?.text)
        }
    }

    private fun SemanticsNodeInteraction.textLayout(): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        return layouts.single()
    }

    private fun SemanticsNodeInteraction.longPressAndDrag(start: Offset, end: Offset? = null) {
        performTouchInput { down(start) }
        val hold = ViewConfiguration.getLongPressTimeout().toLong() + 180
        runBlocking { delay(hold) }
        performTouchInput {
            advanceEventTime(hold)
            end?.let { moveTo(it) }
            up()
        }
    }

    private fun Int.label() = compose.activity.getString(this)

    private fun withToolbar(test: (NativeSelectionToolbar) -> Unit) = test(NativeSelectionToolbar())
}

private class SelectionTestClipboard(initial: AnnotatedString? = null) : ClipboardManager {
    var contents = initial
        private set

    override fun setText(annotatedString: AnnotatedString) { contents = annotatedString }
    override fun getText(): AnnotatedString? = contents
}

/** Inspect Android's actual floating-toolbar window without waiting on accessibility-service caching. */
internal class NativeSelectionToolbar {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    fun find(label: String): NativeSelectionAction? {
        var result: NativeSelectionAction? = null
        instrumentation.runOnMainSync {
            val view = WindowInspector.getGlobalWindowViews().firstNotNullOfOrNull { window ->
                window.findViewWithTag<View>("floating_toolbar")?.findAction(label)
            } ?: return@runOnMainSync
            val (x, y) = IntArray(2).also(view::getLocationOnScreen)
            val bounds = Rect(x, y, x + view.width, y + view.height)
            result = NativeSelectionAction(bounds) {
                var accepted = false
                instrumentation.runOnMainSync { if (view.isAttachedToWindow && view.isShown) accepted = view.performClick() }
                accepted
            }
        }
        return result
    }

    private fun View.findAction(label: String): View? {
        if (isShown && isClickable && contentDescription?.toString() == label) return this
        if (this is ViewGroup) {
            return (0 until childCount).firstNotNullOfOrNull { getChildAt(it).findAction(label) }
        }
        return null
    }
}

internal data class NativeSelectionAction(val bounds: Rect, val click: () -> Boolean)
