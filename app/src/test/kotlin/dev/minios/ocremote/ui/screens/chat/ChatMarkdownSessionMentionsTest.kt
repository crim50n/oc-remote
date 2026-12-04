package dev.minios.ocremote.ui.screens.chat

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextDecoration
import com.mikepenz.markdown.utils.buildMarkdownAnnotatedString
import dev.minios.ocremote.ui.components.interactiveMarkdownLinks
import dev.minios.ocremote.ui.components.linkifyMarkdownBareWebText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatMarkdownSessionMentionsTest {
    @Test fun plainUserTextLinksOnlyTheExactIdWithoutChangingCopyText() {
        val source = "возобнови сессию $TARGET"
        val rendered = Rendered(source)
        assertEquals(source, rendered.text.text.trim())
        assertEquals(listOf(TARGET), rendered.labels)
        assertEquals(TextDecoration.Underline, rendered.links.single().item.styles?.style?.textDecoration)
        assertTrue(rendered.sessions.isEmpty())
        rendered.tapLinks()
        assertEquals(listOf(TARGET), rendered.sessions)
        assertTrue(rendered.uris.isEmpty())
    }

    @Test fun assistantProseFormattingAndExactInlineCodeKeepTheirRenderedText() {
        val markdown = "Both (**$TARGET**) and `$OTHER`, or _${TARGET}_."
        val enabled = Rendered(markdown)
        val disabled = Rendered(markdown, enabled = false)
        assertEquals(disabled.text.text, enabled.text.text)
        assertEquals(disabled.text.spanStyles, enabled.text.spanStyles)
        assertEquals(listOf(TARGET, OTHER, TARGET), enabled.labels)
        assertTrue(disabled.links.isEmpty())
        enabled.tapLinks()
        assertEquals(listOf(TARGET, OTHER, TARGET), enabled.sessions)
    }

    @Test fun explicitLinksReferencesAndUrlsKeepTheirOriginalDestination() {
        val markdown = "[$TARGET](https://example.org/manual), [$TARGET][doc], " +
            "https://example.org/$TARGET, example.org/view?id=$TARGET, `/tmp/$TARGET`, $TARGET.\n\n" +
            "[doc]: https://example.org/reference"
        val enabled = Rendered(markdown)
        val disabled = Rendered(markdown, enabled = false)
        assertEquals(disabled.text.text, enabled.text.text)
        enabled.tapLinks()
        disabled.tapLinks()
        assertEquals(listOf(TARGET), enabled.sessions)
        assertEquals(disabled.uris, enabled.uris)
        assertEquals(listOf("https://example.org/manual", "https://example.org/reference",
            "https://example.org/$TARGET", "https://example.org/view?id=$TARGET", "/tmp/$TARGET"), enabled.uris)
    }

    @Test fun onlyStandaloneGeneratedIdsAreRecognizedAndCurrentSessionIsNotClickable() {
        val source = "prefix_$TARGET $TARGET-suffix $TARGET.txt /$TARGET " +
            "ses_dd65cc893ffeQ46kVuYL1ttT $OTHER.\n\n" +
            "```\n$TARGET\n```\n\n    $TARGET\n\n" +
            "`opencode --session $TARGET` and [$TARGET](javascript:invalid)"
        val rendered = Rendered(source, currentSessionId = OTHER)
        assertTrue(rendered.links.isEmpty())
        assertEquals(Rendered(source, enabled = false).text.text, rendered.text.text)
    }

    private class Rendered(source: String, enabled: Boolean = true, currentSessionId: String? = null) {
        val uris = mutableListOf<String>()
        val sessions = mutableListOf<String>()
        val text = linkifyMarkdownBareWebText(source, ChatMarkdownFlavour).buildMarkdownAnnotatedString(
            TextStyle.Default, SpanStyle(), SpanStyle(), ChatMarkdownFlavour,
            interactiveMarkdownLinks(
                if (enabled) chatMarkdownSessionMentions(Color.Blue, currentSessionId) { sessions += it }
                else ChatMarkdownAnnotator,
                Color.Blue,
                allowServerFileLinks = true,
            ) { uris += it },
        )
        val links = text.getLinkAnnotations(0, text.length)
        val labels = links.map { text.text.substring(it.start, it.end) }

        fun tapLinks() {
            links.forEach { requireNotNull(it.item.linkInteractionListener).onClick(it.item) }
        }
    }

    private companion object {
        const val TARGET = "ses_dd65cc893ffeQ46kVuYL1ttT4A"
        const val OTHER = "ses_dd65cc893ffdA12bCdEF3ghiJk"
    }
}
