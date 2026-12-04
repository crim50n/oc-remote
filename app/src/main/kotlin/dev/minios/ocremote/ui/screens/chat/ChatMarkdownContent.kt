package dev.minios.ocremote.ui.screens.chat

import android.view.MotionEvent
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.composables.icons.lucide.*
import com.mikepenz.markdown.coil2.Coil2ImageTransformerImpl
import com.mikepenz.markdown.compose.components.markdownComponents
import com.mikepenz.markdown.compose.elements.MarkdownImage
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.m3.markdownColor
import com.mikepenz.markdown.m3.markdownTypography
import com.mikepenz.markdown.model.DefaultMarkdownAnnotator
import com.mikepenz.markdown.model.ImageData
import com.mikepenz.markdown.model.ImageTransformer
import com.mikepenz.markdown.utils.getUnescapedTextInNode
import dev.minios.ocremote.R
import dev.minios.ocremote.data.repository.downloadMarkdownImage
import dev.minios.ocremote.ui.components.isAmoledTheme
import dev.minios.ocremote.ui.theme.CodeTypography
import kotlinx.coroutines.launch
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.flavours.gfm.GFMTokenTypes

private enum class HtmlErrorViewMode {
    Page,
    Code,
}

@Composable
internal fun ErrorPayloadContent(
    text: String,
    textStyle: TextStyle,
    textColor: Color,
    modifier: Modifier = Modifier,
) {
    if (!looksLikeHtmlPayload(text)) {
        SelectionContainer {
            Text(
                text = text,
                style = textStyle,
                color = textColor,
                modifier = modifier,
            )
        }
        return
    }

    var mode by rememberSaveable(text) { mutableStateOf(HtmlErrorViewMode.Code) }
    val htmlForPreview = remember(text) { normalizeHtmlForEmbeddedPreview(text) }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = mode == HtmlErrorViewMode.Code,
                onClick = { mode = HtmlErrorViewMode.Code },
                label = { Text(stringResource(R.string.chat_error_view_code)) },
            )
            FilterChip(
                selected = mode == HtmlErrorViewMode.Page,
                onClick = { mode = HtmlErrorViewMode.Page },
                label = { Text(stringResource(R.string.chat_error_view_page)) },
            )
        }

        if (mode == HtmlErrorViewMode.Page) {
            val isAmoled = isAmoledTheme()
            val bgColor = if (isAmoled) Color.Black else MaterialTheme.colorScheme.surface
            AndroidView(
                factory = { context ->
                    WebView(context).apply {
                        settings.javaScriptEnabled = false
                        settings.domStorageEnabled = false
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        settings.setSupportMultipleWindows(false)
                        settings.useWideViewPort = true
                        settings.loadWithOverviewMode = true
                        settings.textZoom = 85
                        settings.builtInZoomControls = false
                        settings.displayZoomControls = false
                        webViewClient = WebViewClient()
                        setOnTouchListener { v, event ->
                            if (event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_MOVE) {
                                v.parent?.requestDisallowInterceptTouchEvent(true)
                            }
                            false
                        }
                        setBackgroundColor(bgColor.toArgb())
                    }
                },
                update = { webView ->
                    if (webView.tag != htmlForPreview) {
                        webView.tag = htmlForPreview
                        webView.loadDataWithBaseURL(
                            "https://localhost/",
                            htmlForPreview,
                            "text/html",
                            "UTF-8",
                            null,
                        )
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 220.dp, max = 360.dp)
                    .border(
                        width = 1.dp,
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                        shape = RoundedCornerShape(8.dp),
                    )
                    .clip(RoundedCornerShape(8.dp)),
            )
        } else {
            SelectionContainer {
                Text(
                    text = text,
                    style = textStyle,
                    color = textColor,
                )
            }
        }
    }
}

/**
 * Renders markdown content using mikepenz markdown renderer with code syntax highlighting.
 */
