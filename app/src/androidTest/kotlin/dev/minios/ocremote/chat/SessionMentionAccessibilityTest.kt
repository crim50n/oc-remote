package dev.minios.ocremote.chat

import android.text.Spanned
import android.text.style.ClickableSpan
import android.view.View
import android.view.ViewGroup
import android.view.ViewConfiguration
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.TextToolbarStatus
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import dev.minios.ocremote.ui.screens.chat.MarkdownContent
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class SessionMentionAccessibilityTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun longPressSelectsAndCopiesOriginalTextWithoutOpeningTheSession() {
        val opened = mutableListOf<String>()
        val toolbar = CaptureToolbar()
        var copied: AnnotatedString? = null
        val clipboard = object : ClipboardManager {
            override fun setText(annotatedString: AnnotatedString) { copied = annotatedString }
            override fun getText(): AnnotatedString? = copied
        }
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalClipboardManager provides clipboard, LocalTextToolbar provides toolbar) {
                    MarkdownContent(PROMPT, MaterialTheme.colorScheme.onPrimaryContainer, isUser = true,
                        onOpenSessionMention = opened::add)
                }
            }
        }
        val message = compose.onNodeWithText(PROMPT)
        val layouts = mutableListOf<TextLayoutResult>()
        message.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val linkOffset = layouts.single().getBoundingBox(PROMPT.indexOf(TARGET) + 4).center
        // Dispatch down first, then let the Compose press and selection timeouts actually elapse.
        message.performTouchInput { down(linkOffset) }
        val heldFor = ViewConfiguration.getLongPressTimeout().toLong() + 200L
        runBlocking { delay(heldFor) }
        message.performTouchInput { advanceEventTime(heldFor); up() }
        compose.runOnIdle {
            assertTrue("Long press must not navigate", opened.isEmpty())
            checkNotNull(toolbar.selectAll)()
        }
        compose.runOnIdle {
            checkNotNull(toolbar.copy)()
            assertEquals(PROMPT, copied?.text)
            assertTrue(opened.isEmpty())
        }
    }

    @Test fun assistantInlineCodeExposesAnAndroidAccessibilityClickableSpan() {
        val opened = mutableListOf<String>()
        compose.setContent {
            MaterialTheme {
                MarkdownContent("Continue in `$TARGET`.", MaterialTheme.colorScheme.onSurface, isUser = false,
                    onOpenSessionMention = opened::add)
            }
        }
        compose.waitForIdle()
        val id = compose.onNodeWithText(TARGET, substring = true).fetchSemanticsNode().id
        compose.runOnIdle {
            fun View.mentionSpan(): Pair<View, ClickableSpan>? {
                val message = accessibilityNodeProvider?.createAccessibilityNodeInfo(id)?.text as? Spanned
                if (message != null) {
                    message.getSpans(0, message.length, ClickableSpan::class.java).firstOrNull {
                        message.subSequence(message.getSpanStart(it), message.getSpanEnd(it)).toString() == TARGET
                    }?.let { return this to it }
                }
                if (this is ViewGroup) for (index in 0 until childCount) {
                    getChildAt(index).mentionSpan()?.let { return it }
                }
                return null
            }
            checkNotNull(compose.activity.window.decorView.mentionSpan()) {
                "The exact session ID must be exposed as a span by the Android accessibility node provider"
            }
            assertTrue(opened.isEmpty())
        }
    }

    private class CaptureToolbar : TextToolbar {
        var copy: (() -> Unit)? = null
        var selectAll: (() -> Unit)? = null
        override var status = TextToolbarStatus.Hidden
            private set

        override fun showMenu(
            rect: Rect,
            onCopyRequested: (() -> Unit)?,
            onPasteRequested: (() -> Unit)?,
            onCutRequested: (() -> Unit)?,
            onSelectAllRequested: (() -> Unit)?,
        ) {
            copy = onCopyRequested
            selectAll = onSelectAllRequested
            status = TextToolbarStatus.Shown
        }

        override fun hide() {
            status = TextToolbarStatus.Hidden
        }
    }

    private companion object {
        const val TARGET = "ses_dd65cc893ffeQ46kVuYL1ttT4A"
        const val PROMPT = "возобнови сессию $TARGET"
    }
}
