package dev.minios.ocremote.ui.components

import com.mikepenz.markdown.utils.getUnescapedTextInNode
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.flavours.MarkdownFlavourDescriptor
import org.intellij.markdown.flavours.gfm.GFMTokenTypes
import org.intellij.markdown.html.entities.EntityConverter
import org.intellij.markdown.parser.LinkMap
import org.intellij.markdown.parser.MarkdownParser

private val htmlEscapes = Regex("&(?:amp|lt|gt|quot);")

// IntelliJ's entity decoder returns HTML-safe text. Destinations are URIs, not HTML.
internal fun unescapeMarkdownHtml(value: String): String = htmlEscapes.replace(value) {
    when (it.value) {
        "&amp;" -> "&"
        "&lt;" -> "<"
        "&gt;" -> ">"
        else -> "\""
    }
}

internal fun decodeMarkdownLinkText(value: String): String =
    unescapeMarkdownHtml(EntityConverter.replaceEntities(value, true, true))

private val plainToken = Regex("""[^\s<>"'`]+""")
private val bracketedIp = Regex("""\[[0-9A-Fa-f:.]+]""")
private val ipv6WithPort = Regex("""\[[0-9A-Fa-f:.]*:[0-9A-Fa-f:.]*]:\d+\S*""")
private val textTypes = setOf(
    MarkdownTokenTypes.TEXT, MarkdownTokenTypes.WHITE_SPACE, MarkdownTokenTypes.COLON,
    MarkdownTokenTypes.LPAREN, MarkdownTokenTypes.RPAREN, MarkdownTokenTypes.LBRACKET,
    MarkdownTokenTypes.RBRACKET, MarkdownTokenTypes.EXCLAMATION_MARK, GFMTokenTypes.GFM_AUTOLINK,
)
private val opaqueTypes = setOf(
    MarkdownElementTypes.CODE_FENCE, MarkdownElementTypes.CODE_BLOCK, MarkdownElementTypes.CODE_SPAN,
    MarkdownElementTypes.INLINE_LINK, MarkdownElementTypes.FULL_REFERENCE_LINK,
    MarkdownElementTypes.SHORT_REFERENCE_LINK, MarkdownElementTypes.IMAGE,
    MarkdownElementTypes.AUTOLINK, MarkdownElementTypes.LINK_DEFINITION,
    MarkdownElementTypes.HTML_BLOCK, MarkdownTokenTypes.HTML_TAG,
)

/**
 * Some bare hosts span multiple Markdown tokens (notably `host:port/path`).
 * Only promote runs of prose tokens, not code, images, link labels or destinations.
 */
internal fun linkifyMarkdownBareWebText(content: String, flavour: MarkdownFlavourDescriptor): String {
    if ('.' !in content && ':' !in content) return content
    val root = MarkdownParser(flavour).buildMarkdownTreeFromString(content)
    val references by lazy { LinkMap.buildLinkMap(root, content) }
    var result: StringBuilder? = null
    var copiedThrough = 0

    fun replace(start: Int, original: String, replacement: String) {
        val builder = result ?: StringBuilder(content.length).also { result = it }
        builder.append(content, copiedThrough, start).append(replacement)
        copiedThrough = start + original.length
    }

    fun promoteRun(start: Int, end: Int) {
        for (match in plainToken.findAll(content.subSequence(start, end))) {
            val offset = start + match.range.first
            val leading = match.value.takeWhile { it == '(' }.length
            val candidateStart = offset + leading
            if (candidateStart == start && start > 0 && content[start - 1] in "/\\:@") continue
            val token = match.value.drop(leading).trimEnd('.', ',', ';', '!', '?')
            val unmatched = (token.count { it == ')' } - token.count { it == '(' }).coerceAtLeast(0)
            val trimmed = token.dropLast(minOf(unmatched, token.takeLastWhile { it == ')' }.length))
                .trimEnd('.', ',', ';', '!', '?')
            val label = if (trimmed.count { it == ':' } == 1) trimmed.removeSuffix(":") else trimmed
            val decoded = decodeMarkdownLinkText(label)
            val destination = bareMarkdownWebUrl(decoded) ?: continue
            val escapedLabel = label.replace("[", "\\[").replace("]", "\\]")
            replace(candidateStart, label, "[$escapedLabel](<${destination.replace("&", "&amp;")}>)")
        }
    }

    fun visit(node: ASTNode) {
        // At the start of a line the parser can mistake [IPv6]:port/path for a
        // reference definition. A literal address has no whitespace after the colon.
        if (node.type == MarkdownElementTypes.LINK_DEFINITION) {
            val raw = content.substring(node.startOffset, node.endOffset)
            if (ipv6WithPort.matches(raw)) {
                if (isMarkdownNetworkDiagnostic(raw)) replace(node.startOffset, raw, "\\$raw")
                else promoteRun(node.startOffset, node.endOffset)
            }
            return
        }
        if (node.type in opaqueTypes) return
        var runStart = -1
        var runEnd = -1
        for (child in node.children) {
            val isText = child.type in textTypes ||
                child.type == MarkdownElementTypes.SHORT_REFERENCE_LINK &&
                child.getUnescapedTextInNode(content).let {
                    bracketedIp.matches(it) && references.getLinkInfo(it) == null
                }
            if (!isText || child.startOffset != runEnd) {
                if (runStart != -1) promoteRun(runStart, runEnd)
                runStart = -1
            }
            if (isText) {
                if (runStart == -1) runStart = child.startOffset
                runEnd = child.endOffset
            } else {
                visit(child)
            }
        }
        if (runStart != -1) promoteRun(runStart, runEnd)
    }

    visit(root)
    return result?.append(content, copiedThrough, content.length)?.toString() ?: content
}