@Composable
internal fun MarkdownContent(
    markdown: String,
    textColor: Color,
    isUser: Boolean,
    allowServerFileLinks: Boolean = true,
    allowImageSaving: Boolean = true,
    currentSessionId: String? = null,
    onOpenSessionMention: ((String) -> Unit)? = null,
) {
    var previewImageUrl by remember { mutableStateOf<String?>(null) }
    val requestSaveImage = LocalImageSaveRequest.current
    val coroutineScope = rememberCoroutineScope()
    val normalizedMarkdown = remember(markdown) {
        dev.minios.ocremote.ui.components.linkifyMarkdownBareWebText(
            normalizeTaskListMarkers(preserveRawHtmlPayload(markdown)), ChatMarkdownFlavour,
        )
    }
    val externalUriHandler = androidx.compose.ui.platform.LocalUriHandler.current
    val uriHandler = remember(externalUriHandler, allowServerFileLinks) {
        if (allowServerFileLinks) externalUriHandler else object : androidx.compose.ui.platform.UriHandler {
            override fun openUri(uri: String) {
                dev.minios.ocremote.ui.components.openMarkdownLink(
                    uri, openWorkspace = {}, openExternal = externalUriHandler::openUri,
                )
            }
        }
    }
    val isAmoled = isAmoledTheme()
    val linkColor = if (isUser) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.primary
    val openSessionMention by rememberUpdatedState(onOpenSessionMention)
    val sessionMentionsEnabled = onOpenSessionMention != null && "ses_" in markdown
    val sessionMentionTouch = remember { SessionMentionTouch() }
    val annotator = remember(linkColor, currentSessionId, sessionMentionsEnabled) {
        if (sessionMentionsEnabled) chatMarkdownSessionMentions(linkColor, currentSessionId) {
            if (!sessionMentionTouch.releasingLongPress) openSessionMention?.invoke(it)
        } else ChatMarkdownAnnotator
    }

    // Inline code: keep text styling, but no opaque background so selection remains visible.
    val inlineCodeFg = when {
        isAmoled -> MaterialTheme.colorScheme.onSurface
        isUser -> MaterialTheme.colorScheme.onPrimaryContainer
        else -> MaterialTheme.colorScheme.primary
    }
    // Code blocks: distinct background
    val codeBlockBg = when {
        isAmoled -> MaterialTheme.colorScheme.surfaceContainerLow
        isUser -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.surfaceContainer
    }
    val codeBlockFg = when {
        isAmoled -> MaterialTheme.colorScheme.onSurface
        isUser -> MaterialTheme.colorScheme.onPrimary
        else -> MaterialTheme.colorScheme.onSurface
    }

    // Font size from settings: small=13sp, medium=14sp (default), large=16sp
    val fontSizeSetting = LocalChatFontSize.current
    val (bodyFontSize, bodyLineHeight) = conversationBodyMetrics(fontSizeSetting)
    val (codeFontSize, codeLineHeight) = when (fontSizeSetting) {
        "small" -> 11.sp to 16.sp
        "large" -> 15.sp to 22.sp
        else -> 13.sp to 20.sp // medium
    }

    // Balanced text style with better line-height for readability
    val bodyStyle = MaterialTheme.typography.bodyMedium.copy(
        color = textColor,
        fontSize = bodyFontSize,
        lineHeight = bodyLineHeight
    )

    val colors = markdownColor(
        text = textColor,
        codeText = codeBlockFg,
        inlineCodeText = inlineCodeFg,
        linkText = when {
            isAmoled -> MaterialTheme.colorScheme.primary
            isUser -> MaterialTheme.colorScheme.onPrimaryContainer
            else -> MaterialTheme.colorScheme.primary
        },
        codeBackground = codeBlockBg,
        inlineCodeBackground = Color.Transparent,
        dividerColor = textColor.copy(alpha = 0.32f)
    )

    val typography = markdownTypography(
        h1 = MaterialTheme.typography.titleLarge.copy(
            color = textColor,
            fontWeight = FontWeight.Bold,
            lineHeight = 32.sp
        ),
        h2 = MaterialTheme.typography.titleMedium.copy(
            color = textColor,
            fontWeight = FontWeight.SemiBold,
            lineHeight = 28.sp
        ),
        h3 = MaterialTheme.typography.titleSmall.copy(
            color = textColor,
            fontWeight = FontWeight.SemiBold,
            lineHeight = 24.sp
        ),
        h4 = MaterialTheme.typography.bodyLarge.copy(
            color = textColor,
            fontWeight = FontWeight.SemiBold
        ),
        h5 = MaterialTheme.typography.bodyMedium.copy(
            color = textColor,
            fontWeight = FontWeight.SemiBold
        ),
        h6 = MaterialTheme.typography.bodyMedium.copy(
            color = textColor.copy(alpha = 0.8f),
            fontWeight = FontWeight.Medium
        ),
        text = bodyStyle,
        code = CodeTypography.copy(color = codeBlockFg, fontSize = codeFontSize, lineHeight = codeLineHeight),
        inlineCode = CodeTypography.copy(
            color = inlineCodeFg,
            fontSize = codeFontSize,
            fontWeight = FontWeight.Medium
        ),
        quote = bodyStyle.copy(
            color = textColor.copy(alpha = 0.65f),
            fontStyle = androidx.compose.ui.text.font.FontStyle.Italic
        ),
        paragraph = bodyStyle,
        ordered = bodyStyle,
        bullet = bodyStyle,
        list = bodyStyle,
        link = bodyStyle.copy(
            color = MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.Medium
        )
    )

    val components = markdownComponents(
        codeBlock = safeHighlightedCodeBlock,
        codeFence = safeHighlightedCodeFence,
        image = { model ->
            val imageUrl = remember(model.content, model.node, allowServerFileLinks) {
                markdownImageUrl(model.content, model.node)?.takeIf {
                    allowServerFileLinks || it.startsWith("https://", true) || it.startsWith("http://", true)
                }
            }
            Box(
                modifier = Modifier.clickable(enabled = imageUrl != null) {
                    previewImageUrl = imageUrl
                },
            ) {
                MarkdownImage(model.content, model.node)
                if (imageUrl != null) {
                    Surface(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(6.dp),
                        shape = RoundedCornerShape(8.dp),
                        color = Color.Black.copy(alpha = 0.58f),
                        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.32f)),
                    ) {
                        IconButton(
                            onClick = { previewImageUrl = imageUrl },
                            modifier = Modifier.size(36.dp),
                        ) {
                            Icon(
                                Lucide.Maximize,
                                contentDescription = stringResource(R.string.chat_image),
                                modifier = Modifier.size(21.dp),
                                tint = Color.White,
                            )
                        }
                    }
                }
            }
        },
        table = horizontallyScrollableMarkdownTable,
    )
    val clickableImageTransformer = remember(allowServerFileLinks) {
        object : ImageTransformer by Coil2ImageTransformerImpl {
            @Composable
            override fun transform(link: String): ImageData? {
                if (!allowServerFileLinks && !link.startsWith("https://", true) && !link.startsWith("http://", true)) return null
                val image = Coil2ImageTransformerImpl.transform(link) ?: return null
                return image.copy(
                    modifier = image.modifier.clickable { previewImageUrl = link },
                )
            }
        }
    }

    CompositionLocalProvider(androidx.compose.ui.platform.LocalUriHandler provides uriHandler) {
        SelectionContainer {
            Markdown(
                content = normalizedMarkdown,
                colors = colors,
                typography = typography,
                flavour = ChatMarkdownFlavour,
                annotator = dev.minios.ocremote.ui.components.rememberInteractiveMarkdownLinks(
                    annotator, linkColor, allowServerFileLinks,
                ),
                components = components,
                imageTransformer = clickableImageTransformer,
                modifier = Modifier.fillMaxWidth().let { if (sessionMentionsEnabled) sessionMentionTouch.observe(it) else it },
            )
        }
    }

    previewImageUrl?.let { imageUrl ->
        ImagePreviewDialog(
            imageModel = imageUrl,
            contentDescription = null,
            onDismiss = { previewImageUrl = null },
            onSave = if (allowImageSaving) ({
                coroutineScope.launch {
                    downloadMarkdownImage(imageUrl)?.let { image ->
                        requestSaveImage(image.bytes, image.mime, image.filename)
                    }
                }
            }) else null,
        )
    }
}

