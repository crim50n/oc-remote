package dev.minios.ocremote.ui.components

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.font.FontFamily
import com.mikepenz.markdown.model.DefaultMarkdownAnnotator
import com.mikepenz.markdown.model.MarkdownAnnotator
import com.mikepenz.markdown.utils.buildMarkdownAnnotatedString
import com.mikepenz.markdown.utils.getUnescapedTextInNode
import dev.minios.ocremote.data.api.parseServerFileLink
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.flavours.gfm.GFMTokenTypes
import org.intellij.markdown.parser.LinkMap

private val knownFilenames = setOf("README", "LICENSE", "Dockerfile", "Makefile", "Containerfile", "CHANGELOG", ".env", ".gitignore")
private val fileExtension = Regex("""^.+\.[A-Za-z0-9]{1,12}$""")

internal fun inlineServerFileLink(text: String): String? {
    val value = text.trim()
    if (markdownLinkDestination(value) !is MarkdownLinkDestination.Workspace) return null
    return value.takeIf(::looksLikeInlineServerFile)
}

private fun looksLikeInlineServerFile(value: String): Boolean {
    if (value.any { it.isWhitespace() || it in "|;&=<>*{}\"'" }) return false
    val file = parseServerFileLink(value) ?: return false
    val name = file.path.substringAfterLast('/').substringAfterLast('\\')
    return '/' in file.path || '\\' in file.path || name in knownFilenames || fileExtension.matches(name)
}

@Composable
fun rememberInteractiveMarkdownLinks(
    fallback: MarkdownAnnotator? = null,
    linkColor: Color = MaterialTheme.colorScheme.primary,
    allowServerFileLinks: Boolean = true,
): MarkdownAnnotator {
    val handler by rememberUpdatedState(LocalUriHandler.current)
    return remember(fallback, linkColor, allowServerFileLinks) {
        interactiveMarkdownLinks(fallback, linkColor, allowServerFileLinks) { handler.openUri(it) }
    }
}

/** Native Compose link gestures remain current while Markdown text streams and selection is enabled. */
internal fun interactiveMarkdownLinks(
    fallback: MarkdownAnnotator?,
    linkColor: Color,
    allowServerFileLinks: Boolean,
    openUri: (String) -> Unit,
): MarkdownAnnotator {
    var referenceRoot: ASTNode? = null
    var references: LinkMap? = null
    val codeStyle = SpanStyle(fontFamily = FontFamily.Monospace)
    val linkStyle = SpanStyle(color = linkColor)
    val labelAnnotator = DefaultMarkdownAnnotator { content, node ->
        if (node.type == GFMTokenTypes.GFM_AUTOLINK || node.type == MarkdownElementTypes.AUTOLINK) {
            append(node.getUnescapedTextInNode(content).removeSurrounding("<", ">"))
            true
        } else fallback?.annotate?.invoke(this, content, node) == true
    }

    fun AnnotatedString.Builder.render(destination: MarkdownLinkDestination?, label: AnnotatedString.Builder.() -> Unit) {
        val value = destination?.takeUnless { it is MarkdownLinkDestination.Workspace && !allowServerFileLinks }?.value
        if (value != null) pushLink(LinkAnnotation.Clickable(value, TextLinkStyles(linkStyle)) { openUri(value) })
        label()
        if (value != null) pop()
    }

    return DefaultMarkdownAnnotator { content, node ->
        val handled = when (node.type) {
            MarkdownElementTypes.INLINE_LINK, MarkdownElementTypes.FULL_REFERENCE_LINK, MarkdownElementTypes.SHORT_REFERENCE_LINK -> {
                val label = node.children.firstOrNull { it.type == MarkdownElementTypes.LINK_TEXT }
                    ?: node.children.firstOrNull { it.type == MarkdownElementTypes.LINK_LABEL }
                val href = if (node.type == MarkdownElementTypes.INLINE_LINK) {
                    node.children.firstOrNull {
                        it.type == MarkdownElementTypes.LINK_DESTINATION || it.type == MarkdownElementTypes.AUTOLINK
                    }
                        ?.let { decodeMarkdownLinkText(content.substring(it.startOffset, it.endOffset)) }
                } else {
                    val ref = node.children.firstOrNull { it.type == MarkdownElementTypes.LINK_LABEL } ?: label
                    if (ref == null) null else {
                        val root = generateSequence(node) { it.parent }.last()
                        if (root !== referenceRoot) {
                            referenceRoot = root
                            references = LinkMap.buildLinkMap(root, content)
                        }
                        references?.getLinkInfo(content.subSequence(ref.startOffset, ref.endOffset))?.destination
                            ?.toString()?.let(::unescapeMarkdownHtml)
                    }
                }
                if (label != null && href != null) {
                    render(markdownLinkDestination(href)) {
                        buildMarkdownAnnotatedString(
                            content, label.children.drop(1).dropLast(1), SpanStyle(), codeStyle, labelAnnotator,
                        )
                    }
                    true
                } else false
            }
            MarkdownElementTypes.AUTOLINK, GFMTokenTypes.GFM_AUTOLINK -> {
                val label = decodeMarkdownLinkText(content.substring(node.startOffset, node.endOffset))
                    .removeSurrounding("<", ">")
                // GFM can identify a www host inside an explicit path like ./www.example.com.
                val embedded = node.type == GFMTokenTypes.GFM_AUTOLINK && node.startOffset > 0 &&
                    content[node.startOffset - 1] in "/\\:@"
                val destination = if (embedded) null else markdownLinkDestination(label)
                    ?.takeUnless { node.type == GFMTokenTypes.GFM_AUTOLINK && it is MarkdownLinkDestination.Workspace }
                render(destination) { append(label) }
                true
            }
            MarkdownElementTypes.CODE_SPAN -> {
                val raw = content.substring(node.startOffset, node.endOffset).trim('`').trim()
                val destination = when (val target = markdownLinkDestination(raw)) {
                    is MarkdownLinkDestination.External -> target.takeIf { it.value.startsWith("http", true) }
                    is MarkdownLinkDestination.Workspace -> target.takeIf { allowServerFileLinks && looksLikeInlineServerFile(raw) }
                    null -> null
                }
                if (destination != null || isMarkdownNetworkDiagnostic(raw)) {
                    render(destination) {
                        pushStyle(codeStyle)
                        append(raw)
                        pop()
                    }
                    true
                } else false
            }
            else -> false
        }
        handled || fallback?.annotate?.invoke(this, content, node) == true
    }
}
