package dev.minios.ocremote.ui.screens.chat

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.style.TextDecoration
import com.mikepenz.markdown.model.DefaultMarkdownAnnotator
import com.mikepenz.markdown.model.MarkdownAnnotator
import com.mikepenz.markdown.utils.getUnescapedTextInNode
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes

// Generated OpenCode IDs have 12 hex timestamp characters followed by 14 base62 characters.
private const val SESSION_ID = "ses_[0-9a-f]{12}[A-Za-z0-9]{14}"
private val wholeSessionId = Regex(SESSION_ID)
private val sessionMention = Regex(
    """(?<![\p{L}\p{N}_./\\@#=%-])$SESSION_ID(?![\p{L}\p{N}_/\\@#=%-]|\.[\p{L}\p{N}])""",
)

private val nonProseNodes = setOf(
    MarkdownElementTypes.INLINE_LINK, MarkdownElementTypes.FULL_REFERENCE_LINK,
    MarkdownElementTypes.SHORT_REFERENCE_LINK, MarkdownElementTypes.IMAGE,
    MarkdownElementTypes.AUTOLINK, MarkdownElementTypes.LINK_DEFINITION,
    MarkdownElementTypes.CODE_FENCE, MarkdownElementTypes.CODE_BLOCK,
    MarkdownElementTypes.HTML_BLOCK,
)

/**
 * Compose's inline link can invoke its click on a held touch release even inside a
 * SelectionContainer. Observe, rather than consume, that release so selection still owns it.
 */
internal class SessionMentionTouch {
    var releasingLongPress: Boolean = false
        private set

    fun observe(modifier: Modifier): Modifier = modifier.pointerInput(this) {
        try {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                if (down.type != PointerType.Touch) return@awaitEachGesture
                var pressed: Boolean
                do {
                    val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id }
                        ?: break
                    pressed = change.pressed
                    if (change.changedToUpIgnoreConsumed() &&
                        change.uptimeMillis - down.uptimeMillis >= viewConfiguration.longPressTimeoutMillis
                    ) {
                        releasingLongPress = true
                        awaitPointerEvent(PointerEventPass.Final)
                        releasingLongPress = false
                    }
                } while (pressed)
            }
        } finally {
            releasingLongPress = false
        }
    }
}

internal fun chatMarkdownSessionMentions(
    linkColor: Color,
    currentSessionId: String?,
    openSession: (String) -> Unit,
): MarkdownAnnotator {
    val style = TextLinkStyles(SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline))
    return DefaultMarkdownAnnotator { content, node ->
        if (node.type != MarkdownTokenTypes.TEXT) {
            return@DefaultMarkdownAnnotator ChatMarkdownAnnotator.annotate?.invoke(this, content, node) == true
        }

        val text = node.getUnescapedTextInNode(content)
        if ("ses_" !in text) return@DefaultMarkdownAnnotator false
        val parents = generateSequence(node.parent) { it.parent }
        if (parents.any { it.type in nonProseNodes }) return@DefaultMarkdownAnnotator false
        val code = parents.firstOrNull { it.type == MarkdownElementTypes.CODE_SPAN }
        if (code != null && !wholeSessionId.matches(content.substring(code.startOffset, code.endOffset).trim('`').trim())) {
            return@DefaultMarkdownAnnotator false
        }

        var end = 0
        for (match in sessionMention.findAll(text)) {
            val id = match.value
            if (id == currentSessionId) continue
            append(text.substring(end, match.range.first))
            pushLink(LinkAnnotation.Clickable(id, style) { openSession(id) })
            append(id)
            pop()
            end = match.range.last + 1
        }
        if (end == 0) return@DefaultMarkdownAnnotator false
        append(text.substring(end))
        true
    }
}