private val MarkdownImageUrlRegex = Regex("""!\[[^]]*]\(\s*(?:<([^>]+)>|([^\s)]+))""")

private fun org.intellij.markdown.ast.ASTNode.findMarkdownDescendant(
    type: org.intellij.markdown.IElementType,
): org.intellij.markdown.ast.ASTNode? {
    if (this.type == type) return this
    return children.firstNotNullOfOrNull { it.findMarkdownDescendant(type) }
}

internal fun markdownImageUrl(
    content: String,
    node: org.intellij.markdown.ast.ASTNode,
): String? = node
    .findMarkdownDescendant(MarkdownElementTypes.LINK_DESTINATION)
    ?.getUnescapedTextInNode(content)
    ?.removeSurrounding("<", ">")
    ?.takeIf(String::isNotBlank)

internal fun markdownImageUrl(content: String, startOffset: Int, endOffset: Int): String? {
    val markdownImage = content.substring(
        startIndex = startOffset.coerceIn(0, content.length),
        endIndex = endOffset.coerceIn(startOffset.coerceIn(0, content.length), content.length),
    )
    val match = MarkdownImageUrlRegex.find(markdownImage) ?: return null
    return (match.groupValues[1].ifBlank { match.groupValues[2] }).takeIf(String::isNotBlank)
}

private val HtmlDocumentHintRegex = Regex("(?is)<!doctype\\s+html\\b|<\\s*html\\b")
private val HtmlTagRegex = Regex("(?is)<\\s*/?\\s*[a-z][^>]*>")
private val MarkdownFenceStartRegex = Regex("^ {0,3}(`{3,}|~{3,})")
private val TaskListMarkerRegex = Regex("^(\\s*[-+*]\\s+)\\[([ xX])]([ \\t]+)")
internal val ChatMarkdownFlavour = GFMFlavourDescriptor()

internal fun normalizeTaskListMarkers(markdown: String): String {
    var fenceMarker: Char? = null
    var minimumFenceLength = 0
    return markdown.split('\n').joinToString("\n") { line ->
        val marker = MarkdownFenceStartRegex.find(line)?.groupValues?.get(1)
        if (fenceMarker != null) {
            if (marker != null && marker.first() == fenceMarker && marker.length >= minimumFenceLength) {
                fenceMarker = null
                minimumFenceLength = 0
            }
            line
        } else if (marker != null) {
            fenceMarker = marker.first()
            minimumFenceLength = marker.length
            line
        } else {
            TaskListMarkerRegex.replace(line) { match ->
                val checkbox = if (match.groupValues[2].equals("x", ignoreCase = true)) "\u2611" else "\u2610"
                match.groupValues[1] + checkbox + match.groupValues[3]
            }
        }
    }
}
internal val ChatMarkdownAnnotator = DefaultMarkdownAnnotator { content, node ->
    markdownTokenReplacement(content, node)?.let { replacement ->
        append(replacement)
        true
    } ?: false
}

private val EmailAutolinkRegex = Regex("<[^<>\\s@]+@[^<>\\s@]+>")

internal fun markdownTokenReplacement(content: String, node: org.intellij.markdown.ast.ASTNode): String? {
    val raw = content.substring(node.startOffset, node.endOffset)
    return when {
        node.type == GFMTokenTypes.TILDE && node.parent?.type != GFMElementTypes.STRIKETHROUGH -> raw
        node.type == MarkdownTokenTypes.EMAIL_AUTOLINK -> raw
        node.type == MarkdownTokenTypes.LT && EmailAutolinkRegex.matchAt(content, node.startOffset) != null -> ""
        node.type == MarkdownTokenTypes.GT -> {
            val openingOffset = content.lastIndexOf('<', node.startOffset)
            val match = openingOffset.takeIf { it >= 0 }?.let { EmailAutolinkRegex.matchAt(content, it) }
            if (match?.range?.last == node.startOffset) "" else null
        }
        node.type == GFMTokenTypes.CHECK_BOX -> {
            if (raw.contains('x', ignoreCase = true)) "\u2611" else "\u2610"
        }
        else -> null
    }
}

private fun looksLikeHtmlPayload(text: String): Boolean {
    if (text.isBlank()) return false
    if (HtmlDocumentHintRegex.containsMatchIn(text)) return true
    return HtmlTagRegex.findAll(text).take(12).count() >= 6
}

private fun normalizeHtmlForEmbeddedPreview(html: String): String {
    if (html.isBlank()) return html
    val overrideCss = """
        html, body {
          margin: 0 !important;
          padding: 8px !important;
          min-height: auto !important;
          height: auto !important;
        }
        body {
          display: block !important;
          align-items: flex-start !important;
          justify-content: flex-start !important;
          overflow: auto !important;
        }
        .container {
          align-items: flex-start !important;
          justify-content: flex-start !important;
          height: auto !important;
          min-height: auto !important;
          width: 100% !important;
          margin: 0 !important;
        }
    """.trimIndent()

    val styleBlock = "<style>$overrideCss</style>"
    return if (html.contains("</head>", ignoreCase = true)) {
        html.replaceFirst(Regex("(?i)</head>"), "$styleBlock</head>")
    } else {
        "<head>$styleBlock</head>$html"
    }
}

private fun preserveRawHtmlPayload(markdown: String): String {
    if (markdown.isBlank()) return markdown
    if ("```" in markdown) return markdown

    val looksLikeHtmlDocument = HtmlDocumentHintRegex.containsMatchIn(markdown)
    val htmlTagCount = HtmlTagRegex.findAll(markdown).take(16).count()
    if (!looksLikeHtmlDocument && htmlTagCount < 8) return markdown

    return buildString(markdown.length + 16) {
        append("```text\n")
        append(markdown.trimEnd())
        append("\n```")
    }
}
