package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.ui.components.AppDropdownMenu
import dev.minios.ocremote.ui.components.AppDropdownMenuItem
import dev.minios.ocremote.ui.components.readableContentWidth
import dev.minios.ocremote.ui.components.chatPanelBackground
import dev.minios.ocremote.ui.components.AppDropdownMenu as DropdownMenu
import dev.minios.ocremote.ui.components.AppDropdownMenuItem as DropdownMenuItem

import com.composables.icons.lucide.*
import dev.minios.ocremote.ui.components.backIcon
import dev.minios.ocremote.ui.components.forwardIcon
import dev.minios.ocremote.ui.components.mirrorForRtl
import dev.minios.ocremote.ui.screens.server.hideInAppScreenshots
import dev.minios.ocremote.ui.components.undoIcon

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDecay
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.exponentialDecay
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable

import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale

import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.TextToolbarStatus
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.text
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.drawscope.Stroke
import dev.minios.ocremote.service.SessionNotificationCoordinator
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.BackHandler
import androidx.activity.result.contract.ActivityResultContracts
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import coil.compose.AsyncImage
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.m3.markdownColor
import com.mikepenz.markdown.m3.markdownTypography
import com.mikepenz.markdown.compose.components.markdownComponents
import com.mikepenz.markdown.compose.elements.MarkdownImage
import com.mikepenz.markdown.coil2.Coil2ImageTransformerImpl
import com.mikepenz.markdown.model.DefaultMarkdownAnnotator
import com.mikepenz.markdown.model.ImageData
import com.mikepenz.markdown.model.ImageTransformer
import com.mikepenz.markdown.utils.getUnescapedTextInNode
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.flavours.gfm.GFMTokenTypes
import org.intellij.markdown.MarkdownTokenTypes
import dev.minios.ocremote.domain.model.*
import dev.minios.ocremote.data.api.AgentInfo
import dev.minios.ocremote.data.api.CommandInfo
import dev.minios.ocremote.data.api.PromptPart
import dev.minios.ocremote.data.api.ProviderInfo
import dev.minios.ocremote.data.api.ProviderModel
import dev.minios.ocremote.MainActivity
import dev.minios.ocremote.ui.theme.CodeTypography
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonArray
import java.util.Locale
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlin.math.roundToInt
import kotlin.math.abs

import android.Manifest
import android.net.Uri
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.provider.OpenableColumns
import android.os.Build
import android.util.Base64
import dev.minios.ocremote.logging.AppLogger as Log
import android.view.MotionEvent
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import dev.minios.ocremote.data.repository.ChatViewSnapshot
import kotlinx.coroutines.flow.collectLatest
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.haze
import dev.minios.ocremote.BuildConfig
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.minios.ocremote.R
import dev.minios.ocremote.ui.components.ProviderIcon
import dev.minios.ocremote.ui.components.AppCardShape
import dev.minios.ocremote.ui.components.AppDialog
import dev.minios.ocremote.ui.components.AppHaptics
import dev.minios.ocremote.ui.components.AppHapticConfig
import dev.minios.ocremote.ui.components.AppLoadingEdge
import dev.minios.ocremote.ui.components.AppPickerItemShape
import dev.minios.ocremote.ui.components.AppPrimaryButton
import dev.minios.ocremote.ui.components.AppSecondaryButton
import dev.minios.ocremote.ui.components.ServerConnectionBanner
import dev.minios.ocremote.ui.components.appAmoledBorder
import dev.minios.ocremote.ui.components.appSelectedItemColor
import dev.minios.ocremote.ui.components.appPopupBorder
import dev.minios.ocremote.ui.components.appPopupContainerColor
import dev.minios.ocremote.ui.components.isAmoledTheme


/**
 * Chat Screen - conversation view with native markdown rendering.
 * Shows messages with streaming text rendered via mikepenz markdown renderer.
 */

// ============ Chat Settings via CompositionLocal ============

/** Chat font size setting: "small", "medium", "large". */
val LocalChatFontSize = compositionLocalOf { "medium" }

/** Whether code blocks use word wrap instead of horizontal scroll. */
val LocalCodeWordWrap = compositionLocalOf { false }

/** Whether compact message spacing is enabled. */
val LocalCompactMessages = compositionLocalOf { false }

/** Whether tool cards are collapsed by default. */
val LocalCollapseTools = compositionLocalOf { false }

/** When enabled, tool cards render only lightweight headers without expandable output. */
val LocalHideToolDetails = compositionLocalOf { false }

val LocalExpandReasoning = compositionLocalOf { false }

val LocalShowTurnDividers = compositionLocalOf { true }

/** Whether haptic feedback is enabled. */
val LocalHapticFeedbackEnabled = compositionLocalOf { AppHapticConfig() }

/** Image save request callback available to image preview composables. */
val LocalImageSaveRequest = compositionLocalOf<(ByteArray, String, String?) -> Unit> { { _, _, _ -> } }
private val LocalMediaImageLoader = compositionLocalOf<suspend (String) -> String?> { { null } }
private val LocalMediaSaveRequest = compositionLocalOf<(Part.File) -> Unit> { { } }
private val LocalMediaConnected = compositionLocalOf { false }

@Composable
private fun toolOutputContainerColor(isAmoled: Boolean): Color {
    return when {
        isAmoled -> Color.Black
        isSystemInDarkTheme() -> MaterialTheme.colorScheme.secondaryContainer
        else -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.82f)
    }
}

@Composable
private fun Modifier.expandableToolHeader(
    expanded: Boolean,
    onClick: () -> Unit,
): Modifier {
    val state = stringResource(if (expanded) R.string.chat_collapse else R.string.chat_expand)
    return semantics { stateDescription = state }
        .clickable(role = Role.Button, onClick = onClick)
}

/**
 * Perform a light haptic tick if haptic feedback is enabled.
 * Call from composable context or from a click lambda that has access to a View.
 */
private fun performHaptic(view: android.view.View, config: AppHapticConfig) {
    AppHaptics.perform(view, config)
}

/**
 * Agent color matching the TUI's opencode theme.
 * Color cycle: secondary, accent, success, warning, primary, error, info
 * (same order as TUI's local.tsx color array).
 */
private val agentColorCycle = listOf(
    Color(0xFF5C9CF5), // secondary — build (blue)
    Color(0xFF9D7CD8), // accent — plan (purple)
    Color(0xFF7FD88F), // success (green)
    Color(0xFFF5A742), // warning (orange)
    Color(0xFFFAB283), // primary (peach)
    Color(0xFFE06C75), // error (red)
    Color(0xFF56B6C2)  // info (cyan)
)

private fun agentColor(agentName: String, agents: List<AgentInfo> = emptyList()): Color {
    val index = agents.indexOfFirst { it.name == agentName }
    return if (index >= 0) {
        agentColorCycle[index % agentColorCycle.size]
    } else {
        agentColorCycle[0]
    }
}

/**
 * Conditionally applies horizontalScroll for code blocks.
 * When word wrap is enabled, no horizontal scroll is applied.
 */
@Composable
private fun Modifier.codeHorizontalScroll(): Modifier {
    return if (!LocalCodeWordWrap.current) {
        this.horizontalScroll(rememberScrollState())
    } else {
        this
    }
}

/**
 * Slash command definition for the suggestion popup.
 * @param name Command name without the "/" prefix
 * @param description Human-readable description
 * @param type "server" commands are sent via API, "client" commands trigger local actions
 */
internal data class SlashCommand(
    val name: String,
    val description: String?,
    val type: String, // "server" or "client"
    val arguments: Boolean = false,
)

private enum class ChatInputMode {
    NORMAL,
    SHELL
}

/** Client-side slash commands that mirror the original opencode TUI. */
@Composable
private fun clientCommands(sideQuestions: Boolean): List<SlashCommand> {
    return listOf(
        SlashCommand("new", stringResource(R.string.cmd_new), "client"),
        SlashCommand("compact", stringResource(R.string.cmd_compact), "client"),
        SlashCommand("fork", stringResource(R.string.cmd_fork), "client"),
        SlashCommand("undo", stringResource(R.string.cmd_undo), "client"),
        SlashCommand("redo", stringResource(R.string.cmd_redo), "client"),
        SlashCommand("rename", stringResource(R.string.cmd_rename), "client"),
        SlashCommand("shell", stringResource(R.string.cmd_shell_mode), "client"),
    ) + if (sideQuestions) listOf(SlashCommand("btw", stringResource(R.string.side_question_command), "client", arguments = true)) else emptyList()
}

/** Shared indeterminate light crest used across the application. */
@Composable
private fun PulsingDotsIndicator(
    modifier: Modifier = Modifier,
    dotSize: Dp = 10.dp,
    dotSpacing: Dp = 8.dp,
    color: Color = MaterialTheme.colorScheme.primary
) {
    dev.minios.ocremote.ui.components.ActivityIndicator(modifier,
        width = dotSize * 3 + dotSpacing * 2, height = dotSize * 1.6f, color = color)
}

/** Breathing circle loading indicator — single circle that pulses smoothly. */
@Composable
private fun BreathingCircleIndicator(
    modifier: Modifier = Modifier,
    size: Dp = 20.dp,
    color: Color = MaterialTheme.colorScheme.primary
) {
    dev.minios.ocremote.ui.components.ActivityIndicator(modifier, width = size, height = size, color = color)
}

/** Format a token count to a human-readable string (e.g., 1.2k, 45.3k, 1.2M). */
private fun formatTokenCount(count: Int): String {
    return when {
        count >= 1_000_000 -> String.format("%.1fM", count / 1_000_000.0)
        count >= 1_000 -> String.format("%.1fk", count / 1_000.0)
        else -> count.toString()
    }
}

private fun formatAssistantErrorMessage(error: Message.Assistant.ErrorInfo?): String? {
    if (error == null) return null
    val raw = error.message.ifBlank { error.name }
    return raw.ifBlank { null }
}

private enum class HtmlErrorViewMode {
    Page,
    Code,
}

@Composable
private fun ErrorPayloadContent(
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
 * VisualTransformation that highlights confirmed @file mentions as colored pills.
 * Only paths present in [confirmedFilePaths] are highlighted; unconfirmed @queries
 * remain unstyled so the user can see they haven't been selected yet.
 */
private class FileMentionVisualTransformation(
    private val confirmedFilePaths: Set<String>,
    private val highlightColor: Color,
    private val bgColor: Color
) : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        if (confirmedFilePaths.isEmpty()) {
            return TransformedText(text, OffsetMapping.Identity)
        }
        val raw = text.text
        val annotated = buildAnnotatedString {
            append(raw)
            // For each confirmed path, find all occurrences of @path in the text
            for (path in confirmedFilePaths) {
                val needle = "@$path"
                var searchFrom = 0
                while (true) {
                    val idx = raw.indexOf(needle, searchFrom)
                    if (idx == -1) break
                    // Ensure the match is not part of a longer token:
                    // next char after needle should be whitespace, end-of-string, or another @
                    val endIdx = idx + needle.length
                    if (endIdx < raw.length) {
                        val next = raw[endIdx]
                        if (!next.isWhitespace() && next != '@') {
                            searchFrom = endIdx
                            continue
                        }
                    }
                    addStyle(
                        SpanStyle(
                            color = highlightColor,
                            background = bgColor,
                            fontWeight = FontWeight.SemiBold
                        ),
                        start = idx,
                        end = endIdx
                    )
                    searchFrom = endIdx
                }
            }
        }
        return TransformedText(annotated, OffsetMapping.Identity)
    }
}

/**
 * Splits raw input text into a list of [PromptPart] objects.
 * Text around confirmed @file mentions becomes type="text" parts,
 * and each @file mention becomes a type="file" part with a file:// URL.
 */
private fun buildPromptParts(
    text: String,
    confirmedPaths: Set<String>,
    sessionDirectory: String?
): List<PromptPart> {
    if (confirmedPaths.isEmpty()) {
        val trimmed = text.trim()
        return if (trimmed.isEmpty()) emptyList()
        else listOf(PromptPart(type = "text", text = trimmed))
    }

    // Find all confirmed @path mentions with their positions
    data class Mention(val start: Int, val end: Int, val path: String)
    val mentions = mutableListOf<Mention>()

    for (path in confirmedPaths) {
        val needle = "@$path"
        var searchFrom = 0
        while (true) {
            val idx = text.indexOf(needle, searchFrom)
            if (idx == -1) break
            val endIdx = idx + needle.length
            // Boundary check: next char must be whitespace, end-of-string, or @
            if (endIdx < text.length) {
                val next = text[endIdx]
                if (!next.isWhitespace() && next != '@') {
                    searchFrom = endIdx
                    continue
                }
            }
            mentions.add(Mention(idx, endIdx, path))
            searchFrom = endIdx
        }
    }

    if (mentions.isEmpty()) {
        val trimmed = text.trim()
        return if (trimmed.isEmpty()) emptyList()
        else listOf(PromptPart(type = "text", text = trimmed))
    }

    // Sort by position
    mentions.sortBy { it.start }

    val parts = mutableListOf<PromptPart>()
    var cursor = 0

    for (mention in mentions) {
        // Add text before this mention
        if (mention.start > cursor) {
            val segment = text.substring(cursor, mention.start).trim()
            if (segment.isNotEmpty()) {
                parts.add(PromptPart(type = "text", text = segment))
            }
        }
        // Add file part
        val isDir = mention.path.endsWith("/")
        val absPath = if (sessionDirectory != null) "$sessionDirectory/${mention.path}" else mention.path
        val displayName = mention.path.trimEnd('/').substringAfterLast('/')
        parts.add(
            PromptPart(
                type = "file",
                path = mention.path,
                mime = if (isDir) "application/x-directory" else "text/plain",
                url = "file:///$absPath",
                filename = displayName
            )
        )
        cursor = mention.end
    }

    // Trailing text
    if (cursor < text.length) {
        val segment = text.substring(cursor).trim()
        if (segment.isNotEmpty()) {
            parts.add(PromptPart(type = "text", text = segment))
        }
    }

    return parts
}

/** An image attachment ready to send. */
private data class ImageAttachment(
    val uri: Uri,
    val mime: String,
    val filename: String,
    val dataUrl: String, // "data:<mime>;base64,..."
    val sizeBytes: Int = 0,
) {
    val isImage: Boolean get() = mime.startsWith("image/")
}

internal enum class LocalAttachmentValidation { ACCEPTED, UNSUPPORTED, TOO_LARGE }

private const val MAX_DOCUMENT_ATTACHMENT_BYTES = 10 * 1024 * 1024
private const val MAX_TEXT_ATTACHMENT_BYTES = 2 * 1024 * 1024
private val TEXT_FILE_EXTENSIONS = setOf(
    "txt", "md", "markdown", "json", "jsonl", "xml", "yaml", "yml", "toml", "csv", "tsv",
    "kt", "kts", "java", "js", "jsx", "ts", "tsx", "py", "rb", "go", "rs", "c", "h", "cpp", "hpp",
    "cs", "swift", "sh", "bash", "zsh", "fish", "sql", "html", "css", "scss", "gradle", "properties",
    "ini", "conf", "config", "log", "env", "gitignore",
)

internal fun validateLocalAttachment(mime: String, filename: String, sizeBytes: Long): LocalAttachmentValidation {
    val extension = filename.substringAfterLast('.', "").lowercase()
    val isText = mime.startsWith("text/") || extension in TEXT_FILE_EXTENSIONS || mime in setOf(
        "application/json", "application/xml", "application/javascript", "application/x-yaml", "application/yaml",
    )
    val supported = mime.startsWith("image/") || mime == "application/pdf" || isText
    if (!supported) return LocalAttachmentValidation.UNSUPPORTED
    val limit = if (isText) MAX_TEXT_ATTACHMENT_BYTES else MAX_DOCUMENT_ATTACHMENT_BYTES
    return if (sizeBytes > limit) LocalAttachmentValidation.TOO_LARGE else LocalAttachmentValidation.ACCEPTED
}

private fun attachmentMetadata(contentResolver: android.content.ContentResolver, uri: Uri): Pair<String, Long?> {
    var name: String? = null
    var size: Long? = null
    contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) {
            val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (nameIndex >= 0) name = cursor.getString(nameIndex)
            if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) size = cursor.getLong(sizeIndex)
        }
    }
    return (name ?: uri.lastPathSegment?.substringAfterLast('/') ?: "attachment") to size
}

private fun readBytesLimited(input: java.io.InputStream, limit: Int): ByteArray? {
    val output = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        if (output.size() + count > limit) return null
        output.write(buffer, 0, count)
    }
    return output.toByteArray()
}

private data class ImageSaveRequest(
    val bytes: ByteArray,
    val mime: String,
    val filename: String,
)

private data class DownloadedMarkdownImage(
    val bytes: ByteArray,
    val mime: String,
    val filename: String,
)

private fun decodeDataUrlBytes(dataUrl: String): ByteArray? {
    val encoded = dataUrl.substringAfter(',', missingDelimiterValue = "")
    if (encoded.isBlank()) return null
    return try {
        Base64.decode(encoded, Base64.DEFAULT)
    } catch (_: Exception) {
        null
    }
}

internal fun resolveCachedMessageImage(url: String, appCacheDirectory: java.io.File): java.io.File? {
    if (!url.startsWith("file:", ignoreCase = true)) return null
    return try {
        val imageCacheDirectory = java.io.File(appCacheDirectory, "message-images").canonicalFile
        java.io.File(java.net.URI(url)).canonicalFile.takeIf {
            it.parentFile == imageCacheDirectory && it.isFile
        }
    } catch (_: Exception) {
        null
    }
}

private fun decodePartFileBytes(file: Part.File, appCacheDirectory: java.io.File): ByteArray? {
    val url = file.url ?: return null
    if (url.startsWith("file:", ignoreCase = true)) {
        return try {
            resolveCachedMessageImage(url, appCacheDirectory)?.readBytes()
        } catch (_: Exception) {
            null
        }
    }
    val encoded = if (url.contains(',')) url.substringAfter(',') else url
    if (encoded.isBlank()) return null
    return try {
        Base64.decode(encoded, Base64.DEFAULT)
    } catch (_: Exception) {
        null
    }
}

private fun partFileImageModel(file: Part.File, appCacheDirectory: java.io.File): Any? {
    val url = file.url ?: return null
    if (url.startsWith("media:")) return null
    if (url.startsWith("file:", ignoreCase = true)) {
        return resolveCachedMessageImage(url, appCacheDirectory)
    }
    return decodePartFileBytes(file, appCacheDirectory)
}

private fun extensionForMime(mime: String): String {
    return when (mime.lowercase()) {
        "image/jpeg", "image/jpg" -> "jpg"
        "image/png" -> "png"
        "image/webp" -> "webp"
        "image/gif" -> "gif"
        else -> "img"
    }
}

private suspend fun downloadMarkdownImage(url: String): DownloadedMarkdownImage? = withContext(Dispatchers.IO) {
    if (url.startsWith("data:", ignoreCase = true)) {
        val mime = url.substringAfter("data:").substringBefore(';').takeIf { it.startsWith("image/") }
            ?: "image/png"
        val bytes = decodeDataUrlBytes(url) ?: return@withContext null
        return@withContext DownloadedMarkdownImage(bytes, mime, "image.${extensionForMime(mime)}")
    }

    val connection = try {
        dev.minios.ocremote.distribution.DistributionPolicy.requireTransport(url)
        (java.net.URL(url).openConnection() as? java.net.HttpURLConnection)?.apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            setRequestProperty("Accept", "image/*")
        }
    } catch (e: Exception) {
        Log.e("MarkdownImage", "Failed to open image URL", e)
        null
    } ?: return@withContext null

    try {
        val bytes = connection.inputStream.use {
            readBytesLimited(it, MAX_DOCUMENT_ATTACHMENT_BYTES)
        } ?: return@withContext null
        val mime = connection.contentType
            ?.substringBefore(';')
            ?.takeIf { it.startsWith("image/") }
            ?: java.net.URLConnection.guessContentTypeFromName(url)
            ?: "image/png"
        val pathFilename = runCatching { java.net.URL(url).path.substringAfterLast('/') }.getOrNull()
            ?.takeIf(String::isNotBlank)
        val filename = pathFilename ?: "image.${extensionForMime(mime)}"
        DownloadedMarkdownImage(bytes, mime, filename)
    } catch (e: Exception) {
        Log.e("MarkdownImage", "Failed to download image", e)
        null
    } finally {
        connection.disconnect()
    }
}

private fun imageThumbnailModel(attachment: ImageAttachment): Any {
    if (attachment.uri.scheme.equals("data", ignoreCase = true)) {
        val encoded = attachment.dataUrl.substringAfter(',', missingDelimiterValue = "")
        if (encoded.isNotBlank()) {
            return try {
                Base64.decode(encoded, Base64.DEFAULT)
            } catch (_: Exception) {
                attachment.dataUrl
            }
        }
    }
    return attachment.uri
}

private data class PreparedAttachment(
    val attachment: ImageAttachment,
    val comparison: AttachmentComparison? = null
)

private data class AttachmentComparison(
    val originalBytes: Int,
    val optimizedBytes: Int,
    val originalEstimatedTokens: Int,
    val optimizedEstimatedTokens: Int
)

private fun estimateVisionTokens(width: Int, height: Int): Int {
    if (width <= 0 || height <= 0) return 0
    return ((width.toLong() * height.toLong()) / 750.0).toInt()
}

private fun formatFileSize(bytes: Int): String {
    val value = bytes.toDouble()
    return when {
        value >= 1024.0 * 1024.0 -> String.format("%.2f MB", value / (1024.0 * 1024.0))
        value >= 1024.0 -> String.format("%.1f KB", value / 1024.0)
        else -> "$bytes B"
    }
}

private suspend fun buildAttachmentFromUri(
    contentResolver: android.content.ContentResolver,
    uri: Uri,
    compressImages: Boolean,
    maxLongSidePx: Int = 1440,
    webpQuality: Int = 60,
    pastedImage: Boolean = false,
    declaredImageMime: String? = null,
    cameraCapture: Boolean = false,
): PreparedAttachment? = withContext(Dispatchers.IO) {
    var mimeType = contentResolver.getType(uri) ?: declaredImageMime ?: "application/octet-stream"
    if (pastedImage && mimeType in setOf("application/octet-stream", "image/*")) {
        mimeType = declaredImageMime ?: return@withContext null
    }
    if (pastedImage && !mimeType.startsWith("image/")) return@withContext null
    val (originalFilename, declaredSize) = if (pastedImage) {
        // Some keyboard clipboard providers expose a stream but not OpenableColumns.
        runCatching { attachmentMetadata(contentResolver, uri) }
            .getOrElse { "image.${mimeType.substringAfter('/')}" to null }
    } else {
        attachmentMetadata(contentResolver, uri)
    }
    val extension = originalFilename.substringAfterLast('.', "").lowercase()
    if (mimeType == "application/octet-stream" && extension in TEXT_FILE_EXTENSIONS) mimeType = "text/plain"
    if (validateLocalAttachment(mimeType, originalFilename, declaredSize ?: 0) != LocalAttachmentValidation.ACCEPTED) {
        return@withContext null
    }
    val isText = mimeType.startsWith("text/") || extension in TEXT_FILE_EXTENSIONS || mimeType in setOf(
        "application/json", "application/xml", "application/javascript", "application/x-yaml", "application/yaml",
    )
    val byteLimit = if (isText) MAX_TEXT_ATTACHMENT_BYTES else MAX_DOCUMENT_ATTACHMENT_BYTES
    val bytes = contentResolver.openInputStream(uri)?.use { readBytesLimited(it, byteLimit) } ?: return@withContext null
    if (pastedImage && bytes.isEmpty()) return@withContext null
    val captureBounds = if (cameraCapture) {
        BitmapFactory.Options().apply {
            inJustDecodeBounds = true
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, this)
            if (outWidth <= 0 || outHeight <= 0) return@withContext null
            mimeType = outMimeType?.takeIf { it.startsWith("image/") } ?: return@withContext null
        }
    } else null
    val filename = if (cameraCapture && mimeType != "image/jpeg") {
        originalFilename.substringBeforeLast('.') + "." + extensionForMime(mimeType)
    } else originalFilename

    val shouldOptimize = compressImages && (mimeType == "image/png" || mimeType == "image/jpeg")
    if (!shouldOptimize) {
        val base64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
        return@withContext PreparedAttachment(
            attachment = ImageAttachment(
                uri = uri,
                mime = mimeType,
                filename = filename,
                dataUrl = "data:$mimeType;base64,$base64",
                sizeBytes = bytes.size,
            )
        )
    }

    val decodeOptions = captureBounds?.let { bounds ->
        BitmapFactory.Options().apply {
            // For optimized camera attachments, avoid allocating the original full-resolution bitmap.
            val longSide = maxOf(bounds.outWidth, bounds.outHeight)
            inSampleSize = 1
            if (maxLongSidePx > 0) {
                while (longSide / inSampleSize / 2 >= maxLongSidePx) inSampleSize *= 2
            }
        }
    }
    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOptions)
    if (bitmap == null) {
        if (cameraCapture) return@withContext null
        val base64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
        return@withContext PreparedAttachment(
            attachment = ImageAttachment(
                uri = uri,
                mime = mimeType,
                filename = filename,
                dataUrl = "data:$mimeType;base64,$base64",
                sizeBytes = bytes.size,
            )
        )
    }

    val srcWidth = captureBounds?.outWidth ?: bitmap.width
    val srcHeight = captureBounds?.outHeight ?: bitmap.height
    val longSide = maxOf(srcWidth, srcHeight)
    val resizeEnabled = maxLongSidePx > 0
    val scale = if (resizeEnabled && longSide > maxLongSidePx) {
        maxLongSidePx.toFloat() / longSide.toFloat()
    } else {
        1f
    }
    val outWidth = (srcWidth * scale).toInt().coerceAtLeast(1)
    val outHeight = (srcHeight * scale).toInt().coerceAtLeast(1)
    val resizedBitmap = if (scale < 1f) Bitmap.createScaledBitmap(bitmap, outWidth, outHeight, true) else bitmap
    val outputBitmap = if (cameraCapture && mimeType == "image/jpeg") {
        orientChatCameraBitmap(resizedBitmap, bytes)
    } else resizedBitmap

    val output = java.io.ByteArrayOutputStream()
    @Suppress("DEPRECATION")
    val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Bitmap.CompressFormat.WEBP_LOSSY
    } else {
        Bitmap.CompressFormat.WEBP
    }
    val compressed = outputBitmap.compress(format, webpQuality.coerceIn(1, 100), output)
    if (outputBitmap !== resizedBitmap) {
        outputBitmap.recycle()
    }
    if (resizedBitmap !== bitmap) {
        resizedBitmap.recycle()
    }
    bitmap.recycle()

    if (!compressed) {
        val base64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
        return@withContext PreparedAttachment(
            attachment = ImageAttachment(
                uri = uri,
                mime = mimeType,
                filename = filename,
                dataUrl = "data:$mimeType;base64,$base64",
                sizeBytes = bytes.size,
            )
        )
    }

    val webpBytes = output.toByteArray()
    if (scale >= 0.999f && webpBytes.size >= bytes.size) {
        val base64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
        return@withContext PreparedAttachment(
            attachment = ImageAttachment(
                uri = uri,
                mime = mimeType,
                filename = filename,
                dataUrl = "data:$mimeType;base64,$base64",
                sizeBytes = bytes.size,
            )
        )
    }
    val base64 = Base64.encodeToString(webpBytes, Base64.NO_WRAP)
    val optimizedFilename = filename.substringBeforeLast('.', filename) + ".webp"
    return@withContext PreparedAttachment(
        attachment = ImageAttachment(
            uri = uri,
            mime = "image/webp",
            filename = optimizedFilename,
            dataUrl = "data:image/webp;base64,$base64",
            sizeBytes = webpBytes.size,
        ),
        comparison = AttachmentComparison(
            originalBytes = bytes.size,
            optimizedBytes = webpBytes.size,
            originalEstimatedTokens = estimateVisionTokens(srcWidth, srcHeight),
            optimizedEstimatedTokens = estimateVisionTokens(outWidth, outHeight)
        )
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun ChatScreen(
    tabsOverlayVisible: Boolean = false,
    desktopTabsVisible: Boolean = false,
    onTerminalFocusChange: (Boolean) -> Unit = {},
    requestedTabAction: dev.minios.ocremote.ui.navigation.SessionTabAction? = null,
    onTabActionHandled: () -> Unit = {},
    onOpenAppSettings: () -> Unit = {},
    onOpenServers: () -> Unit = {},
    onOpenAbout: () -> Unit = {},
    onAddServer: () -> Unit = {},
    openTabCount: Int = 0,
    onOpenTabs: () -> Unit = {},
    onNavigateBack: () -> Unit,
    onNavigateToSession: (sessionId: String) -> Unit = {},
    onOpenFork: (sessionId: String) -> Boolean = { false },
    onNavigateToChildSession: (sessionId: String) -> Unit = {},
    onOpenInWebView: (baseUrl: String, path: String) -> Unit = { _, _ -> },
    onOpenWorkspace: (directory: String, workspaceId: String?) -> Unit = { _, _ -> },
    onOpenServerFile: (directory: String, href: String, workspaceId: String?) -> Unit = { _, _, _ -> },
    onManageModels: () -> Unit = {},
    onVoiceControl: (dev.minios.ocremote.ui.screens.server.VoiceSessionLaunch) -> Unit = {},
    voiceAssistantAvailable: Boolean = false,
    initialSharedAttachments: List<Uri> = emptyList(),
    onSharedAttachmentsConsumed: () -> Unit = {},
    startInTerminalMode: Boolean = false,
    isServerConnected: Boolean = true,
    isServerConnecting: Boolean = false,
    onConnectServer: () -> Unit = {},
    viewModel: ChatViewModel = hiltViewModel()
) {
    val uiState by viewModel.uiState.collectAsState()
    val backgroundCommands by viewModel.backgroundCommands.state.collectAsState()
    val menuCapabilities by viewModel.sessionMenu.state.collectAsState()
    val additionalApiFeatures by viewModel.additionalApiFeatures.collectAsState()
    val historyLoaded by viewModel.historyLoaded.collectAsState()
    val draftText by viewModel.draftText.collectAsState()
    val draftAttachmentUris by viewModel.draftAttachmentUris.collectAsState()
    var inputText by remember { mutableStateOf(TextFieldValue("")) }
    var composerDraftRevision by remember { mutableIntStateOf(0) }
    // Sync inputText once from draft on first composition
    var draftTextInitialized by remember { mutableStateOf(false) }
    if (!draftTextInitialized && draftText.isNotEmpty()) {
        inputText = TextFieldValue(draftText, TextRange(draftText.length))
        draftTextInitialized = true
    } else if (!draftTextInitialized) {
        draftTextInitialized = true
    }
    // Listen for revert events that should restore text to the input field
    LaunchedEffect(Unit) {
        viewModel.revertedDraftEvent.collect { payload ->
            inputText = TextFieldValue(payload.text, TextRange(payload.text.length))
        }
    }
    val listState = rememberLazyListState()
    var showModelPicker by remember { mutableStateOf(false) }
    var showRenameDialog by remember { mutableStateOf(false) }
    var showGuiPrototype by remember(viewModel.workspaceKey) { mutableStateOf(false) }
    var showMenu by remember { mutableStateOf(false) }
    var showSessionCapabilities by remember(viewModel.workspaceKey) { mutableStateOf(false) }
    var showAttachmentOptions by remember { mutableStateOf(false) }
    var showSubagentContextDetails by remember { mutableStateOf(false) }
    var showBackgroundAgents by remember(viewModel.serverId, viewModel.sessionId) { mutableStateOf(false) }
    var isTerminalMode by rememberSaveable { mutableStateOf(startInTerminalMode || viewModel.restoredView?.terminal == true) }
    var terminalDocked by rememberSaveable { mutableStateOf(viewModel.restoredView?.terminalDocked ?: false) }
    var terminalPaneFraction by rememberSaveable { mutableFloatStateOf((viewModel.restoredView?.terminalPaneFraction ?: 0.45f).coerceIn(0.25f, 0.65f)) }
    var terminalInputFocused by remember { mutableStateOf(false) }
    val hardwareKeyboard = LocalConfiguration.current.keyboard == android.content.res.Configuration.KEYBOARD_QWERTY &&
        LocalConfiguration.current.hardKeyboardHidden != android.content.res.Configuration.HARDKEYBOARDHIDDEN_YES
    val desktopTerminalControls = desktopTabsVisible || hardwareKeyboard
    val showDockedTerminal = desktopTabsVisible && terminalDocked && !isTerminalMode
    var terminalExtraKeysOverride by rememberSaveable { mutableStateOf(viewModel.restoredView?.terminalExtraKeys) }
    val desktopExtraKeys = terminalExtraKeysOverride ?: !hardwareKeyboard
    var desktopTerminalPicker by remember { mutableStateOf(false) }
    val terminalViewports = remember { mutableMapOf<String, TerminalViewportState>() }
    var workspaceWidthPx by remember { mutableIntStateOf(1) }
    val terminalFocusCallback by rememberUpdatedState(onTerminalFocusChange)
    LaunchedEffect(terminalInputFocused) { terminalFocusCallback(terminalInputFocused) }
    DisposableEffect(Unit) {
        onDispose { terminalFocusCallback(false) }
    }
    var terminalCtrlLatched by rememberSaveable { mutableStateOf(false) }
    var terminalAltLatched by rememberSaveable { mutableStateOf(false) }
    var terminalVirtualCtrlDown by remember { mutableStateOf(false) }
    var terminalVirtualFnDown by remember { mutableStateOf(false) }
    LaunchedEffect(hardwareKeyboard) {
        if (hardwareKeyboard) {
            terminalCtrlLatched = false
            terminalAltLatched = false
            terminalVirtualCtrlDown = false
            terminalVirtualFnDown = false
        }
    }
    var showTerminalPanelHintOverlay by remember { mutableStateOf(false) }
    val terminalFocusRequester = remember { FocusRequester() }
    val snackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()
    val context = LocalContext.current
    val backgroundCommandStrings = BackgroundCommandsStrings(
        title = stringResource(R.string.background_commands_title),
        runningCount = { count -> context.getString(R.string.chat_background_commands_compact, count) },
        running = stringResource(R.string.jobs_ux_running),
        completed = stringResource(R.string.background_commands_completed),
        succeeded = stringResource(R.string.background_commands_succeeded),
        failed = stringResource(R.string.background_commands_failed),
        cancelled = stringResource(R.string.background_commands_cancelled),
        unknown = stringResource(R.string.background_commands_unknown),
        unavailable = stringResource(R.string.background_commands_unavailable),
        refreshFailed = stringResource(R.string.background_commands_refresh_failed),
        outputUnavailable = stringResource(R.string.background_commands_output_unavailable),
        outputPosition = { cursor, size ->
            context.getString(R.string.background_commands_output_position, cursor, size)
        },
        empty = stringResource(R.string.background_commands_empty),
        refresh = stringResource(R.string.background_commands_refresh),
        back = stringResource(R.string.back),
        close = stringResource(R.string.close),
        previous = stringResource(R.string.workspace_previous_page),
        next = stringResource(R.string.workspace_next_page),
        scopeDescription = stringResource(R.string.background_commands_scope),
    )
    BackgroundCommandsDialog(backgroundCommands, backgroundCommandStrings, viewModel.backgroundCommands)
    if (showBackgroundAgents) BackgroundAgentsDialog(
        jobs = uiState.activeBackgroundSubagents,
        onDismiss = { showBackgroundAgents = false },
        onOpenSession = { childId ->
            // A click queued before a status/scope refresh cannot open a retired row.
            if (uiState.activeBackgroundSubagents.any { it.childSessionId == childId }) {
                showBackgroundAgents = false
                onNavigateToChildSession(childId)
            }
        },
    )
    val currentOpenInWebView by rememberUpdatedState(onOpenInWebView)
    val webOpening = remember(viewModel, coroutineScope, context) {
        dev.minios.ocremote.ui.navigation.SessionWebOpeningController(
            scope = coroutineScope,
            currentTarget = viewModel::currentSessionWebOpeningTarget,
            readPreference = viewModel::readWebOpeningPreference,
            savePreference = viewModel::saveWebOpeningPreference,
            openInApp = { currentOpenInWebView(it.baseUrl, it.path) },
            openExternal = { context.startActivity(dev.minios.ocremote.ui.navigation.sessionWebBrowserIntent(it)) },
            onFailure = { coroutineScope.launch { snackbarHostState.showSnackbar(context.getString(R.string.web_opening_failed)) } },
        )
    }
    val webOpeningState by webOpening.state.collectAsState()
    if (webOpeningState.choosing) dev.minios.ocremote.ui.components.WebOpeningChoiceDialog(
        onChoose = webOpening::choose,
        onDismiss = webOpening::dismiss,
        busy = webOpeningState.busy,
        failed = webOpeningState.failed,
    )
    val externalUriHandler = androidx.compose.ui.platform.LocalUriHandler.current
    val currentOpenServerFile by rememberUpdatedState(onOpenServerFile)
    val serverFileUriHandler = remember(externalUriHandler, viewModel) {
        object : androidx.compose.ui.platform.UriHandler {
            override fun openUri(uri: String) {
                dev.minios.ocremote.ui.components.openMarkdownLink(
                    uri,
                    openWorkspace = { file ->
                        coroutineScope.launch {
                            val location = viewModel.resolvedSessionContext()
                            if (location != null) currentOpenServerFile(location.first, file, location.second)
                            else snackbarHostState.showSnackbar(context.getString(R.string.workspace_context_unavailable))
                        }
                    },
                    openExternal = externalUriHandler::openUri,
                )
            }
        }
    }
    val isAmoled = isAmoledTheme()
    val keyboardController = LocalSoftwareKeyboardController.current
    val chatHaze = remember { HazeState() }
    val acrylicModifier = chatPanelBackground(chatHaze)
    ChatAcrylicSystemBars(enabled = (!isTerminalMode || desktopTabsVisible) && !tabsOverlayVisible, background = MaterialTheme.colorScheme.surface)
    val clipboardManager = androidx.compose.ui.platform.LocalClipboardManager.current
    val view = LocalView.current
    val density = LocalDensity.current
    val imeVisible = WindowInsets.ime.getBottom(density) > 0
    val readingAutoHide by viewModel.readingAutoHide.collectAsState()
    val readingHideStatus by viewModel.readingHideStatus.collectAsState()
    val readingHideNavigation by viewModel.readingHideNavigation.collectAsState()
    val touchExploration = rememberTouchExplorationEnabled()
    var readingProgress by remember { mutableFloatStateOf(0f) }
    var keepBottomDuringReveal by remember { mutableStateOf(false) }
    var readingAnimation by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    fun revealReadingPanels(hidden: Boolean, keepBottom: Boolean = keepBottomDuringReveal || !listState.canScrollForward) {
        readingAnimation?.cancel()
        keepBottomDuringReveal = !hidden && keepBottom
        readingAnimation = coroutineScope.launch {
            androidx.compose.animation.core.animate(readingProgress, if (hidden) 1f else 0f,
                animationSpec = androidx.compose.animation.core.tween(180)) { value, _ ->
                readingProgress = value
            }
        }
    }
    val readingBlocked = tabsOverlayVisible || imeVisible || touchExploration || isTerminalMode || showModelPicker || showMenu || showSessionCapabilities || showRenameDialog ||
        showAttachmentOptions || showGuiPrototype || uiState.pendingInteractions.isNotEmpty() || !isServerConnected || !uiState.sessionLoaded
    val panelCollapse = if (readingBlocked) 0f else readingProgress
    val topPanelCollapse by androidx.compose.animation.core.animateFloatAsState(
        targetValue = panelCollapse,
        animationSpec = androidx.compose.animation.core.tween(320),
        label = "top panel collapse",
    )
    val actualReadingHidden = topPanelCollapse >= 0.999f
    LaunchedEffect(keepBottomDuringReveal) {
        if (!keepBottomDuringReveal) return@LaunchedEffect
        var settledFrames = 0
        // Top and bottom panels have different durations. Their padding changes must both
        // settle before releasing the bottom anchor; one final scroll after 180 ms is too early.
        while (keepBottomDuringReveal) {
            withFrameNanos { }
            val lastIndex = listState.layoutInfo.totalItemsCount - 1
            if (lastIndex >= 0) listState.requestScrollToItem(lastIndex)
            settledFrames = if (readingProgress == 0f && topPanelCollapse == 0f) settledFrames + 1 else 0
            if (settledFrames >= 3) keepBottomDuringReveal = false
        }
    }
    val currentReadingBlocked by rememberUpdatedState(readingBlocked)
    val currentAutoHide by rememberUpdatedState(readingAutoHide)
    val readingScroll = remember(density) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && available.y > 0f) {
                    keepBottomDuringReveal = false
                }
                if (source == NestedScrollSource.UserInput && currentAutoHide && !currentReadingBlocked) {
                    readingAnimation?.cancel()
                    val travel = 96f * density.density
                    val previous = readingProgress
                    readingProgress = readingCollapseFraction(previous, available.y, travel)
                    return Offset(0f, (previous - readingProgress) * travel)
                }
                return Offset.Zero
            }
            override suspend fun onPostFling(consumed: androidx.compose.ui.unit.Velocity,
                available: androidx.compose.ui.unit.Velocity): androidx.compose.ui.unit.Velocity {
                if (currentAutoHide && !currentReadingBlocked && readingProgress > 0f && readingProgress < 1f) {
                    revealReadingPanels(readingProgress >= 0.5f)
                }
                return androidx.compose.ui.unit.Velocity.Zero
            }
        }
    }
    LaunchedEffect(readingBlocked, readingAutoHide) {
        if (readingBlocked || !readingAutoHide) {
            readingAnimation?.cancel()
            keepBottomDuringReveal = false
            readingProgress = 0f
        }
    }
    ReadingSystemBars(actualReadingHidden && !tabsOverlayVisible, readingHideStatus, readingHideNavigation)
    BackHandler(enabled = panelCollapse > 0f || topPanelCollapse > 0f) { revealReadingPanels(false) }
    val usesGestureNavigation = WindowInsets.systemGestures.getLeft(density, LayoutDirection.Ltr) > 0
    var terminalOverlayHeightPx by remember { mutableStateOf(0) }

    // @ file mention state
    val fileSearchResults by viewModel.fileSearchResults.collectAsState()
    val confirmedFilePaths by viewModel.confirmedFilePaths.collectAsState()

    // Settings
    val chatFontSize by viewModel.chatFontSize.collectAsState()
    val codeWordWrap by viewModel.codeWordWrap.collectAsState()
    val confirmBeforeSend by viewModel.confirmBeforeSend.collectAsState()
    val dictationToggleMode by viewModel.dictationToggleMode.collectAsState()
    val compactMessages by viewModel.compactMessages.collectAsState()
    val collapseTools by viewModel.collapseTools.collectAsState()
    val hideToolDetails by viewModel.hideToolDetails.collectAsState()
    val expandReasoning by viewModel.expandReasoning.collectAsState()
    val showTurnDividers by viewModel.showTurnDividers.collectAsState()
    val hapticEnabled by viewModel.hapticFeedback.collectAsState()
    val hapticDurationMillis by viewModel.hapticDurationMillis.collectAsState()
    val hapticAmplitude by viewModel.hapticAmplitude.collectAsState()
    val keepScreenOn by viewModel.keepScreenOn.collectAsState()
    val compressImageAttachments by viewModel.compressImageAttachments.collectAsState()
    val desktopFullWidthChat by viewModel.desktopFullWidthChat.collectAsState()
    val chatWidthModifier = if (desktopTabsVisible && desktopFullWidthChat) Modifier.fillMaxWidth()
        else Modifier.readableContentWidth(960.dp)
    val inboxActions by viewModel.inboxActions.collectAsState()
    val imageAttachmentMaxLongSide by viewModel.imageAttachmentMaxLongSide.collectAsState()
    val imageAttachmentWebpQuality by viewModel.imageAttachmentWebpQuality.collectAsState()
    val terminalVersion by viewModel.terminalVersion.collectAsState()
    val terminalConnected by viewModel.terminalConnected.collectAsState()
    val terminalTabs by viewModel.terminalTabs.collectAsState()
    val activeTerminalTabId by viewModel.activeTerminalTabId.collectAsState()
    val activeTerminalTab = terminalTabs.firstOrNull { it.id == activeTerminalTabId }
    val terminalFontSizeSp by viewModel.terminalFontSizeSp.collectAsState()
    val terminalIsPersistent by viewModel.terminal.isPersistent.collectAsState()
    val persistentState by viewModel.persistentTerminals.state.collectAsState()
    val terminalBusy by viewModel.terminal.busy.collectAsState()
    val terminalError by viewModel.terminal.error.collectAsState()
    val terminalContextRevision by viewModel.terminal.contextRevision.collectAsState()
    val terminalReady by viewModel.terminalReady.collectAsState()
    val terminalStatus = when {
        terminalBusy -> stringResource(R.string.terminal_checking_support)
        terminalError -> stringResource(R.string.terminal_support_unknown)
        terminalIsPersistent -> terminalViewerStatus(persistentState)
        activeTerminalTab?.showConnectionStatus == true -> stringResource(terminalTabStateLabel(activeTerminalTab.state))
        else -> null
    }
    var terminalRemoval by remember { mutableStateOf<Pair<TerminalTabUi, () -> Unit>?>(null) }
    val terminalDrawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    var terminalRename by remember { mutableStateOf<TerminalRenameRequest?>(null) }
    var showNewTerminal by remember(viewModel.workspaceKey) { mutableStateOf(false) }
    LaunchedEffect(terminalContextRevision) { terminalRemoval = null; terminalRename = null; showNewTerminal = false }
    fun createTerminal(kind: TerminalKind? = null) {
        viewModel.createTerminalTab(kind) { ok ->
            if (!ok) coroutineScope.launch { snackbarHostState.showSnackbar(context.getString(R.string.chat_terminal_connect_failed)) }
        }
    }
    fun requestNewTerminal() {
        if (!isServerConnected || terminalBusy || persistentState.working) return
        if (viewModel.supportsV2Features) showNewTerminal = true else createTerminal()
    }
    if (showNewTerminal) NewTerminalDialog(
        sessionAvailable = viewModel.supportsPersistentTerminals,
        onChoose = { kind ->
            showNewTerminal = false
            if (isServerConnected) {
                createTerminal(kind)
                coroutineScope.launch { terminalDrawerState.close() }
            }
        },
        onDismiss = { showNewTerminal = false },
    )
    fun requestTerminalRemoval(id: String) {
        terminalTabs.firstOrNull { it.id == id }?.let { tab ->
            terminalRemoval = tab to viewModel.terminal.removalAction(id)
        }
    }
    terminalRemoval?.let { (tab, remove) ->
        TerminalRemovalDialog(tab, onDismiss = { terminalRemoval = null },
            onConfirm = { terminalRemoval = null; remove() })
    }
    terminalRename?.let { TerminalRenameDialog(it, persistentState, isServerConnected) { terminalRename = null } }
    LaunchedEffect(terminalTabs.map { it.id }) {
        val retained = terminalTabs.mapTo(mutableSetOf()) { it.id }
        terminalViewports.keys.retainAll(retained)
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, viewModel) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_START) viewModel.setScreenActive(true)
            if (event == androidx.lifecycle.Lifecycle.Event.ON_STOP) viewModel.setScreenActive(false)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        viewModel.setScreenActive(lifecycleOwner.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED))
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            viewModel.setScreenActive(false)
        }
    }
    var showSendConfirmDialog by remember { mutableStateOf(false) }
    // Pending send action: stored so the confirm dialog can trigger it
    var pendingSendAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    var inputMode by rememberSaveable { mutableStateOf(ChatInputMode.NORMAL.name) }
    val isShellMode = inputMode == ChatInputMode.SHELL.name

    BackHandler(enabled = isTerminalMode) {
        if (terminalDrawerState.isOpen) {
            coroutineScope.launch { terminalDrawerState.close() }
        } else if (startInTerminalMode) {
            // Opened directly in terminal mode (e.g. from sessions list) —
            // back should navigate away, not show the chat view.
            onNavigateBack()
        } else {
            isTerminalMode = false
        }
    }

    LaunchedEffect(isTerminalMode, showDockedTerminal, isServerConnected, terminalContextRevision, terminalReady) {
        if ((isTerminalMode || showDockedTerminal) && isServerConnected) {
            if (!terminalReady) return@LaunchedEffect
            if (!desktopTerminalControls && viewModel.shouldShowTerminalPanelHint() && TerminalPanelHintCoordinator.tryShow()) {
                showTerminalPanelHintOverlay = true
                launch {
                    delay(8_000)
                    showTerminalPanelHintOverlay = false
                }
            }
            viewModel.openTerminalSession { ok ->
                if (!ok) {
                    coroutineScope.launch {
                        snackbarHostState.showSnackbar(context.getString(R.string.chat_terminal_connect_failed))
                    }
                }
            }
        } else {
            viewModel.closeTerminalSession()
            showTerminalPanelHintOverlay = false
            terminalCtrlLatched = false
            terminalAltLatched = false
            terminalVirtualCtrlDown = false
            terminalVirtualFnDown = false
        }
    }

    DisposableEffect(lifecycleOwner, isTerminalMode, showDockedTerminal, isServerConnected) {
        fun update() = viewModel.terminal.setForeground((isTerminalMode || showDockedTerminal) && isServerConnected &&
            lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
        val observer = LifecycleEventObserver { _, _ -> update() }
        lifecycleOwner.lifecycle.addObserver(observer)
        update()
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer); viewModel.terminal.setForeground(false) }
    }
    DisposableEffect(viewModel) { onDispose { viewModel.closeTerminalSession() } }

    DisposableEffect(lifecycleOwner, viewModel.serverId, viewModel.sessionId) {
        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            SessionNotificationCoordinator.activate(context, viewModel.serverId, viewModel.sessionId)
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    SessionNotificationCoordinator.activate(context, viewModel.serverId, viewModel.sessionId)
                }
                Lifecycle.Event.ON_PAUSE -> {
                    SessionNotificationCoordinator.deactivate(viewModel.serverId, viewModel.sessionId)
                }
                Lifecycle.Event.ON_STOP -> {
                    terminalCtrlLatched = false
                    terminalAltLatched = false
                    terminalVirtualCtrlDown = false
                    terminalVirtualFnDown = false
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            SessionNotificationCoordinator.deactivate(viewModel.serverId, viewModel.sessionId)
        }
    }

    DisposableEffect(isTerminalMode, desktopTerminalControls) {
        val activity = context as? MainActivity
        if (isTerminalMode && !desktopTerminalControls && activity != null) {
            activity.setTerminalKeyInterceptor { event ->
                if (event.device?.keyboardType == android.view.InputDevice.KEYBOARD_TYPE_ALPHABETIC) {
                    return@setTerminalKeyInterceptor false
                }
                when (event.keyCode) {
                    android.view.KeyEvent.KEYCODE_VOLUME_DOWN -> {
                        terminalVirtualCtrlDown = event.action == android.view.KeyEvent.ACTION_DOWN
                        true
                    }
                    android.view.KeyEvent.KEYCODE_VOLUME_UP -> {
                        terminalVirtualFnDown = event.action == android.view.KeyEvent.ACTION_DOWN
                        if (BuildConfig.DEBUG) {
                            Log.d("TerminalInput", "VOL_UP: action=${if (event.action == android.view.KeyEvent.ACTION_DOWN) "DOWN" else "UP"} nowDown=$terminalVirtualFnDown")
                        }
                        true
                    }
                    else -> false
                }
            }
        } else {
            activity?.setTerminalKeyInterceptor(null)
        }
        onDispose {
            activity?.setTerminalKeyInterceptor(null)
            terminalVirtualCtrlDown = false
            terminalVirtualFnDown = false
        }
    }

    // Keep the phone terminal's status bar black after theme SideEffects/recomposition too.
    DisposableEffect(view, isTerminalMode, tabsOverlayVisible, desktopTabsVisible) {
        val activity = context as? android.app.Activity
        if (!isTerminalMode || tabsOverlayVisible || desktopTabsVisible || activity == null) {
            return@DisposableEffect onDispose { }
        }
        val window = activity.window
        val controller = androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
        val previousColor = window.statusBarColor
        val previousLight = controller.isAppearanceLightStatusBars
        val listener = android.view.ViewTreeObserver.OnPreDrawListener {
            if (window.statusBarColor != android.graphics.Color.BLACK) window.statusBarColor = android.graphics.Color.BLACK
            if (controller.isAppearanceLightStatusBars) controller.isAppearanceLightStatusBars = false
            true
        }
        view.viewTreeObserver.addOnPreDrawListener(listener)
        onDispose {
            if (view.viewTreeObserver.isAlive) view.viewTreeObserver.removeOnPreDrawListener(listener)
            window.statusBarColor = previousColor
            controller.isAppearanceLightStatusBars = previousLight
        }
    }

    LaunchedEffect(isTerminalMode, showDockedTerminal, terminalConnected, activeTerminalTabId) {
        if ((isTerminalMode || showDockedTerminal) && terminalConnected) {
            terminalFocusRequester.requestFocus()
            if (!desktopTerminalControls) keyboardController?.show()
        }
    }

    fun pasteClipboardToTerminal() {
        if (!terminalConnected) return
        val clip = clipboardManager.getText()?.text ?: return
        if (clip.isEmpty()) return
        val cleaned = terminalPaste(clip, viewModel.terminalEmulator.bracketedPasteEnabled)
        if (cleaned.isNotEmpty()) {
            viewModel.sendTerminalInput(cleaned)
        }
    }

    fun sendTerminalChunk(chunk: String) {
        if (BuildConfig.DEBUG) {
            val codes = chunk.map { String.format("%04x", it.code) }
            Log.d("TerminalInput", "sendTerminalChunk: chunk=$codes fnDown=$terminalVirtualFnDown")
        }

        val ctrlActive = terminalCtrlLatched || terminalVirtualCtrlDown
        val altActive = terminalAltLatched

        // Termux-compatible shortcut: Ctrl+Alt+V pastes clipboard into terminal.
        if (!terminalVirtualFnDown && ctrlActive && altActive && chunk.length == 1 && chunk[0].lowercaseChar() == 'v') {
            pasteClipboardToTerminal()
            if (terminalCtrlLatched) terminalCtrlLatched = false
            if (terminalAltLatched) terminalAltLatched = false
            return
        }

        val processed = if (terminalVirtualFnDown) {
            val fnResult = applyTermuxFnBindings(chunk, viewModel.terminalEmulator.cursorKeysApplicationMode)
            if (fnResult.showVolumeUi) {
                val audio = context.getSystemService(AudioManager::class.java)
                audio?.adjustSuggestedStreamVolume(
                    AudioManager.ADJUST_SAME,
                    AudioManager.USE_DEFAULT_STREAM_TYPE,
                    AudioManager.FLAG_SHOW_UI
                )
            }
            if (fnResult.toggleToolbar) {
                terminalExtraKeysOverride = !desktopExtraKeys
                terminalVirtualFnDown = false
                terminalCtrlLatched = false
                terminalAltLatched = false
            }
            fnResult.output
        } else {
            applyTerminalModifiers(
                input = chunk,
                ctrl = ctrlActive,
                alt = altActive
            )
        }
        if (processed.isEmpty()) return
        if (BuildConfig.DEBUG && processed.contains('~')) {
            Log.d("TerminalInput", "SENDING to server: '${processed.map { String.format("%04x", it.code) }}' fnDown=$terminalVirtualFnDown")
        }
        viewModel.sendTerminalInput(processed)
        if (terminalCtrlLatched) terminalCtrlLatched = false
        if (terminalAltLatched) terminalAltLatched = false
    }

    // Keep screen on while on chat screen (if enabled in settings)
    DisposableEffect(keepScreenOn) {
        val window = (context as? android.app.Activity)?.window
        if (keepScreenOn) {
            window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    // Image attachments — backed by ViewModel URIs for draft persistence
    val attachments = remember { mutableStateListOf<ImageAttachment>() }
    var pendingImagePastes by remember(viewModel) { mutableIntStateOf(0) }
    var pendingCameraOutput by rememberSaveable(viewModel.workspaceKey) { mutableStateOf<Uri?>(null) }
    var importingCameraPhoto by remember(viewModel) { mutableStateOf(false) }
    var requestingLocationPermission by rememberSaveable(viewModel.workspaceKey) { mutableStateOf(false) }
    var lookingUpLocation by remember(viewModel) { mutableStateOf(false) }
    fun attachmentInputPending() = pendingImagePastes != 0 || pendingCameraOutput != null || importingCameraPhoto ||
        requestingLocationPermission || lookingUpLocation

    fun showAttachmentError(message: Int) {
        coroutineScope.launch { snackbarHostState.showSnackbar(context.getString(message)) }
    }

    val cameraLauncher = rememberLauncherForActivityResult(remember { ChatTakePicture() }) { captured ->
        val output = pendingCameraOutput ?: return@rememberLauncherForActivityResult
        pendingCameraOutput = null
        if (!captured) {
            releaseChatCameraOutput(context, output)
            return@rememberLauncherForActivityResult
        }
        importingCameraPhoto = true
        coroutineScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val prepared = buildAttachmentFromUri(
                    contentResolver = context.contentResolver,
                    uri = output,
                    compressImages = compressImageAttachments,
                    maxLongSidePx = imageAttachmentMaxLongSide,
                    webpQuality = imageAttachmentWebpQuality,
                    cameraCapture = true,
                )
                if (prepared == null) {
                    showAttachmentError(R.string.chat_attach_camera_failed)
                } else {
                    // The draft already supports inline images. Keep the prepared bytes, not the temporary capture URI.
                    val attachment = prepared.attachment
                    val draftUri = Uri.parse(attachment.dataUrl)
                    attachments.add(attachment.copy(uri = draftUri))
                    viewModel.addDraftAttachment(draftUri.toString())
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("ChatCamera", "Could not import captured photo", e)
                showAttachmentError(R.string.chat_attach_camera_failed)
            } finally {
                releaseChatCameraOutput(context, output)
                importingCameraPhoto = false
            }
        }
    }

    fun requestCameraCapture() {
        if (attachmentInputPending()) return
        try {
            val output = createChatCameraOutput(context)
            pendingCameraOutput = output
            cameraLauncher.launch(output)
        } catch (e: Exception) {
            pendingCameraOutput?.let { releaseChatCameraOutput(context, it) }
            pendingCameraOutput = null
            Log.e("ChatCamera", "Could not launch camera", e)
            showAttachmentError(R.string.chat_attach_camera_unavailable)
        }
    }

    fun requestApproximateCoordinates() {
        if (lookingUpLocation) return
        lookingUpLocation = true
        coroutineScope.launch {
            try {
                val coordinates = findChatApproximateCoordinates(context)
                if (coordinates == null) {
                    showAttachmentError(R.string.chat_attach_location_unavailable)
                } else if (inputMode == ChatInputMode.NORMAL.name && !isTerminalMode) {
                    val existing = inputText.text
                    val separator = if (existing.isEmpty() || existing.endsWith('\n')) "" else "\n"
                    val updated = existing + separator + context.getString(R.string.chat_attach_location_draft, coordinates)
                    composerDraftRevision++
                    inputText = TextFieldValue(updated, TextRange(updated.length))
                    viewModel.updateDraftText(updated)
                    viewModel.clearFileSearch()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("ChatLocation", "Could not obtain approximate location", e)
                showAttachmentError(R.string.chat_attach_location_unavailable)
            } finally {
                lookingUpLocation = false
            }
        }
    }

    val locationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (!requestingLocationPermission) return@rememberLauncherForActivityResult
        requestingLocationPermission = false
        if (granted) requestApproximateCoordinates()
        else showAttachmentError(R.string.chat_attach_location_permission_needed)
    }

    fun requestCurrentLocation() {
        if (attachmentInputPending()) return
        if (hasChatLocationPermission(context)) {
            requestApproximateCoordinates()
        } else {
            requestingLocationPermission = true
            try {
                locationPermissionLauncher.launch(Manifest.permission.ACCESS_COARSE_LOCATION)
            } catch (e: Exception) {
                requestingLocationPermission = false
                Log.e("ChatLocation", "Could not request approximate location permission", e)
                showAttachmentError(R.string.chat_attach_location_permission_needed)
            }
        }
    }

    // Rebuild attachment objects from persisted draft URIs on first composition
    LaunchedEffect(draftAttachmentUris, compressImageAttachments, imageAttachmentMaxLongSide, imageAttachmentWebpQuality) {
        // Only rebuild if attachments list doesn't match URIs (e.g. on session restore)
        val currentUris = attachments.map { it.uri.toString() }.toSet()
        val draftUriSet = draftAttachmentUris.toSet()
        if (currentUris == draftUriSet) return@LaunchedEffect

        val restored = mutableListOf<ImageAttachment>()
        for (uriStr in draftAttachmentUris) {
            // Skip URIs already present
            if (uriStr in currentUris) {
                val existing = attachments.first { it.uri.toString() == uriStr }
                restored.add(existing)
                continue
            }
            try {
                val uri = android.net.Uri.parse(uriStr)
                if (dev.minios.ocremote.data.api.mediaReferenceHash(uriStr) != null) {
                    val original = uiState.messages.asSequence().flatMap { it.parts.asSequence() }
                        .filterIsInstance<Part.File>().firstOrNull { it.url == uriStr }
                    restored.add(ImageAttachment(uri = uri, mime = original?.mime ?: "image/*",
                        filename = original?.filename ?: "image", dataUrl = uriStr))
                    continue
                }
                if (uriStr.startsWith("data:image/", ignoreCase = true)) {
                    val mime = uriStr.substringAfter("data:").substringBefore(';').ifBlank { "image/png" }
                    val syntheticName = "image.${mime.substringAfter('/', "png")}".lowercase()
                    restored.add(
                        ImageAttachment(
                            uri = uri,
                            mime = mime,
                            filename = syntheticName,
                            dataUrl = uriStr,
                        )
                    )
                    continue
                }
                val prepared = buildAttachmentFromUri(
                    contentResolver = context.contentResolver,
                    uri = uri,
                    compressImages = compressImageAttachments,
                    maxLongSidePx = imageAttachmentMaxLongSide,
                    webpQuality = imageAttachmentWebpQuality
                )
                if (prepared != null) {
                    restored.add(prepared.attachment)
                }
            } catch (e: Exception) {
                Log.w("ChatScreen", "Failed to restore attachment $uriStr: ${e.message}")
                // Remove invalid URI from draft
                viewModel.removeDraftAttachment(draftAttachmentUris.indexOf(uriStr))
            }
        }
        attachments.clear()
        attachments.addAll(restored)
    }

    val imagePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetMultipleContents()
    ) { uris: List<Uri> ->
        coroutineScope.launch {
            val optimizedComparisons = mutableListOf<AttachmentComparison>()
            for (uri in uris) {
                try {
                    // Take persistable URI permission so the URI survives app restarts
                    try {
                        context.contentResolver.takePersistableUriPermission(
                            uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                        )
                    } catch (e: Exception) {
                        // Not all URIs support persistable permissions — that's OK
                    }

                    val prepared = buildAttachmentFromUri(
                        contentResolver = context.contentResolver,
                        uri = uri,
                        compressImages = compressImageAttachments,
                        maxLongSidePx = imageAttachmentMaxLongSide,
                        webpQuality = imageAttachmentWebpQuality
                    ) ?: continue

                    attachments.add(prepared.attachment)
                    viewModel.addDraftAttachment(uri.toString())
                    prepared.comparison?.let { optimizedComparisons.add(it) }
                } catch (_: Exception) {
                    // Skip files that fail to read
                }
            }
            if (optimizedComparisons.isNotEmpty()) {
                val totalOriginal = optimizedComparisons.sumOf { it.originalBytes }
                val totalOptimized = optimizedComparisons.sumOf { it.optimizedBytes }
                val totalTokensBefore = optimizedComparisons.sumOf { it.originalEstimatedTokens }
                val totalTokensAfter = optimizedComparisons.sumOf { it.optimizedEstimatedTokens }
                snackbarHostState.showSnackbar(
                    context.getString(
                        R.string.chat_images_optimized_summary,
                        optimizedComparisons.size,
                        formatFileSize(totalOriginal),
                        formatFileSize(totalOptimized),
                        totalTokensBefore,
                        totalTokensAfter
                    )
                )
            }
        }
    }

    val receivePastedImage: ReceiveChatImage = { uri, mime, release ->
        if (!coroutineScope.isActive) {
            false
        } else {
            pendingImagePastes++
            coroutineScope.launch {
                val prepared = try {
                    buildAttachmentFromUri(
                        contentResolver = context.contentResolver,
                        uri = uri,
                        compressImages = compressImageAttachments,
                        maxLongSidePx = imageAttachmentMaxLongSide,
                        webpQuality = imageAttachmentWebpQuality,
                        pastedImage = true,
                        declaredImageMime = mime,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("ChatScreen", "Could not read pasted image (${e.javaClass.simpleName})")
                    null
                }
                if (prepared == null) {
                    // Don't keep the keyboard's URI grant alive while a snackbar is visible.
                    coroutineScope.launch {
                        snackbarHostState.showSnackbar(context.getString(R.string.chat_file_attachment_rejected, 1))
                    }
                } else {
                    // Temporary IME or clipboard grants cannot be used to restore drafts.
                    // Chat drafts already support inline image data (e.g. after recovering a prompt).
                    val attachment = prepared.attachment
                    val storedUri = Uri.parse(attachment.dataUrl)
                    attachments.add(attachment.copy(uri = storedUri))
                    viewModel.addDraftAttachment(storedUri.toString())
                }
            }.invokeOnCompletion {
                try {
                    release()
                } finally {
                    pendingImagePastes--
                }
            }
            true
        }
    }

    val documentPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris: List<Uri> ->
        coroutineScope.launch {
            var rejected = 0
            for (uri in uris) {
                try {
                    runCatching {
                        context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    val prepared = buildAttachmentFromUri(
                        contentResolver = context.contentResolver,
                        uri = uri,
                        compressImages = compressImageAttachments,
                        maxLongSidePx = imageAttachmentMaxLongSide,
                        webpQuality = imageAttachmentWebpQuality,
                    )
                    if (prepared == null) {
                        rejected++
                    } else {
                        attachments.add(prepared.attachment)
                        viewModel.addDraftAttachment(uri.toString())
                    }
                } catch (e: Exception) {
                    Log.w("ChatScreen", "Failed to attach document $uri", e)
                    rejected++
                }
            }
            if (rejected > 0) {
                snackbarHostState.showSnackbar(context.getString(R.string.chat_file_attachment_rejected, rejected))
            }
        }
    }

    // Session export via SAF (Storage Access Framework)
    val fileTransfer by viewModel.fileTransfers.state.collectAsState()
    // Flow: menu click → SAF file picker → stream API responses directly to file
    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri: Uri? ->
        if (uri != null) {
            viewModel.exportSession(context.applicationContext, uri)
        }
    }

    var pendingImageSave by remember { mutableStateOf<ImageSaveRequest?>(null) }
    var pendingMediaSave by remember { mutableStateOf<Part.File?>(null) }
    val mediaSaveLauncher = rememberLauncherForActivityResult(
        dev.minios.ocremote.ui.screens.files.WorkspaceDownloadContract(),
    ) { uri ->
        val file = pendingMediaSave
        pendingMediaSave = null
        if (uri != null && file != null) viewModel.saveMediaFile(uri, file)
    }
    val requestMediaSave: (Part.File) -> Unit = { file ->
        if (fileTransfer?.active != true && isServerConnected) {
            pendingMediaSave = file
            mediaSaveLauncher.launch(dev.minios.ocremote.ui.screens.files.WorkspaceDownloadDestination(
                file.filename ?: "attachment", file.mime))
        }
    }
    val mediaImageLoader = remember(viewModel) { viewModel::loadMediaImage }
    val saveImageLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("image/*")
    ) { uri: Uri? ->
        val request = pendingImageSave
        pendingImageSave = null
        if (uri == null || request == null) return@rememberLauncherForActivityResult

        viewModel.saveImage(uri, request.bytes, request.filename, request.mime)
    }

    val requestSaveImage: (ByteArray, String, String?) -> Unit = { bytes, mime, filenameHint ->
        val baseName = filenameHint
            ?.substringAfterLast('/')
            ?.substringBeforeLast('.')
            ?.takeIf { it.isNotBlank() }
            ?: "image_${System.currentTimeMillis()}"
        val fileName = "$baseName.${extensionForMime(mime)}"
        pendingImageSave = ImageSaveRequest(bytes = bytes, mime = mime, filename = fileName)
        saveImageLauncher.launch(fileName)
    }

    // Consume attachments shared from other apps via ACTION_SEND (one-shot)
    LaunchedEffect(initialSharedAttachments) {
        if (initialSharedAttachments.isEmpty()) return@LaunchedEffect
        val optimizedComparisons = mutableListOf<AttachmentComparison>()
        var rejected = 0
        for (uri in initialSharedAttachments) {
            try {
                // Take persistable URI permission so the URI survives app restarts
                try {
                    context.contentResolver.takePersistableUriPermission(
                        uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                } catch (e: Exception) {
                    // Not all URIs support persistable permissions — that's OK
                }

                val prepared = buildAttachmentFromUri(
                    contentResolver = context.contentResolver,
                    uri = uri,
                    compressImages = compressImageAttachments,
                    maxLongSidePx = imageAttachmentMaxLongSide,
                    webpQuality = imageAttachmentWebpQuality
                )
                if (prepared == null) {
                    rejected++
                    continue
                }

                attachments.add(prepared.attachment)
                prepared.comparison?.let { optimizedComparisons.add(it) }
                viewModel.addDraftAttachment(uri.toString())
            } catch (e: Exception) {
                Log.w("ChatScreen", "Failed to read shared attachment $uri", e)
                rejected++
            }
        }
        if (rejected > 0) {
            snackbarHostState.showSnackbar(context.getString(R.string.chat_file_attachment_rejected, rejected))
        }
        if (optimizedComparisons.isNotEmpty()) {
            val totalOriginal = optimizedComparisons.sumOf { it.originalBytes }
            val totalOptimized = optimizedComparisons.sumOf { it.optimizedBytes }
            val totalTokensBefore = optimizedComparisons.sumOf { it.originalEstimatedTokens }
            val totalTokensAfter = optimizedComparisons.sumOf { it.optimizedEstimatedTokens }
            snackbarHostState.showSnackbar(
                context.getString(
                    R.string.chat_images_optimized_summary,
                    optimizedComparisons.size,
                    formatFileSize(totalOriginal),
                    formatFileSize(totalOptimized),
                    totalTokensBefore,
                    totalTokensAfter
                )
            )
        }
        onSharedAttachmentsConsumed()
    }

    // Show errors as snackbar when messages are already loaded
    LaunchedEffect(uiState.error) {
        val error = uiState.error
        if (error != null && uiState.messages.isNotEmpty()) {
            snackbarHostState.showSnackbar(
                message = error,
                duration = SnackbarDuration.Short
            )
        }
    }

    // Whether auto-scroll should follow new content.
    // Disabled when user manually scrolls up; re-enabled when user scrolls back to bottom.
    var autoScrollEnabled by remember { mutableStateOf(viewModel.restoredView?.following ?: true) }
    var viewRestored by remember { mutableStateOf(viewModel.restoredView?.following != false) }
    var restorationPages by remember { mutableIntStateOf(0) }
    var initialScrollDone by remember { mutableStateOf(false) }
    val latestFollowing by rememberUpdatedState(autoScrollEnabled)
    val latestTerminalMode by rememberUpdatedState(isTerminalMode)
    val latestTerminalDocked by rememberUpdatedState(terminalDocked)
    val latestTerminalFraction by rememberUpdatedState(terminalPaneFraction)
    val latestTerminalExtraKeys by rememberUpdatedState(terminalExtraKeysOverride)
    val latestViewRestored by rememberUpdatedState(viewRestored)
    LaunchedEffect(viewModel.workspaceKey) {
        snapshotFlow {
            ChatViewSnapshot(listState.layoutInfo.visibleItemsInfo.firstOrNull()?.key as? String,
                 listState.firstVisibleItemScrollOffset, latestFollowing, latestTerminalMode, latestTerminalDocked, latestTerminalFraction,
                 terminalExtraKeys = latestTerminalExtraKeys)
        }.collectLatest { snapshot ->
            kotlinx.coroutines.delay(400)
            if (latestViewRestored) viewModel.saveView(snapshot)
        }
    }
    DisposableEffect(viewModel.workspaceKey) {
        onDispose {
            val item = listState.layoutInfo.visibleItemsInfo.firstOrNull()
            if (latestViewRestored) viewModel.saveView(ChatViewSnapshot(item?.key as? String,
                 listState.firstVisibleItemScrollOffset, latestFollowing, latestTerminalMode, latestTerminalDocked, latestTerminalFraction,
                 terminalExtraKeys = latestTerminalExtraKeys))
        }
    }
    LaunchedEffect(uiState.sessionTitle) {
        if (uiState.sessionLoaded) viewModel.saveWorkspaceTitle(uiState.sessionTitle)
    }
    LaunchedEffect(historyLoaded, isServerConnected, uiState.isLoading, uiState.isLoadingOlder, uiState.messages.size) {
        if (viewRestored || (!historyLoaded && isServerConnected) || uiState.isLoading || uiState.isLoadingOlder) return@LaunchedEffect
        val snapshot = viewModel.restoredView ?: return@LaunchedEffect
        val turns = groupChatTurns(uiState.messages)
        val index = turns.indexOfFirst { it.key == snapshot.itemKey }
        if (index >= 0) {
            withFrameNanos { }
            listState.scrollToItem(index + if (uiState.hasOlderMessages) 1 else 0, snapshot.offset)
            viewRestored = true
        } else if (isServerConnected && uiState.hasOlderMessages && restorationPages < 10) {
            restorationPages++
            viewModel.loadOlderMessages()
        } else {
            viewRestored = true
        }
    }

    // True when the very bottom of the list is visible (accounting for offset within tall items)
    val isAtBottom by remember {
        derivedStateOf {
            // Includes the space reserved beneath the acrylic composer, not just the last row.
            !listState.canScrollForward
        }
    }

    // When user touches the list, disable auto-scroll; re-enable when they reach the bottom
    LaunchedEffect(listState.isScrollInProgress, isAtBottom) {
        if (listState.isScrollInProgress) {
            // User is actively dragging/flinging — disable auto-scroll
            autoScrollEnabled = false
        } else if (isAtBottom) {
            // User stopped scrolling and ended up at the bottom — re-enable
            if (viewRestored) autoScrollEnabled = true
        }
    }


    // Auto-scroll to bottom when new content arrives (only if auto-scroll is enabled)
    // Track message count, part count, and content length of the last part to catch streaming updates
    val messageCount = uiState.messages.size
    val lastPartCount = uiState.messages.lastOrNull()?.parts?.size ?: 0
    val lastContentLength = uiState.messages.lastOrNull()?.parts?.lastOrNull()?.let { part ->
        when (part) {
            is Part.Text -> part.text.length
            is Part.Reasoning -> part.text.length
            is Part.Tool -> when (val s = part.state) {
                is ToolState.Completed -> s.output.length
                is ToolState.Error -> s.error.length
                is ToolState.Running -> s.title?.length ?: 1
                is ToolState.Pending -> 0
            }
            else -> 0
        }
    } ?: 0
    val pendingInteractions = uiState.pendingInteractions
    val pendingCount = pendingInteractions.size
    val isBusy = isWorkingSessionStatus(uiState.sessionStatus)
    LaunchedEffect(messageCount, lastPartCount, lastContentLength, pendingCount, isBusy) {
        if (messageCount > 0 && autoScrollEnabled && viewRestored) {
            val lastIndex = listState.layoutInfo.totalItemsCount.coerceAtLeast(1) - 1
            listState.scrollToItem(lastIndex)
        }
    }

    // Also auto-scroll when first loading
    LaunchedEffect(uiState.isLoading) {
        if (!initialScrollDone && !uiState.isLoading && messageCount > 0 && viewModel.restoredView?.following != false) {
            val lastIndex = listState.layoutInfo.totalItemsCount.coerceAtLeast(1) - 1
            listState.scrollToItem(lastIndex)
            autoScrollEnabled = true
            initialScrollDone = true
        }
    }

    fun sessionNotice(message: String) { coroutineScope.launch { snackbarHostState.showSnackbar(message) } }
    fun sessionResult(ok: Boolean, success: Int, failure: Int) = sessionNotice(context.getString(if (ok) success else failure))
    fun performSessionAction(action: SessionMenuAction) {
        showMenu = false
        if (!sessionMenuActionEnabled(action, isServerConnected)) return
        if (action.isAdditionalApiAction() && (!additionalApiFeatures || !viewModel.hasKnownProtocol)) return
        val feature = when (action) {
            SessionMenuAction.SCHEDULES -> dev.minios.ocremote.domain.model.ApiFeature.SCHEDULES
            SessionMenuAction.ARTIFACTS -> dev.minios.ocremote.domain.model.ApiFeature.ARTIFACTS
            else -> null
        }
        if (feature != null && !viewModel.sessionMenu.canOpen(feature)) return
        showSessionCapabilities = action == SessionMenuAction.CAPABILITIES
        if (!showSessionCapabilities) viewModel.sessionMenu.cancelRefresh()
        when (action) {
            SessionMenuAction.COPY_ID -> {
                val result = copySessionValue(action, viewModel.currentSessionCopyState()) {
                    clipboardManager.setText(AnnotatedString(it))
                }
                sessionNotice(context.getString(when (result) {
                    SessionCopyResult.COPIED -> R.string.chat_copied_clipboard
                    SessionCopyResult.FAILED, SessionCopyResult.UNAVAILABLE -> R.string.session_copy_failed
                }))
            }
            SessionMenuAction.CAPABILITIES -> viewModel.sessionMenu.contextChanged()
            SessionMenuAction.SCHEDULES -> viewModel.openSchedules()
            SessionMenuAction.ARTIFACTS -> viewModel.openArtifacts()
            SessionMenuAction.SESSION_DETAILS -> viewModel.openSessionDetails()
            SessionMenuAction.SHELL_JOBS -> viewModel.openSessionJobs()
            SessionMenuAction.GENERATE_CONTEXT -> viewModel.openContextGeneration()
            SessionMenuAction.BACKGROUND -> viewModel.backgroundSession { result -> sessionNotice(context.getString(when (result) {
                dev.minios.ocremote.domain.model.SessionBackgroundResult.REQUESTED -> R.string.session_background_requested
                dev.minios.ocremote.domain.model.SessionBackgroundResult.NO_ACTIVE_TASK -> R.string.session_background_none
                dev.minios.ocremote.domain.model.SessionBackgroundResult.UNSUPPORTED -> R.string.session_background_unsupported
                null -> R.string.session_background_failed
            })) }
            SessionMenuAction.EXTENSIONS -> viewModel.openExtensions()
            SessionMenuAction.GUI_PROTOTYPE -> showGuiPrototype = true
            SessionMenuAction.COMPRESS_IMAGES -> viewModel.setCompressImageAttachments(!compressImageAttachments)
            SessionMenuAction.TERMINAL -> if (desktopTabsVisible) { terminalDocked = true; isTerminalMode = false } else { isTerminalMode = true }
            SessionMenuAction.FILES -> coroutineScope.launch {
                val location = viewModel.resolvedSessionContext()
                if (location != null) onOpenWorkspace(location.first, location.second)
                else sessionNotice(context.getString(R.string.workspace_context_unavailable))
            }.let { Unit }
            SessionMenuAction.WEB -> if (viewModel.currentSessionWebOpeningTarget() != null) webOpening.request()
                else sessionNotice(context.getString(R.string.session_link_unavailable))
            SessionMenuAction.RELOAD -> viewModel.reloadSession()
            SessionMenuAction.RENAME -> showRenameDialog = true
            SessionMenuAction.NEW -> viewModel.createNewSession { session ->
                if (session != null) onNavigateToSession(session.id) else sessionNotice(context.getString(R.string.chat_session_create_failed))
            }
            SessionMenuAction.FORK -> viewModel.openForkPicker()
            SessionMenuAction.COMPACT -> viewModel.compactSession { sessionResult(it, R.string.chat_session_compacted, R.string.chat_session_compact_failed) }
            SessionMenuAction.REVIEW -> viewModel.executeCommand("review") {
                sessionNotice(context.getString(if (it) R.string.chat_command_executed else R.string.chat_command_failed, "review"))
            }
            SessionMenuAction.EXPORT -> {
                val slug = uiState.sessionTitle.take(30).replace(Regex("[^a-zA-Z0-9_-]"), "_").ifBlank { "session" }
                exportLauncher.launch("$slug.json")
            }
            SessionMenuAction.FULL_WIDTH -> viewModel.setDesktopFullWidthChat(!desktopFullWidthChat)
            SessionMenuAction.SETTINGS -> onOpenAppSettings()
            SessionMenuAction.SERVERS -> onOpenServers()
            SessionMenuAction.ABOUT -> onOpenAbout()
            SessionMenuAction.ADD_SERVER -> onAddServer()
        }
    }
    @Composable
    fun SessionMenu() {
        val copyState by viewModel.sessionCopy.collectAsState()
        ChatSessionMenu(showMenu, { showMenu = false }, ::performSessionAction,
            sessionActions = uiState.sessionLoaded && uiState.parentSessionId == null,
            connected = isServerConnected,
            desktop = desktopTabsVisible, fullWidth = desktopFullWidthChat,
            v2Supported = viewModel.supportsV2Features,
            compressImages = compressImageAttachments,
            capabilities = menuCapabilities, copyState = copyState,
            additionalFeatures = additionalApiFeatures && viewModel.hasKnownProtocol)
    }
    if (showSessionCapabilities) SessionCapabilitiesDialog(
        state = menuCapabilities,
        sessionTitle = uiState.sessionTitle,
        connected = isServerConnected,
        onRefresh = viewModel.sessionMenu::refresh,
        onDismiss = { showSessionCapabilities = false; viewModel.sessionMenu.cancelRefresh() },
    )
    val scheduleState by viewModel.schedules.state.collectAsState()
    val artifactState by viewModel.artifacts.state.collectAsState()
    val sessionDetailsState by viewModel.sessionDetails.state.collectAsState()
    val sideQuestionState by viewModel.sideQuestions.state.collectAsState()
    val sideQuestionTarget by viewModel.sideQuestions.target.collectAsState()
    val forkState by viewModel.forks.state.collectAsState()
    LaunchedEffect(forkState.autoOpenPending) {
        if (forkState.autoOpenPending) viewModel.forks.openCreated(onOpenFork)
    }
    if (forkState.visible) ForkDialog(forkState, viewModel.forks, isServerConnected,
        onOpenSaved = { viewModel.forks.openSaved(it, onOpenFork) },
        onOpen = { viewModel.forks.openCreated(onOpenFork) })
    if (showGuiPrototype) dev.minios.ocremote.ui.screens.guiplugin.GuiPluginPrototypeDialog(
        sessionId = viewModel.sessionId,
        state = uiState,
        connected = isServerConnected,
        controller = viewModel.guiPlugins,
        onClose = { showGuiPrototype = false },
    )
    if (sideQuestionState.visible) SideQuestionDialog(
        sideQuestionState, sideQuestionTarget, viewModel.sideQuestions, isServerConnected)
    if (sessionDetailsState.visible) dev.minios.ocremote.ui.screens.sessions.SessionDetailsDialog(sessionDetailsState, isServerConnected, viewModel.sessionDetails)
    if (artifactState.visible) dev.minios.ocremote.ui.screens.sessions.ArtifactDialog(artifactState, isServerConnected, viewModel.artifacts)
    if (scheduleState.visible) dev.minios.ocremote.ui.screens.sessions.ScheduleDialog(scheduleState, isServerConnected, viewModel.schedules)
    val extensionsState by viewModel.extensions.state.collectAsState()
    if (extensionsState.visible) dev.minios.ocremote.ui.screens.server.ServerExtensionsDialog(
        extensionsState, viewModel.extensions, isServerConnected)
    if (persistentState.visible && persistentState.mode != dev.minios.ocremote.ui.screens.terminal.PersistentPanel.TERMINALS)
        dev.minios.ocremote.ui.screens.terminal.TerminalDiagnosticsDialog(persistentState, viewModel.persistentTerminals, isServerConnected)
    LaunchedEffect(requestedTabAction, uiState.sessionLoaded, isServerConnected) {
        val action = requestedTabAction ?: return@LaunchedEffect
        if (action != dev.minios.ocremote.ui.navigation.SessionTabAction.OPEN_MENU && (!uiState.sessionLoaded || !isServerConnected)) return@LaunchedEffect
        when (action) {
            dev.minios.ocremote.ui.navigation.SessionTabAction.RENAME -> showRenameDialog = true
            dev.minios.ocremote.ui.navigation.SessionTabAction.RELOAD -> viewModel.reloadSession()
            dev.minios.ocremote.ui.navigation.SessionTabAction.OPEN_MENU -> showMenu = true
            else -> Unit
        }
        onTabActionHandled()
    }

    @Composable
    fun DesktopTerminal(modifier: Modifier) {
        val renderedTerminalId = activeTerminalTabId
        Column(modifier.background(Color.Black).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Vertical))) {
            DesktopTerminalToolbar(
                tabs = terminalTabs, activeId = activeTerminalTabId, connected = isServerConnected && !terminalBusy && !persistentState.working,
                canDock = desktopTabsVisible, docked = showDockedTerminal,
                amoled = isAmoled,
                pickerOpen = desktopTerminalPicker, onPicker = { desktopTerminalPicker = it },
                extraKeys = desktopExtraKeys, onExtraKeys = {
                    terminalExtraKeysOverride = !desktopExtraKeys
                    if (desktopExtraKeys) { terminalCtrlLatched = false; terminalAltLatched = false }
                    terminalFocusRequester.requestFocus()
                },
                onSelect = { id -> viewModel.switchTerminalTab(id); if (id == renderedTerminalId) terminalFocusRequester.requestFocus() },
                onNew = ::requestNewTerminal,
                onRecover = { id -> viewModel.recoverTerminalTab(id) { if (!it) sessionNotice(context.getString(R.string.chat_terminal_connect_failed)) } },
                onClose = ::requestTerminalRemoval,
                inputEnabled = terminalConnected,
                status = terminalStatus,
                extraActions = { dismiss -> if (terminalIsPersistent) UnifiedTerminalMenuItems(
                    persistentState, isServerConnected, additionalApiFeatures, viewModel.terminal, dismiss,
                    onRename = { terminalRename = viewModel.terminal.renameRequest() }) },
                onDock = { if (showDockedTerminal) isTerminalMode = true else { terminalDocked = true; isTerminalMode = false } },
                onHide = { terminalDocked = false; isTerminalMode = false; terminalInputFocused = false },
                onPaste = { pasteClipboardToTerminal(); terminalFocusRequester.requestFocus() },
                onKeyboard = { terminalFocusRequester.requestFocus(); keyboardController?.show() },
                onResetFont = { viewModel.setTerminalFontSize(DEFAULT_TERMINAL_FONT_SIZE_SP); terminalFocusRequester.requestFocus() },
            )
            TerminalConnectionStatus(terminalStatus, activeTerminalTab, isServerConnected,
                onRecover = { id -> viewModel.recoverTerminalTab(id) { if (!it) sessionNotice(context.getString(R.string.chat_terminal_connect_failed)) } })
            key(activeTerminalTabId) {
                SessionTerminalInline(
                    emulator = viewModel.terminalEmulator, terminalVersion = terminalVersion, connected = terminalConnected,
                    focusRequester = terminalFocusRequester,
                    onSendInput = { if (viewModel.activeTerminalTabId.value == renderedTerminalId) sendTerminalChunk(it) },
                    onSendRawInput = { text -> renderedTerminalId?.let { viewModel.sendTerminalTabInput(it, text) } },
                    onPaste = ::pasteClipboardToTerminal,
                    onResize = { cols, rows -> renderedTerminalId?.let { viewModel.terminal.resizeTo(it, cols, rows) } },
                    fontSizeSp = terminalFontSizeSp, onFontSizeChange = { size ->
                        if (viewModel.activeTerminalTabId.value == renderedTerminalId) viewModel.setTerminalFontSize(size)
                    },
                    desktopInput = true, onInputFocusChange = { if (viewModel.activeTerminalTabId.value == renderedTerminalId) terminalInputFocused = it },
                    viewport = terminalViewports.getOrPut(activeTerminalTabId ?: "pending") { TerminalViewportState() },
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
            }
            if (desktopExtraKeys) TerminalKeyboardOverlay(
                connected = terminalConnected, ctrlLatched = terminalCtrlLatched, altLatched = terminalAltLatched,
                cursorApp = viewModel.terminalEmulator.cursorKeysApplicationMode,
                onToggleDrawer = { desktopTerminalPicker = true },
                onToggleCtrl = { terminalCtrlLatched = !terminalCtrlLatched }, onToggleAlt = { terminalAltLatched = !terminalAltLatched },
                onSendInput = ::sendTerminalChunk, onCtrlC = { viewModel.sendTerminalInput("\u0003") },
                onClear = { viewModel.sendTerminalInput("\u000c") },
            )
        }
    }

    CompositionLocalProvider(
        LocalChatFontSize provides chatFontSize,
        LocalCodeWordWrap provides codeWordWrap,
        LocalCompactMessages provides compactMessages,
        LocalCollapseTools provides collapseTools,
        LocalHideToolDetails provides hideToolDetails,
        LocalSubagentActivities provides uiState.subagentActivities,
        LocalExpandReasoning provides expandReasoning,
        LocalShowTurnDividers provides showTurnDividers,
        LocalHapticFeedbackEnabled provides AppHapticConfig(
            enabled = hapticEnabled,
            durationMillis = hapticDurationMillis,
            amplitude = hapticAmplitude,
        ),
        LocalImageSaveRequest provides requestSaveImage,
        LocalMediaImageLoader provides mediaImageLoader,
        LocalMediaSaveRequest provides requestMediaSave,
        LocalMediaConnected provides isServerConnected,
        androidx.compose.ui.platform.LocalUriHandler provides serverFileUriHandler,
    ) {
    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        snackbarHost = { dev.minios.ocremote.ui.components.AppSnackbarHost(snackbarHostState) },
        topBar = {
            if (desktopTabsVisible) {
                Column {
                    Box(Modifier.fillMaxWidth()) { Box(Modifier.align(Alignment.TopEnd)) { SessionMenu() } }
                    if (!isServerConnected) ServerConnectionBanner(connecting = isServerConnecting, onConnect = onConnectServer)
                }
            } else Box {
            CollapsingChatPanel(topPanelCollapse, top = true, backgroundModifier = if (!isTerminalMode) acrylicModifier else Modifier) {
            if (!isTerminalMode || !isServerConnected) {
            Column(modifier = if (isTerminalMode) Modifier.statusBarsPadding() else Modifier) {
            if (!isTerminalMode) {
            Box {
            TopAppBar(
                title = {
                    Column {
                        if (!uiState.sessionLoaded) {
                            dev.minios.ocremote.ui.components.SessionTitlePlaceholder(
                                loading = isServerConnecting || (isServerConnected && uiState.error == null),
                            )
                        } else Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = uiState.sessionTitle,
                                modifier = Modifier.weight(1f, fill = false),
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Text(viewModel.serverName, style = MaterialTheme.typography.labelSmall,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        // Subtitle: total tokens and cost for the session
                        val totalTokens = uiState.totalInputTokens + uiState.totalOutputTokens
                        if (totalTokens > 0 || uiState.totalCost > 0) {
                            val parts = mutableListOf<String>()
                            if (totalTokens > 0) {
                                parts.add(stringResource(R.string.chat_tokens_summary, formatTokenCount(totalTokens)))
                            }
                            if (uiState.totalCost > 0) {
                                parts.add(stringResource(R.string.chat_cost_format, String.format("%.4f", uiState.totalCost)))
                            }
                            if (parts.isNotEmpty()) {
                                Text(
                                    text = parts.joinToString(" · "),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                                )
                            }
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(backIcon(), contentDescription = stringResource(R.string.back))
                    }
                },
                actions = {
                    if (!desktopTabsVisible) dev.minios.ocremote.ui.components.SessionTabsButton(openTabCount, onOpenTabs)
                    if (
                        uiState.parentSessionId != null &&
                        uiState.contextWindow > 0 &&
                        uiState.lastContextTokens > 0
                    ) {
                        val percentage = Math.round(
                            uiState.lastContextTokens.toDouble() / uiState.contextWindow * 100,
                        ).toInt()
                        val indicatorColor = when {
                            percentage >= 90 -> MaterialTheme.colorScheme.error
                            percentage >= 70 -> MaterialTheme.colorScheme.tertiary
                            else -> MaterialTheme.colorScheme.primary
                        }
                        IconButton(onClick = { showSubagentContextDetails = true }) {
                            Box(contentAlignment = Alignment.Center) {
                                CircularProgressIndicator(
                                    progress = {
                                        (uiState.lastContextTokens.toFloat() / uiState.contextWindow)
                                            .coerceIn(0f, 1f)
                                    },
                                    modifier = Modifier.size(30.dp),
                                    color = indicatorColor,
                                    trackColor = indicatorColor.copy(alpha = 0.16f),
                                    strokeWidth = 2.dp,
                                )
                                Text(
                                    text = "$percentage%",
                                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 8.sp),
                                    color = indicatorColor,
                                )
                            }
                        }
                    }
                    Box {
                        val isAmoled = isAmoledTheme()
                        IconButton(onClick = { showMenu = true }, enabled = viewModel.sessionId.isNotBlank()) {
                            Icon(Lucide.EllipsisVertical, contentDescription = stringResource(R.string.more_options))
                        }
                        if (inputText.text.isNotEmpty()) {
                            Surface(
                                modifier = Modifier
                                    .align(Alignment.TopStart)
                                    .padding(start = 3.dp, top = 3.dp)
                                    .size(15.dp),
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.primaryContainer,
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        Lucide.Paperclip,
                                        contentDescription = null,
                                        modifier = Modifier.size(10.dp),
                                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                    )
                                }
                            }
                        }
                        SessionMenu()
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color.Transparent,
                    scrolledContainerColor = Color.Transparent,
                )
            )
                AppLoadingEdge(
                    active = (uiState.isLoading || isServerConnecting) && uiState.messages.isEmpty(),
                    modifier = Modifier.align(Alignment.BottomCenter),
                )
            }
            }
                if (!isServerConnected) {
                    ServerConnectionBanner(
                        connecting = isServerConnecting,
                        onConnect = onConnectServer,
                    )
                }
            }
            }
            }
            }
        },
        bottomBar = {
            Column {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
            val inputWidth = if (showDockedTerminal) (maxWidth - TerminalDividerWidth).coerceAtLeast(0.dp) * (1f - terminalPaneFraction) else maxWidth
            Box(Modifier.width(inputWidth)) {
            Column {
                val showRootComposer = !isTerminalMode && uiState.sessionLoaded && uiState.parentSessionId == null
                val runningTool = uiState.messages.any { message ->
                    message.parts.any { it is Part.Tool && it.state is ToolState.Running }
                }
                val foregroundActivity = isBusy || runningTool
                val activity = composerActivity(uiState.sessionLoaded, isTerminalMode, foregroundActivity,
                    uiState.activeBackgroundSubagentCount)
                val showCommandActivity = showBackgroundCommandActivity(
                    uiState.sessionLoaded, isTerminalMode, foregroundActivity, backgroundCommands,
                )
                val foregroundStatus: @Composable () -> Unit = {
                    if (activity == ComposerActivity.FOREGROUND) {
                        val retry = uiState.sessionStatus as? SessionStatus.Retry
                        if (retry != null) RetryStatusBanner(retry) else SessionActivityRow(uiState.messages)
                    }
                }
                val backgroundBadges: @Composable () -> Unit = {
                    if (activity == ComposerActivity.BACKGROUND || showCommandActivity) {
                        BackgroundWorkActivityRow(
                            if (activity == ComposerActivity.BACKGROUND) uiState.activeBackgroundSubagentCount else 0,
                            backgroundCommands, backgroundCommandStrings, showCommandActivity, viewModel.backgroundCommands::open,
                            onOpenAgents = { showBackgroundAgents = true },
                        )
                    }
                }
                if (!showRootComposer && (activity != ComposerActivity.HIDDEN || showCommandActivity)) {
                    val density = LocalDensity.current
                    val bottomInset = WindowInsets.navigationBars.getBottom(density)
                    Column(Modifier.then(acrylicModifier).then(chatWidthModifier).padding(
                        bottom = with(density) { (bottomInset * panelCollapse).toDp() },
                    )) {
                        foregroundStatus()
                        backgroundBadges()
                    }
                }
            ChatBottomPanel(
                collapse = panelCollapse,
                elevated = showRootComposer,
                backgroundModifier = if (!isTerminalMode) acrylicModifier else Modifier,
            ) {
            val modelLabel = if (uiState.selectedModelId != null && uiState.providers.isNotEmpty()) {
                val provider = uiState.providers.find { it.id == uiState.selectedProviderId }
                val model = provider?.models?.get(uiState.selectedModelId)
                model?.name ?: uiState.selectedModelId ?: ""
            } else if (uiState.providers.isNotEmpty()) stringResource(R.string.chat_select_model) else ""
            if (showRootComposer) {
            Column(chatWidthModifier) {
                backgroundBadges()
            ComposerStatusFrame(status = foregroundStatus.takeIf { activity == ComposerActivity.FOREGROUND }) {
            Column(Modifier.hideInAppScreenshots()) {
            val uncertainPrompts by viewModel.uncertainPrompts.collectAsState()
            UncertainPromptBar(uncertainPrompts, viewModel::copyPendingToDraft, viewModel::dismissPendingCopy)
            val renderedDraftRevision = composerDraftRevision
            ChatInputBar(
                textFieldValue = inputText,
                onTextFieldValueChange = { newValue ->
                    // An IME selection/composition update may still target the draft we just sent.
                    if (renderedDraftRevision != composerDraftRevision) return@ChatInputBar
                    val shouldAutoShell = !isShellMode && newValue.text.startsWith("!")
                    val normalizedValue = if (shouldAutoShell) {
                        val stripped = newValue.text.drop(1).trimStart()
                        val newCursor = (newValue.selection.start - 1).coerceAtLeast(0)
                        TextFieldValue(
                            text = stripped,
                            selection = TextRange(newCursor.coerceAtMost(stripped.length))
                        )
                    } else {
                        newValue
                    }

                    if (shouldAutoShell) {
                        inputMode = ChatInputMode.SHELL.name
                    }

                    inputText = normalizedValue
                    viewModel.updateDraftText(normalizedValue.text)
                    if (isShellMode || shouldAutoShell) {
                        viewModel.clearFileSearch()
                        return@ChatInputBar
                    }
                    // Detect @query before cursor for file mention
                    val cursorPos = normalizedValue.selection.start
                    val textBefore = normalizedValue.text.substring(0, cursorPos)
                    val atMatch = Regex("@(\\S*)$").find(textBefore)
                    if (atMatch != null) {
                        val query = atMatch.groupValues[1]
                        viewModel.searchFilesForMention(query)
                    } else {
                        viewModel.clearFileSearch()
                    }
                },
                onSend = {
                    if (attachmentInputPending()) return@ChatInputBar
                    // Resolve local intent before structured @file parts, attachments or confirmation staging.
                    val sideQuestion = if (!isShellMode) sideQuestionCommand(inputText.text) else null
                    if (sideQuestion != null) {
                        val issue = when {
                            !viewModel.supportsV2Features -> R.string.side_question_unavailable
                            attachments.isNotEmpty() || confirmedFilePaths.isNotEmpty() -> R.string.side_question_attachments
                            else -> null
                        }
                        if (issue != null) {
                            coroutineScope.launch { snackbarHostState.showSnackbar(context.getString(issue)) }
                        } else if (viewModel.sideQuestions.open(sideQuestion.takeIf { it.isNotEmpty() })) {
                            // Text only: this flow never consumes or stages attachment drafts.
                            composerDraftRevision++
                            inputText = TextFieldValue("")
                            viewModel.updateDraftText("")
                            viewModel.clearFileSearch()
                        } else {
                            coroutineScope.launch { snackbarHostState.showSnackbar(context.getString(R.string.side_question_draft_kept)) }
                        }
                        return@ChatInputBar
                    }
                    val doSend = doSend@{
                        if (attachmentInputPending()) return@doSend
                        AppHaptics.perform(
                            view,
                            AppHapticConfig(hapticEnabled, hapticDurationMillis, hapticAmplitude),
                        )
                        val rawText = inputText.text
                        val shellCommand = when {
                            isShellMode -> rawText.trim()
                            rawText.startsWith("!") -> rawText.drop(1).trimStart()
                            else -> null
                        }
                        if (shellCommand != null) {
                            if (shellCommand.isBlank()) {
                                coroutineScope.launch {
                                    snackbarHostState.showSnackbar(context.getString(R.string.chat_shell_empty))
                                }
                                return@doSend
                            }
                            if (attachments.isNotEmpty()) {
                                coroutineScope.launch {
                                    snackbarHostState.showSnackbar(context.getString(R.string.chat_shell_attachments_unsupported))
                                }
                                return@doSend
                            }
                            viewModel.runShellCommand(shellCommand) { ok ->
                                if (!ok) {
                                    coroutineScope.launch {
                                        snackbarHostState.showSnackbar(context.getString(R.string.chat_shell_failed))
                                    }
                                }
                            }
                            composerDraftRevision++
                            inputText = TextFieldValue("")
                            if (isShellMode) {
                                inputMode = ChatInputMode.NORMAL.name
                            }
                            viewModel.clearConfirmedPaths()
                            viewModel.clearFileSearch()
                            viewModel.clearDraft()
                            return@doSend
                        }
                        // Build prompt parts: split text around confirmed @file mentions
                        val allParts = buildPromptParts(rawText, confirmedFilePaths, viewModel.getSessionDirectory())
                        // Add image attachments
                        val attachmentParts = attachments.map { att ->
                            PromptPart(
                                type = "file",
                                mime = att.mime,
                                url = att.dataUrl,
                                filename = att.filename
                            )
                        }
                        if (viewModel.sendMessage(allParts, attachmentParts)) {
                            composerDraftRevision++
                            inputText = TextFieldValue("")
                            attachments.clear()
                            viewModel.clearConfirmedPaths()
                            viewModel.clearFileSearch()
                            viewModel.clearDraft()
                        }
                    }
                    if (confirmBeforeSend) {
                        pendingSendAction = doSend
                        showSendConfirmDialog = true
                    } else {
                        doSend()
                    }
                },
                inputMode = if (isShellMode) ChatInputMode.SHELL else ChatInputMode.NORMAL,
                onInputModeChange = {
                    inputMode = it.name
                    if (it == ChatInputMode.SHELL) {
                        viewModel.clearFileSearch()
                    }
                },
                onStop = viewModel::abortSession,
                isSending = uiState.isSending,
                isBusy = isWorkingSessionStatus(uiState.sessionStatus) || runningTool,
                attachments = attachments,
                onAttach = { showAttachmentOptions = true },
                onPasteImage = receivePastedImage,
                importingImage = attachmentInputPending(),
                onVoiceAssistant = if (voiceAssistantAvailable && menuCapabilities.target?.isVoiceReasoning != true) {
                    {
                        viewModel.sessionMenu.contextChanged()
                        viewModel.sessionMenu.state.value.target
                            .voiceSessionLaunch(viewModel.serverId, viewModel.sessionId)?.let(onVoiceControl)
                    }
                } else null,
                onRemoveAttachment = { index ->
                    if (index in attachments.indices) {
                        attachments.removeAt(index)
                        viewModel.removeDraftAttachment(index)
                    }
                },
                onSaveAttachment = { bytes, mime, filename ->
                    requestSaveImage(bytes, mime, filename)
                },
                modelLabel = modelLabel,
                selectedProviderId = uiState.selectedProviderId,
                onModelClick = { showModelPicker = true },
                agents = uiState.agents,
                selectedAgent = uiState.selectedAgent,
                onAgentSelect = { viewModel.selectAgent(it) },
                commands = uiState.commands,
                supportsSideQuestions = viewModel.supportsV2Features,
                fileSearchResults = fileSearchResults,
                confirmedFilePaths = confirmedFilePaths,
                onFileSelected = { path ->
                    // Replace @query with @path in text
                    val cursorPos = inputText.selection.start
                    val textBefore = inputText.text.substring(0, cursorPos)
                    val atMatch = Regex("@(\\S*)$").find(textBefore)
                    if (atMatch != null) {
                        val matchStart = atMatch.range.first
                        val replacement = "@$path "
                        val newText = inputText.text.substring(0, matchStart) + replacement +
                                inputText.text.substring(cursorPos)
                        val newCursor = matchStart + replacement.length
                        inputText = TextFieldValue(
                            text = newText,
                            selection = TextRange(newCursor)
                        )
                    }
                    viewModel.confirmFilePath(path)
                    viewModel.clearFileSearch()
                },
                onSlashCommand = slashCommand@ { cmd ->
                    if (dev.minios.ocremote.data.api.isObsoleteSessionSharingCommand(cmd.name)) return@slashCommand
                    when (cmd.name) {
                        "btw" -> viewModel.openContextGeneration()
                        "new" -> {
                            // Create a new session and navigate to it
                            viewModel.createNewSession { session ->
                                if (session != null) {
                                    onNavigateToSession(session.id)
                                } else {
                                    coroutineScope.launch {
                                        snackbarHostState.showSnackbar(context.getString(R.string.chat_session_create_failed))
                                    }
                                }
                            }
                        }
                        "compact" -> {
                            viewModel.compactSession { ok ->
                                coroutineScope.launch {
                                    snackbarHostState.showSnackbar(
                                        if (ok) context.getString(R.string.chat_session_compacted) else context.getString(R.string.chat_session_compact_failed)
                                    )
                                }
                            }
                        }
                        "fork" -> viewModel.openForkPicker()
                        "undo" -> {
                            viewModel.undoMessage { ok ->
                                coroutineScope.launch {
                                    snackbarHostState.showSnackbar(
                                        if (ok) context.getString(R.string.chat_message_undone) else context.getString(R.string.chat_message_undo_failed)
                                    )
                                }
                            }
                        }
                        "redo" -> {
                            viewModel.redoMessage { ok ->
                                coroutineScope.launch {
                                    snackbarHostState.showSnackbar(
                                        if (ok) context.getString(R.string.chat_message_redone) else context.getString(R.string.chat_message_redo_failed)
                                    )
                                }
                            }
                        }
                        "rename" -> {
                            showRenameDialog = true
                        }
                        "shell" -> {
                            inputMode = ChatInputMode.SHELL.name
                        }
                        "review" -> {
                            viewModel.executeCommand("review") { ok ->
                                coroutineScope.launch {
                                    snackbarHostState.showSnackbar(
                                        if (ok) context.getString(R.string.chat_command_executed, "review") else context.getString(R.string.chat_command_failed, "review")
                                    )
                                }
                            }
                        }
                        else -> {
                            // Server command — execute via API
                            viewModel.executeCommand(cmd.name) { ok ->
                                coroutineScope.launch {
                                    snackbarHostState.showSnackbar(
                                        if (ok) context.getString(R.string.chat_command_executed, cmd.name) else context.getString(R.string.chat_command_failed, cmd.name)
                                    )
                                }
                            }
                        }
                    }
                },
                contextWindow = uiState.contextWindow,
                lastContextTokens = uiState.lastContextTokens,
                contextUsage = uiState.contextUsage,
                isServerConnected = isServerConnected,
                imeVisible = imeVisible,
                mayClearEmptyImeFocus = !tabsOverlayVisible &&
                    !showAttachmentOptions && !showModelPicker && !showSendConfirmDialog,
                dictationSessionKey = viewModel.workspaceKey,
                dictationEnabled = !tabsOverlayVisible && !showSendConfirmDialog,
                dictationToggleMode = dictationToggleMode,
                onDictationFailure = { reason ->
                    coroutineScope.launch {
                        snackbarHostState.showSnackbar(context.getString(dictationFailureMessage(reason)))
                    }
                },
                onDictationFinal = { speech ->
                    inputText = insertDictation(inputText, speech)
                    viewModel.updateDraftText(inputText.text)
                    viewModel.clearFileSearch()
                },
            )
            }
            }
            }
            }
            }
            }
            }
            }
        }
        }
    ) { padding ->
        Row(Modifier.fillMaxSize().onSizeChanged { workspaceWidthPx = it.width.coerceAtLeast(1) }) {
        Box(
            modifier = Modifier
                .weight(if (showDockedTerminal) 1f - terminalPaneFraction else 1f)
                .fillMaxSize()
                .padding(if ((isTerminalMode && isServerConnected) || (!isTerminalMode && uiState.messages.isNotEmpty())) PaddingValues(0.dp) else padding)
        ) {
            when {
                isTerminalMode && desktopTerminalControls -> DesktopTerminal(Modifier.fillMaxSize())
                isTerminalMode -> {
                    val overlayHeightDp = if (desktopExtraKeys) with(density) { terminalOverlayHeightPx.toDp() } else 0.dp

                    ModalNavigationDrawer(
                        drawerState = terminalDrawerState,
                        gesturesEnabled = true,
                        drawerContent = {
                            ModalDrawerSheet(
                                drawerContainerColor = if (isAmoled) Color.Black else MaterialTheme.colorScheme.surface,
                                drawerContentColor = MaterialTheme.colorScheme.onSurface,
                                drawerTonalElevation = 0.dp,
                                drawerShape = RoundedCornerShape(0.dp),
                                windowInsets = WindowInsets(0, 0, 0, 0),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxHeight()
                                        .widthIn(min = 240.dp, max = 320.dp)
                                ) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxHeight()
                                            .windowInsetsPadding(
                                                WindowInsets.safeDrawing.only(WindowInsetsSides.Vertical),
                                            )
                                            .padding(vertical = 8.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                     ) {
                                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Text(terminalStatus ?: stringResource(R.string.tool_terminal),
                                            Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, maxLines = 2)
                                        var terminalMenu by remember { mutableStateOf(false) }
                                        Box {
                                            IconButton(onClick = { terminalMenu = true }, modifier = Modifier.testTag("terminalOverflow")) { Icon(Lucide.EllipsisVertical, stringResource(R.string.more_options)) }
                                            AppDropdownMenu(terminalMenu, { terminalMenu = false }) {
                                                if (terminalIsPersistent) UnifiedTerminalMenuItems(persistentState, isServerConnected,
                                                    additionalApiFeatures, viewModel.terminal, dismiss = { terminalMenu = false },
                                                    onRename = { terminalRename = viewModel.terminal.renameRequest() })
                                                AppDropdownMenuItem(text = { Text(stringResource(R.string.terminal_extra_keys)) },
                                                    onClick = { terminalMenu = false; terminalExtraKeysOverride = !desktopExtraKeys })
                                                AppDropdownMenuItem(text = { Text(stringResource(R.string.terminal_zoom_reset)) },
                                                    onClick = { terminalMenu = false; viewModel.setTerminalFontSize(DEFAULT_TERMINAL_FONT_SIZE_SP) })
                                                AppDropdownMenuItem(text = { Text(stringResource(R.string.terminal_hide)) },
                                                    onClick = { terminalMenu = false; isTerminalMode = false; terminalDocked = false })
                                            }
                                        }
                                    }
                                     LazyColumn(
                                        modifier = Modifier.weight(1f),
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                        verticalArrangement = Arrangement.spacedBy(2.dp)
                                    ) {
                                        items(terminalTabs, key = { it.id }) { tab ->
                                            val selected = tab.id == activeTerminalTabId
                                            val drawerItemShape = RoundedCornerShape(12.dp)
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .clip(drawerItemShape)
                                                    .then(
                                                        if (isAmoled && selected) {
                                                            Modifier.border(
                                                                BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
                                                                drawerItemShape
                                                            )
                                                        } else Modifier
                                                    )
                                            ) {
                                                NavigationDrawerItem(
                                                    label = {
                                                        Row(
                                                            modifier = Modifier.fillMaxWidth(),
                                                            verticalAlignment = Alignment.CenterVertically,
                                                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                                                        ) {
                                                            Column(
                                                                modifier = Modifier.weight(1f),
                                                                verticalArrangement = Arrangement.spacedBy(3.dp)
                                                            ) {
                                                                Text(
                                                                    text = tab.title,
                                                                    maxLines = 1,
                                                                    overflow = TextOverflow.Ellipsis,
                                                                    style = MaterialTheme.typography.titleMedium,
                                                                    fontWeight = FontWeight.SemiBold
                                                                 )
                                                                Text(stringResource(if (tab.persistent) R.string.terminal_scope_session else R.string.terminal_scope_workspace),
                                                                    style = MaterialTheme.typography.labelSmall, maxLines = 1)
                                                                 if (tab.showConnectionStatus) {
                                                                    val statusText = stringResource(terminalTabStateLabel(tab.state))
                                                                    Surface(
                                                                        shape = RoundedCornerShape(999.dp),
                                                                        color = if (isAmoled) Color.Black else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                                                                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
                                                                    ) {
                                                                        Row(
                                                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                                                            verticalAlignment = Alignment.CenterVertically,
                                                                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                                                                        ) {
                                                                            if (tab.connectionBusy) {
                                                                                dev.minios.ocremote.ui.components.ConnectionIndicator(
                                                                                    modifier = Modifier.size(8.dp),
                                                                                    strokeWidth = 1.5.dp,
                                                                                )
                                                                            } else {
                                                                                Box(
                                                                                    modifier = Modifier
                                                                                        .size(6.dp)
                                                                                        .background(
                                                                                            MaterialTheme.colorScheme.error,
                                                                                            CircleShape,
                                                                                        )
                                                                                )
                                                                            }
                                                                            Text(
                                                                                text = statusText,
                                                                                style = MaterialTheme.typography.labelSmall,
                                                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                                                            )
                                                                        }
                                                                    }
                                                                }
                                                            }
                                                            if (tab.recoveryAction != TerminalRecoveryAction.None) {
                                                                val recoveryDescription = stringResource(
                                                                    terminalRecoveryLabel(tab.recoveryAction),
                                                                )
                                                                IconButton(
                                                                    onClick = {
                                                                        viewModel.recoverTerminalTab(tab.id) { ok ->
                                                                            if (!ok) {
                                                                                coroutineScope.launch {
                                                                                    snackbarHostState.showSnackbar(context.getString(R.string.chat_terminal_connect_failed))
                                                                                }
                                                                            }
                                                                        }
                                                                    },
                                                                    modifier = Modifier
                                                                        .size(48.dp)
                                                                        .then(
                                                                            if (isAmoled) {
                                                                                Modifier.border(
                                                                                    1.dp,
                                                                                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                                                                                    CircleShape,
                                                                                )
                                                                            } else Modifier
                                                                        ),
                                                                    colors = IconButtonDefaults.iconButtonColors(
                                                                        containerColor = if (isAmoled) {
                                                                            Color.Black
                                                                        } else {
                                                                            MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f)
                                                                        }
                                                                    )
                                                                ) {
                                                                    Icon(
                                                                        Lucide.RefreshCw,
                                                                        contentDescription = recoveryDescription,
                                                                    )
                                                                }
                                                            }
                                                            IconButton(
                                                                onClick = { requestTerminalRemoval(tab.id) },
                                                                modifier = Modifier
                                                                    .size(48.dp)
                                                                    .then(
                                                                        if (isAmoled) {
                                                                            Modifier.border(
                                                                                1.dp,
                                                                                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                                                                                CircleShape,
                                                                            )
                                                                        } else Modifier
                                                                    ),
                                                                colors = IconButtonDefaults.iconButtonColors(
                                                                    containerColor = if (isAmoled) {
                                                                        Color.Black
                                                                    } else {
                                                                        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                                                                    }
                                                                )
                                                            ) {
                                                                Icon(
                                                                    Lucide.X,
                                                                    contentDescription = stringResource(R.string.chat_terminal_close_tab),
                                                                )
                                                            }
                                                        }
                                                    },
                                                    selected = selected,
                                                    shape = drawerItemShape,
                                                    colors = NavigationDrawerItemDefaults.colors(
                                                        selectedContainerColor = if (isAmoled) {
                                                            Color.Black
                                                        } else {
                                                            MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f)
                                                        },
                                                        unselectedContainerColor = if (isAmoled) Color.Black else Color.Transparent,
                                                        selectedTextColor = MaterialTheme.colorScheme.onSurface,
                                                        unselectedTextColor = MaterialTheme.colorScheme.onSurface
                                                    ),
                                                    onClick = {
                                                        viewModel.switchTerminalTab(tab.id)
                                                        coroutineScope.launch { terminalDrawerState.close() }
                                                    },
                                                    modifier = Modifier.fillMaxWidth()
                                                )
                                            }
                                        }
                                    }

                                    HorizontalDivider()

                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 12.dp, vertical = 4.dp),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                         AppSecondaryButton(
                                            enabled = isServerConnected && !terminalBusy && !persistentState.working,
                                             onClick = ::requestNewTerminal,
                                            modifier = Modifier
                                                .weight(1f)
                                                .heightIn(min = 48.dp),
                                        ) {
                                            Icon(Lucide.Plus, contentDescription = null)
                                            Spacer(Modifier.width(6.dp))
                                            Text(stringResource(R.string.chat_terminal_new_tab))
                                        }
                                        AppSecondaryButton(
                                            onClick = {
                                                keyboardController?.show()
                                                coroutineScope.launch { terminalDrawerState.close() }
                                            },
                                            modifier = Modifier
                                                .weight(1f)
                                                .heightIn(min = 48.dp),
                                        ) {
                                            Icon(Lucide.Keyboard, contentDescription = null)
                                            Spacer(Modifier.width(6.dp))
                                            Text(stringResource(R.string.chat_terminal_keyboard))
                                        }
                                    }

                                    }

                                    if (isAmoled) {
                                        Box(
                                            modifier = Modifier
                                                .align(Alignment.CenterEnd)
                                                .fillMaxHeight()
                                                .width(1.dp)
                                                .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f))
                                        )
                                    }
                                }
                            }
                        }
                    ) {
                        Box(
                            modifier = Modifier
                                 .fillMaxSize()
                                 .testTag("terminalPhoneSurface")
                                 .background(Color.Black)
                                 .windowInsetsPadding(
                                     WindowInsets.safeDrawing.only(
                                         if (isServerConnected) {
                                             WindowInsetsSides.Vertical
                                         } else {
                                             WindowInsetsSides.Bottom
                                         },
                                     ),
                                 ),
                         ) {
                            Column(Modifier.fillMaxSize()) {
                                TerminalConnectionStatus(terminalStatus, activeTerminalTab, isServerConnected,
                                    onRecover = { id -> viewModel.recoverTerminalTab(id) { ok ->
                                        if (!ok) coroutineScope.launch { snackbarHostState.showSnackbar(context.getString(R.string.chat_terminal_connect_failed)) }
                                    } },
                                    onOpen = { coroutineScope.launch { terminalDrawerState.open() } })
                                key(activeTerminalTabId) {
                                    val renderedTerminalId = activeTerminalTabId
                                    SessionTerminalInline(
                                        emulator = viewModel.terminalEmulator,
                                        terminalVersion = terminalVersion,
                                        connected = terminalConnected,
                                        focusRequester = terminalFocusRequester,
                                        onSendInput = { if (viewModel.activeTerminalTabId.value == renderedTerminalId) sendTerminalChunk(it) },
                                        onPaste = ::pasteClipboardToTerminal,
                                        onSendRawInput = { text -> renderedTerminalId?.let { viewModel.sendTerminalTabInput(it, text) } },
                                        onInputFocusChange = { if (viewModel.activeTerminalTabId.value == renderedTerminalId) terminalInputFocused = it },
                                        onResize = { cols, rows ->
                                            renderedTerminalId?.let { viewModel.terminal.resizeTo(it, cols, rows) }
                                        },
                                        fontSizeSp = terminalFontSizeSp,
                                        onFontSizeChange = { size ->
                                            if (viewModel.activeTerminalTabId.value == renderedTerminalId) viewModel.setTerminalFontSize(size)
                                        },
                                        contentBottomPadding = overlayHeightDp,
                                        modifier = Modifier.weight(1f).fillMaxWidth(),
                                    )
                                }
                            }

                            if (showTerminalPanelHintOverlay && !terminalDrawerState.isOpen) {
                                TerminalPanelCoachmark(
                                    usesGestureNavigation = usesGestureNavigation,
                                    modifier = Modifier
                                        .align(Alignment.CenterStart)
                                        .zIndex(3f),
                                )
                            }

                            Box(
                                modifier = Modifier
                                    .align(Alignment.CenterStart)
                                    .fillMaxHeight()
                                    .padding(bottom = overlayHeightDp)
                                     .width(24.dp)
                                     .testTag("terminalDrawerEdge")
                                     .zIndex(2f)
                                    .pointerInput(terminalDrawerState) {
                                        detectTapGestures(
                                            onTap = {
                                                showTerminalPanelHintOverlay = false
                                                coroutineScope.launch { terminalDrawerState.open() }
                                            },
                                            onLongPress = {
                                                if (!terminalDrawerState.isOpen) {
                                                    showTerminalPanelHintOverlay = false
                                                    coroutineScope.launch { terminalDrawerState.open() }
                                                }
                                            }
                                        )
                                    }
                                    .pointerInput(terminalDrawerState) {
                                        var dragged = 0f
                                        val openThreshold = 32.dp.toPx()
                                        detectHorizontalDragGestures(
                                            onHorizontalDrag = { _, dragAmount ->
                                                if (terminalDrawerState.isOpen) return@detectHorizontalDragGestures
                                                dragged += dragAmount
                                                if (dragged > openThreshold) {
                                                    showTerminalPanelHintOverlay = false
                                                    coroutineScope.launch { terminalDrawerState.open() }
                                                    dragged = 0f
                                                }
                                            },
                                            onDragEnd = { dragged = 0f },
                                            onDragCancel = { dragged = 0f }
                                        )
                                    }
                            ) {
                                if (showTerminalPanelHintOverlay && !terminalDrawerState.isOpen) {
                                    TerminalPanelEdgeHighlight(modifier = Modifier.fillMaxSize())
                                }
                            }

                        if (desktopExtraKeys) TerminalKeyboardOverlay(
                            connected = terminalConnected,
                            ctrlLatched = terminalCtrlLatched,
                            altLatched = terminalAltLatched,
                            cursorApp = viewModel.terminalEmulator.cursorKeysApplicationMode,
                            onToggleDrawer = { coroutineScope.launch { terminalDrawerState.apply { if (isOpen) close() else open() } } },
                            onToggleCtrl = { terminalCtrlLatched = !terminalCtrlLatched },
                            onToggleAlt = { terminalAltLatched = !terminalAltLatched },
                            onSendInput = ::sendTerminalChunk,
                            onCtrlC = { viewModel.sendTerminalInput("\u0003") },
                            onClear = { viewModel.clearTerminalBuffer() },
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .zIndex(1f)
                                    .fillMaxWidth()
                                    .onSizeChanged { terminalOverlayHeightPx = it.height }
                            )

                        }
                    }
                }
                uiState.isLoading && uiState.messages.isEmpty() -> {
                    // Loading is shown consistently on the lower edge of the top app bar.
                }
                uiState.error != null && uiState.messages.isEmpty() -> {
                    Column(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        Icon(
                            imageVector = Lucide.TriangleAlert,
                            contentDescription = null,
                            modifier = Modifier.size(48.dp),
                            tint = MaterialTheme.colorScheme.error
                        )
                        ErrorPayloadContent(
                            text = uiState.error ?: stringResource(R.string.session_unknown_error),
                            textStyle = MaterialTheme.typography.bodyLarge,
                            textColor = MaterialTheme.colorScheme.error,
                        )
                        AppPrimaryButton(onClick = { viewModel.retryLoading() }) {
                            Text(stringResource(R.string.retry))
                        }
                    }
                }
                !uiState.sessionLoaded && uiState.messages.isEmpty() -> {
                    if (isServerConnected && !isServerConnecting) Text(
                        text = stringResource(when {
                            isServerConnecting -> R.string.home_connecting
                            isServerConnected -> R.string.loading
                            else -> R.string.session_tabs_offline
                        }),
                        modifier = Modifier.align(Alignment.Center).padding(32.dp),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                uiState.messages.isEmpty() && !uiState.isLoading && historyLoaded && isServerConnected -> {
                    Column(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.chat_empty),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                        )
                        Text(
                            text = stringResource(R.string.chat_type_message),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f)
                        )
                        if (uiState.hasOlderMessages) {
                            AppPrimaryButton(
                                onClick = { viewModel.loadOlderMessages() },
                                enabled = !uiState.isLoadingOlder,
                            ) {
                                Text(stringResource(R.string.chat_load_earlier))
                            }
                        }
                    }
                }
                else -> {
                    val messageSpacing = if (LocalCompactMessages.current) 4.dp else 12.dp
                    val chatTurns = remember(uiState.messages) { groupChatTurns(uiState.messages) }
                    if (BuildConfig.DEBUG) DisposableEffect(Unit) {
                        ChatTouchTraceWindow.attach()
                        onDispose { ChatTouchTraceWindow.detach() }
                    }
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize().then(chatWidthModifier).haze(chatHaze)
                            .nestedScroll(readingScroll).chatTouchTrace("timeline"),
                        contentPadding = PaddingValues(start = 12.dp, end = 12.dp,
                            top = padding.calculateTopPadding() + 8.dp,
                            bottom = padding.calculateBottomPadding() + 8.dp),
                        verticalArrangement = Arrangement.spacedBy(messageSpacing)
                    ) {
                        // "Load earlier messages" button at the top
                        if (uiState.hasOlderMessages) {
                            item(key = "load_older") {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 4.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    if (uiState.isLoadingOlder) {
                                        Row(
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            dev.minios.ocremote.ui.components.LoadingIndicator(
                                                modifier = Modifier.size(18.dp),
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                            Text(
                                                text = stringResource(R.string.chat_loading_earlier),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    } else {
                                        TextButton(onClick = { viewModel.loadOlderMessages() }) {
                                            Text(stringResource(R.string.chat_load_earlier))
                                        }
                                    }
                                }
                            }
                        }

                        items(
                            chatTurns,
                            key = { it.key },
                        ) { chatTurn ->
                            val chatMessage = chatTurn.messages.first()
                            // Detect compaction trigger messages (user messages with Part.Compaction)
                            val isCompactionTrigger = chatMessage.isUser && chatMessage.pendingInboxDelivery == null &&
                                chatMessage.parts.any { it is Part.Compaction }

                            // Show compact system-style divider for compaction triggers.
                            if (isCompactionTrigger) {
                                var showRevertDialog by remember { mutableStateOf(false) }

                                if (showRevertDialog) {
                                    RevertConfirmationDialog(
                                        onDismiss = { showRevertDialog = false },
                                        onConfirm = {
                                            showRevertDialog = false
                                            viewModel.revertMessage(chatMessage.message.id) { ok ->
                                                coroutineScope.launch {
                                                    snackbarHostState.showSnackbar(
                                                        if (ok) context.getString(R.string.chat_message_reverted) else context.getString(R.string.chat_message_revert_failed)
                                                    )
                                                }
                                            }
                                        },
                                    )
                                }

                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 4.dp, horizontal = 32.dp),
                                    horizontalArrangement = Arrangement.Center,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    HorizontalDivider(
                                        modifier = Modifier.weight(1f),
                                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f)
                                    )
                                    Text(
                                        text = stringResource(R.string.chat_summarized),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                                        modifier = Modifier.padding(horizontal = 12.dp)
                                    )
                                    Box(
                                        modifier = Modifier
                                            .size(48.dp)
                                            .clickable { showRevertDialog = true },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(
                                            undoIcon(),
                                            contentDescription = stringResource(R.string.chat_revert),
                                            modifier = Modifier.size(18.dp),
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                                        )
                                    }
                                    HorizontalDivider(
                                        modifier = Modifier.weight(1f),
                                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f)
                                    )
                                }
                                return@items
                            }

                            ChatMessageBubble(
                                chatMessages = chatTurn.messages,
                                onNavigateToChildSession = onNavigateToChildSession,
                                inboxOwner = viewModel.workspaceKey,
                                inboxWorking = chatMessage.message.id in inboxActions,
                                inboxConnected = isServerConnected,
                                onInboxAction = { delivery, cancel ->
                                    viewModel.updateInboxItem(chatMessage.message.id, delivery, cancel) { success ->
                                        if (!success) coroutineScope.launch {
                                            snackbarHostState.showSnackbar(context.getString(R.string.chat_inbox_action_failed))
                                        }
                                    }
                                },
                                onRevert = if (chatMessage.isUser && chatMessage.pendingInboxDelivery == null) {
                                    {
                                        val revertText = chatMessage.parts
                                            .filterIsInstance<Part.Text>()
                                            .joinToString("\n") { it.text }
                                        viewModel.revertMessage(chatMessage.message.id, revertText) { ok ->
                                            coroutineScope.launch {
                                                snackbarHostState.showSnackbar(
                                                    if (ok) context.getString(R.string.chat_message_reverted) else context.getString(R.string.chat_message_revert_failed)
                                                )
                                            }
                                        }
                                    }
                                } else null,
                                onCopyText = {
                                    val text = chatClipboardText(chatTurn.messages.asSequence().flatMap { it.parts })
                                    if (text.isNotBlank()) {
                                        clipboardManager.setText(
                                            androidx.compose.ui.text.AnnotatedString(text)
                                        )
                                        coroutineScope.launch {
                                            snackbarHostState.showSnackbar(context.getString(R.string.chat_copied_clipboard))
                                        }
                                    }
                                }
                            )
                        }

                        // Revert banner
                        if (uiState.revert != null) {
                            item(key = "revert_banner") {
                                RevertBanner(onRedo = {
                                    viewModel.redoMessage { ok ->
                                        coroutineScope.launch {
                                            snackbarHostState.showSnackbar(
                                                if (ok) context.getString(R.string.chat_messages_restored) else context.getString(R.string.chat_message_redo_failed)
                                            )
                                        }
                                    }
                                })
                            }
                        }

                        pendingInteractions.firstOrNull()?.takeIf { isServerConnected }?.let { interaction ->
                            item(key = "pending_${interaction::class.simpleName}_${interaction.sessionId}_${interaction.id}") {
                                val position = stringResource(R.string.pending_request_position, 1, pendingInteractions.size)
                                when (interaction) {
                                    is PendingInteraction.Permission -> PermissionCard(
                                        permission = interaction.request,
                                        position = position,
                                        onReply = { reply, onResult ->
                                            viewModel.replyToPermission(
                                                interaction.sessionId,
                                                interaction.id,
                                                reply,
                                            ) { success ->
                                                onResult(success)
                                                if (!success) coroutineScope.launch {
                                                    snackbarHostState.showSnackbar(
                                                        context.getString(R.string.pending_request_reply_failed),
                                                    )
                                                }
                                            }
                                        },
                                    )
                                    is PendingInteraction.Question -> if (interaction.request.questions.isEmpty()) {
                                        Card(
                                            colors = CardDefaults.cardColors(
                                                containerColor = if (isAmoledTheme()) Color.Black else MaterialTheme.colorScheme.surfaceVariant,
                                            ),
                                            border = if (isAmoledTheme()) BorderStroke(
                                                1.dp,
                                                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f),
                                            ) else null,
                                            shape = RoundedCornerShape(12.dp),
                                            modifier = Modifier.fillMaxWidth(),
                                        ) {
                                            Column(
                                                modifier = Modifier.padding(12.dp),
                                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                            ) {
                                                Row(
                                                    modifier = Modifier.fillMaxWidth(),
                                                    horizontalArrangement = Arrangement.SpaceBetween,
                                                ) {
                                                    Text(
                                                        stringResource(R.string.chat_question_label),
                                                        style = MaterialTheme.typography.titleSmall,
                                                    )
                                                    Text(position, style = MaterialTheme.typography.labelSmall)
                                                }
                                                Text(
                                                    stringResource(R.string.question_unsupported_form),
                                                    style = MaterialTheme.typography.bodySmall,
                                                )
                                                AppPrimaryButton(
                                                    onClick = { performSessionAction(SessionMenuAction.WEB) },
                                                    modifier = Modifier.align(Alignment.End),
                                                ) {
                                                    Text(stringResource(R.string.menu_open_in_web))
                                                }
                                            }
                                        }
                                    } else QuestionCard(
                                        question = interaction.request,
                                        position = position,
                                        onSubmit = { answers, onResult ->
                                            viewModel.replyToQuestion(
                                                interaction.sessionId,
                                                interaction.id,
                                                answers,
                                            ) { success ->
                                                onResult(success)
                                                if (!success) coroutineScope.launch {
                                                    snackbarHostState.showSnackbar(
                                                        context.getString(R.string.pending_request_reply_failed),
                                                    )
                                                }
                                            }
                                        },
                                        onReject = { onResult ->
                                            viewModel.rejectQuestion(interaction.sessionId, interaction.id) { success ->
                                                onResult(success)
                                                if (!success) coroutineScope.launch {
                                                    snackbarHostState.showSnackbar(
                                                        context.getString(R.string.pending_request_reply_failed),
                                                    )
                                                }
                                            }
                                        },
                                    )
                                }
                            }
                        }

                        // A stable final item lets scrollToItem clamp to the true content bottom,
                        // including spacing and padding below a tall or streaming message.
                        item(key = "conversation_bottom") {
                            Spacer(Modifier.height(4.dp))
                        }
                    }

                    // Scroll-to-bottom FAB
                    if (!isAtBottom && !autoScrollEnabled) {
                        SmallFloatingActionButton(
                            onClick = {
                                coroutineScope.launch {
                                    val lastIndex = listState.layoutInfo.totalItemsCount.coerceAtLeast(1) - 1
                                    listState.scrollToItem(lastIndex)
                                    autoScrollEnabled = true
                                }
                            },
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(bottom = padding.calculateBottomPadding() + 8.dp),
                            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                            contentColor = MaterialTheme.colorScheme.onSurface
                        ) {
                            Icon(
                                Lucide.ChevronDown,
                                contentDescription = stringResource(R.string.chat_scroll_bottom),
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }
            }
        }
        if (showDockedTerminal) {
            TerminalPaneDivider { delta ->
                    terminalPaneFraction = (terminalPaneFraction - delta / workspaceWidthPx).coerceIn(0.25f, 0.65f)
            }
            DesktopTerminal(Modifier.weight(terminalPaneFraction).fillMaxHeight().padding(top = padding.calculateTopPadding()))
        }
        }
    }

    // Model picker dialog
    if (showModelPicker) {
        ModelPickerDialog(
            providers = uiState.providers,
            selectedProviderId = uiState.selectedProviderId,
            selectedModelId = uiState.selectedModelId,
            onSelect = { providerId, modelId ->
                viewModel.selectModel(providerId, modelId)
                showModelPicker = false
            },
            onManageModels = {
                showModelPicker = false
                onManageModels()
            },
            onDismiss = { showModelPicker = false },
            selectedVariant = uiState.selectedVariant,
            onSelectVariant = viewModel::selectVariant,
        )
    }

    if (showAttachmentOptions) {
        val sheetColor = if (isAmoled) Color.Black else MaterialTheme.colorScheme.surface
        val sheetShape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
        val sheetBorderColor = MaterialTheme.colorScheme.outlineVariant
        ModalBottomSheet(
            onDismissRequest = { showAttachmentOptions = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            dragHandle = null,
            shape = sheetShape,
            containerColor = sheetColor,
            tonalElevation = 0.dp,
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(
                        if (isAmoled) {
                            Modifier.drawBehind {
                                val strokeWidth = 1.dp.toPx()
                                val edge = strokeWidth / 2
                                val radius = 28.dp.toPx()
                                val outline = Path().apply {
                                    moveTo(edge, size.height)
                                    lineTo(edge, radius)
                                    arcTo(
                                        rect = Rect(edge, edge, radius * 2 - edge, radius * 2 - edge),
                                        startAngleDegrees = 180f,
                                        sweepAngleDegrees = 90f,
                                        forceMoveTo = false,
                                    )
                                    lineTo(size.width - radius, edge)
                                    arcTo(
                                        rect = Rect(
                                            size.width - radius * 2 + edge,
                                            edge,
                                            size.width - edge,
                                            radius * 2 - edge,
                                        ),
                                        startAngleDegrees = 270f,
                                        sweepAngleDegrees = 90f,
                                        forceMoveTo = false,
                                    )
                                    lineTo(size.width - edge, size.height)
                                }
                                drawPath(
                                    path = outline,
                                    color = sheetBorderColor,
                                    style = Stroke(strokeWidth),
                                )
                            }
                        } else {
                            Modifier
                        },
                    ),
            ) {
                Column(modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(bottom = 8.dp)) {
                    Box(
                        modifier = Modifier.fillMaxWidth().height(32.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        BottomSheetDefaults.DragHandle()
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        AttachmentSourceCard(
                            icon = Lucide.Camera,
                            title = stringResource(R.string.chat_attach_camera),
                            description = stringResource(R.string.chat_attach_camera_hint),
                            onClick = {
                                showAttachmentOptions = false
                                requestCameraCapture()
                            },
                        )
                        AttachmentSourceCard(
                            icon = Lucide.Image,
                            title = stringResource(R.string.chat_attach_photo),
                            description = stringResource(R.string.chat_attach_photo_hint),
                            onClick = {
                                showAttachmentOptions = false
                                imagePickerLauncher.launch("image/*")
                            },
                        )
                        AttachmentSourceCard(
                            icon = Lucide.File,
                            mirrorIconForRtl = true,
                            title = stringResource(R.string.chat_attach_device_file),
                            description = stringResource(R.string.chat_attach_device_file_hint),
                            onClick = {
                                showAttachmentOptions = false
                                documentPickerLauncher.launch(arrayOf("*/*"))
                            },
                        )
                        AttachmentSourceCard(
                            icon = Lucide.FolderOpen,
                            title = stringResource(R.string.chat_attach_project_file),
                            description = stringResource(R.string.chat_attach_project_file_hint),
                            onClick = {
                                showAttachmentOptions = false
                                inputMode = ChatInputMode.NORMAL.name
                                val updated = if (inputText.text.isBlank()) "@" else inputText.text + " @"
                                inputText = TextFieldValue(updated, TextRange(updated.length))
                                viewModel.updateDraftText(updated)
                                viewModel.searchFilesForMention("")
                            },
                        )
                        AttachmentSourceCard(
                            icon = Lucide.MapPin,
                            title = stringResource(R.string.chat_attach_location),
                            description = stringResource(R.string.chat_attach_location_hint),
                            onClick = {
                                showAttachmentOptions = false
                                requestCurrentLocation()
                            },
                        )
                    }
                }
            }
        }
    }

    if (showSubagentContextDetails) {
        ContextUsageDialog(
            usage = uiState.contextUsage,
            contextWindow = uiState.contextWindow,
            onDismiss = { showSubagentContextDetails = false },
        )
    }

    if (showRenameDialog) {
        var renameText by remember { mutableStateOf(uiState.sessionTitle) }
        val submitRename = {
            if (showRenameDialog && renameText.isNotBlank()) {
                showRenameDialog = false
                viewModel.renameSession(renameText) { ok ->
                    coroutineScope.launch {
                        snackbarHostState.showSnackbar(
                            if (ok) context.getString(R.string.chat_session_renamed) else context.getString(R.string.chat_session_rename_failed)
                        )
                    }
                }
            }
        }
        ChatDialog(onDismiss = { showRenameDialog = false }) {
            Text(stringResource(R.string.session_rename), style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(16.dp))
            dev.minios.ocremote.ui.components.HardwareSubmitTextField(
                value = renameText,
                onValueChange = { renameText = it },
                label = { Text(stringResource(R.string.session_rename_title)) },
                submitEnabled = renameText.isNotBlank(),
                onSubmit = submitRename,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(20.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                AppSecondaryButton(onClick = { showRenameDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
                AppPrimaryButton(
                    onClick = submitRename,
                    enabled = renameText.isNotBlank()
                ) {
                    Text(stringResource(R.string.session_rename_button))
                }
            }
        }
    }

    // Send confirmation dialog
    if (showSendConfirmDialog) {
        ChatDialog(onDismiss = {
                showSendConfirmDialog = false
                pendingSendAction = null
            }) {
            Text(stringResource(R.string.settings_confirm_send_title), style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(16.dp))
            Text(stringResource(R.string.settings_confirm_send_body))
            Spacer(Modifier.height(20.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                AppSecondaryButton(onClick = {
                    showSendConfirmDialog = false
                    pendingSendAction = null
                }) {
                    Text(stringResource(R.string.cancel))
                }
                AppPrimaryButton(onClick = {
                    showSendConfirmDialog = false
                    pendingSendAction?.invoke()
                    pendingSendAction = null
                }) {
                    Text(stringResource(R.string.settings_send))
                }
            }
        }
    }
    } // CompositionLocalProvider
}

@Composable
private fun AttachmentSourceCard(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    mirrorIconForRtl: Boolean = false,
    title: String,
    description: String,
    onClick: () -> Unit,
) {
    val isAmoled = isAmoledTheme()
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = if (isAmoled) Color.Black else MaterialTheme.colorScheme.surfaceContainer,
        border = if (isAmoled) BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant) else null,
        tonalElevation = 0.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 13.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(
                shape = RoundedCornerShape(13.dp),
                color = if (isAmoled) Color.Black else MaterialTheme.colorScheme.primaryContainer,
                border = if (isAmoled) {
                    BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.72f))
                } else null,
                modifier = Modifier.size(46.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        modifier = Modifier
                            .size(23.dp)
                            .then(if (mirrorIconForRtl) Modifier.mirrorForRtl() else Modifier),
                        tint = if (isAmoled) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        },
                    )
                }
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                )
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(
                imageVector = forwardIcon(),
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
            )
        }
    }
}

@Composable
private fun ChatDialog(
    onDismiss: () -> Unit,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    AppDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(24.dp),
            content = content,
        )
    }
}

@Composable
private fun RevertConfirmationDialog(
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    ChatDialog(onDismiss = onDismiss) {
        Text(
            stringResource(R.string.chat_revert_title),
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
        )
        Spacer(Modifier.height(12.dp))
        Text(stringResource(R.string.chat_revert_message))
        Spacer(Modifier.height(12.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            AppSecondaryButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
            AppSecondaryButton(onClick = onConfirm, destructive = true) {
                Text(stringResource(R.string.chat_revert))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ModelPickerDialog(
    providers: List<ProviderInfo>,
    selectedProviderId: String?,
    selectedModelId: String?,
    onSelect: (providerId: String, modelId: String) -> Unit,
    onManageModels: () -> Unit,
    onDismiss: () -> Unit,
    showManageModels: Boolean = true,
    showModelIds: Boolean = false,
    selectedVariant: String? = null,
    onSelectVariant: ((providerId: String, modelId: String, variant: String?) -> Unit)? = null,
) {
    val isAmoled = isAmoledTheme()
    var search by rememberSaveable { mutableStateOf("") }
    val listState = rememberLazyListState()
    fun isModelFree(providerId: String, model: ProviderModel): Boolean {
        if (providerId != "opencode") return false
        val cost = model.cost ?: return true
        return cost.input == 0.0
    }

    val popularProviders = remember {
        listOf("opencode", "anthropic", "github-copilot", "openai", "google", "openrouter", "vercel")
    }
    val modelGroups = remember(providers, search) {
        val query = search.trim().lowercase()
        providers
            .filter { it.models.isNotEmpty() }
            .sortedWith(
                compareBy<ProviderInfo> {
                    popularProviders.indexOf(it.id).takeIf { index -> index >= 0 } ?: Int.MAX_VALUE
                }.thenBy { it.name.lowercase() },
            )
            .mapNotNull { provider ->
                val providerMatches = provider.name.lowercase().contains(query) || provider.id.lowercase().contains(query)
                val models = provider.models.values
                    .filter { model ->
                        query.isEmpty() || providerMatches ||
                            model.name.lowercase().contains(query) || model.id.lowercase().contains(query)
                    }
                    .sortedBy { it.name.lowercase() }
                if (models.isEmpty()) null else provider to models
            }
    }
    LaunchedEffect(modelGroups, selectedProviderId, selectedModelId) {
        if (search.isNotBlank()) return@LaunchedEffect
        var listIndex = 0
        for ((provider, models) in modelGroups) {
            val modelIndex = models.indexOfFirst { provider.id == selectedProviderId && it.id == selectedModelId }
            if (modelIndex >= 0) {
                val targetIndex = listIndex + modelIndex + 1
                if (onSelectVariant == null || listState.layoutInfo.visibleItemsInfo.none { it.index == targetIndex }) {
                    listState.scrollToItem(targetIndex)
                }
                return@LaunchedEffect
            }
            listIndex += models.size + 1
        }
    }

    AppDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.fillMaxWidth().heightIn(max = 620.dp),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp)
                .height(44.dp),
            shape = AppPickerItemShape,
            color = if (isAmoled) Color.Black else MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            Row(
                modifier = Modifier.padding(start = 12.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                Icon(
                    Lucide.Search,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                BasicTextField(
                    value = search,
                    onValueChange = { search = it },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(
                        color = MaterialTheme.colorScheme.onSurface,
                    ),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    decorationBox = { innerTextField ->
                        Box(contentAlignment = Alignment.CenterStart) {
                            if (search.isEmpty()) {
                                Text(
                                    text = stringResource(R.string.server_settings_search_placeholder),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                                )
                            }
                            innerTextField()
                        }
                    },
                )
                if (search.isNotEmpty()) {
                    IconButton(
                        onClick = { search = "" },
                        modifier = Modifier.size(34.dp),
                    ) {
                        Icon(
                            Lucide.X,
                            contentDescription = stringResource(R.string.close),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxWidth().weight(1f).padding(horizontal = 12.dp),
        ) {
            if (modelGroups.isEmpty()) {
                item(key = "empty") {
                    Text(
                        text = stringResource(R.string.server_settings_empty),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 24.dp),
                    )
                }
            } else {
                for ((index, group) in modelGroups.withIndex()) {
                    val (provider, models) = group
                    val topPad = if (index == 0) 0.dp else 12.dp

                    item(key = "provider_header_${provider.id}") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = topPad, bottom = 2.dp, start = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            ProviderIcon(
                                providerId = provider.id,
                                size = 14.dp,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                            )
                            Text(
                                text = (provider.name.ifEmpty { provider.id }).uppercase(),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                                letterSpacing = 1.sp
                            )
                        }
                    }

                    items(
                        models,
                        key = { "model_${provider.id}_${it.id}" }
                    ) { model ->
                        val isSelected = provider.id == selectedProviderId && model.id == selectedModelId
                        val modelName = model.name.ifEmpty { model.id }
                        val variants = model.variants?.keys.orEmpty()
                        val showVariant = onSelectVariant != null && variants.isNotEmpty()
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(AppPickerItemShape)
                                .background(
                                    if (isSelected) appSelectedItemColor()
                                    else Color.Transparent
                                )
                                .then(
                                    if (isSelected && isAmoled) {
                                        Modifier.border(
                                            1.dp,
                                            MaterialTheme.colorScheme.primary.copy(alpha = 0.72f),
                                            AppPickerItemShape,
                                        )
                                    } else Modifier,
                                )
                                .then(
                                    if (showVariant) Modifier else Modifier
                                        .semantics { selected = isSelected }
                                        .clickable { onSelect(provider.id, model.id) }
                                        .padding(horizontal = 16.dp, vertical = 14.dp),
                                ),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                modifier = Modifier.weight(1f).then(
                                    if (!showVariant) Modifier else Modifier
                                        .semantics { selected = isSelected }
                                        .clickable(role = Role.Button) { onSelect(provider.id, model.id) }
                                        .heightIn(min = 48.dp)
                                        .padding(start = 16.dp, end = 4.dp, top = 14.dp, bottom = 14.dp),
                                ),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = modelName,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = if (isSelected) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (showModelIds) Text("${provider.id}/${model.id}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    if (isModelFree(provider.id, model)) {
                                        Text(
                                            text = stringResource(R.string.chat_free_label),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.8f),
                                        )
                                    }
                                }
                                if (isSelected) {
                                    Icon(
                                        Lucide.Check,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                        tint = MaterialTheme.colorScheme.primary,
                                    )
                                }
                            }
                            if (showVariant && onSelectVariant != null) {
                                ModelVariantMenu(
                                    modelKey = "${provider.id}/${model.id}",
                                    modelName = modelName,
                                    variants = variants,
                                    selectedVariant = selectedVariant.takeIf { isSelected },
                                    onSelect = { onSelectVariant(provider.id, model.id, it) },
                                )
                            }
                        }
                    }
                }
            }
        }
        if (showManageModels) {
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onManageModels() }
                .padding(horizontal = 20.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                Lucide.SlidersHorizontal,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = stringResource(R.string.server_settings_models),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        }
    }
}

@Composable
private fun ModelVariantMenu(
    modelKey: String,
    modelName: String,
    variants: Set<String>,
    selectedVariant: String?,
    onSelect: (String?) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val reasoningLabel = stringResource(R.string.chat_context_reasoning)
    val defaultLabel = stringResource(R.string.chat_default_variant)
    // Some catalogs advertise "default" explicitly. Show it once, using its exact ID if advertised.
    val defaultVariant = "default".takeIf { it in variants }
    val chosenVariant = selectedVariant?.takeIf { it in variants } ?: defaultVariant
    val shownVariant = chosenVariant?.takeUnless { it == defaultVariant }
    val levelLabel = shownVariant?.replaceFirstChar { it.uppercase() } ?: defaultLabel

    Box {
        Row(
            modifier = Modifier
                .testTag("chat-model-variant:$modelKey")
                .widthIn(min = 48.dp, max = 132.dp)
                .clip(AppPickerItemShape)
                .semantics { contentDescription = "$modelName, $reasoningLabel, $levelLabel" }
                .clickable(onClickLabel = reasoningLabel, role = Role.Button) { expanded = true }
                .heightIn(min = 48.dp)
                .padding(start = 6.dp, end = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = levelLabel,
                style = MaterialTheme.typography.labelMedium,
                color = if (shownVariant != null) MaterialTheme.colorScheme.tertiary
                else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f, fill = false),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Icon(
                Lucide.ChevronDown,
                contentDescription = null,
                modifier = Modifier.size(14.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier.widthIn(min = 150.dp).appPopupBorder(),
            containerColor = appPopupContainerColor(),
        ) {
            // Keep the server's variant order after Default.
            (listOf(defaultVariant) + variants.filter { it != defaultVariant }).forEach { variant ->
                val checked = chosenVariant == variant
                val label = variant?.takeUnless { it == defaultVariant }?.replaceFirstChar { it.uppercase() }
                    ?: defaultLabel
                DropdownMenuItem(
                    text = { Text(label) },
                    onClick = {
                        expanded = false
                        onSelect(variant)
                    },
                    modifier = Modifier
                        .testTag("chat-model-variant-option:$modelKey/${variant ?: "default"}")
                        .semantics { selected = checked },
                    leadingIcon = {
                        Box(Modifier.size(18.dp)) {
                            if (checked) Icon(Lucide.Check, contentDescription = null)
                        }
                    },
                )
            }
        }
    }
}

internal fun terminalZoomFontSize(startFontSizeSp: Float, scale: Float): Float {
    return (startFontSizeSp * scale).coerceIn(6f, 20f)
}

internal fun terminalGestureIsPinch(pressedPointerCount: Int): Boolean = pressedPointerCount >= 2

@androidx.annotation.StringRes
internal fun terminalTabStateLabel(state: TerminalTabState): Int = when (state) {
    TerminalTabState.Inactive -> R.string.terminal_tab_inactive
    TerminalTabState.Starting -> R.string.chat_terminal_starting
    TerminalTabState.Connecting -> R.string.home_connecting
    TerminalTabState.Connected -> R.string.chat_terminal_connected
    TerminalTabState.Reconnecting -> R.string.chat_terminal_reconnecting
    TerminalTabState.Disconnected -> R.string.chat_terminal_disconnected
    TerminalTabState.Exited -> R.string.chat_terminal_exited
}

@androidx.annotation.StringRes
internal fun terminalRecoveryLabel(action: TerminalRecoveryAction): Int = when (action) {
    TerminalRecoveryAction.Reconnect -> R.string.chat_terminal_reconnect_tab
    TerminalRecoveryAction.Restart -> R.string.chat_terminal_restart_tab
    TerminalRecoveryAction.None -> R.string.chat_terminal_connected
}

internal fun terminalFlingScrollVelocity(pointerVelocityY: Float, minimumFlingVelocity: Float): Float {
    val scrollVelocity = -pointerVelocityY
    return if (abs(scrollVelocity) >= minimumFlingVelocity) scrollVelocity else 0f
}

internal fun terminalInputDelta(previous: String, current: String): String {
    val commonPrefixLength = previous.commonPrefixWith(current).length
    val deleted = previous.length - commonPrefixLength
    return "\u007F".repeat(deleted) + current.drop(commonPrefixLength)
}

private data class TerminalMetrics(
    val fontSizePx: Float,
    val charWidthPx: Float,
    val rowHeightPx: Int,
    val baselinePx: Float,
    val columns: Int,
    val rows: Int,
)

@Composable
internal fun SessionTerminalInline(
    emulator: TerminalEmulator,
    terminalVersion: Long,
    connected: Boolean,
    focusRequester: FocusRequester,
    onSendInput: (String) -> Unit,
    onPaste: () -> Unit,
    onSendRawInput: (String) -> Unit = onSendInput,
    desktopInput: Boolean = false,
    onInputFocusChange: (Boolean) -> Unit = {},
    viewport: TerminalViewportState? = null,
    onResize: (cols: Int, rows: Int) -> Unit,
    fontSizeSp: Float,
    onFontSizeChange: (Float) -> Unit,
    contentBottomPadding: Dp = 0.dp,
    modifier: Modifier = Modifier,
) {
    val isAmoled = isAmoledTheme()
    val context = LocalContext.current
    val keyboard = LocalSoftwareKeyboardController.current
    val baseTextToolbar = LocalTextToolbar.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val minimumTerminalFlingVelocity = remember(context) {
        android.view.ViewConfiguration.get(context).scaledMinimumFlingVelocity.toFloat()
    }
    val coroutineScope = rememberCoroutineScope()
    val terminalClipboard = LocalClipboardManager.current
    val viewportState = viewport ?: remember(emulator) { TerminalViewportState() }
    val desktopInputState = viewportState.input
    val terminalHasFocus = desktopInputState.focused && LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(terminalHasFocus, connected) { onInputFocusChange(terminalHasFocus && connected) }
    var nativeSelectionCopy by remember { mutableStateOf<(() -> Unit)?>(null) }
    var selectionEpoch by remember { mutableIntStateOf(0) }
    var pasteMenuVisible by remember { mutableStateOf(false) }
    var viewportOrigin by remember { mutableStateOf(Offset.Zero) }
    val currentTerminalConnected by rememberUpdatedState(connected)
    val currentTerminalPaste by rememberUpdatedState(onPaste)
    fun dismissTerminalSelection() {
        baseTextToolbar.hide()
        nativeSelectionCopy = null
        desktopInputState.start = null
        desktopInputState.end = null
        pasteMenuVisible = false
        selectionEpoch++
    }
    BackHandler(enabled = pasteMenuVisible) { dismissTerminalSelection() }
    var inputCapture by remember { mutableStateOf(TextFieldValue("")) }
    var sentInputCapture by remember { mutableStateOf("") }
    val terminalScrollState = viewportState.scroll
    var terminalFollowMode by viewportState.follow
    var terminalFlingJob by remember { mutableStateOf<Job?>(null) }
    var terminalLifecycleActive by remember {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { source, _ ->
            terminalLifecycleActive = source.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            if (!terminalLifecycleActive) {
                terminalFlingJob?.cancel()
                terminalFlingJob = null
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val terminalTextToolbar = remember(baseTextToolbar) {
        object : TextToolbar {
            override val status: TextToolbarStatus
                get() = baseTextToolbar.status

            override fun hide() {
                baseTextToolbar.hide()
                nativeSelectionCopy = null
                pasteMenuVisible = false
            }

            override fun showMenu(
                rect: Rect,
                onCopyRequested: (() -> Unit)?,
                onPasteRequested: (() -> Unit)?,
                onCutRequested: (() -> Unit)?,
                onSelectAllRequested: (() -> Unit)?
            ) {
                nativeSelectionCopy = onCopyRequested
                pasteMenuVisible = true
                baseTextToolbar.showMenu(
                    rect = rect,
                    onCopyRequested = onCopyRequested?.let { copy -> { copy(); dismissTerminalSelection() } },
                    onPasteRequested = if (currentTerminalConnected && terminalClipboard.hasText()) ({
                        if (currentTerminalConnected) currentTerminalPaste()
                        dismissTerminalSelection()
                    }) else null,
                    onCutRequested = null,
                    onSelectAllRequested = onSelectAllRequested
                )
            }
        }
    }

    var pinchActive by remember { mutableStateOf(false) }
    var pinchStartFontSizeSp by remember { mutableFloatStateOf(fontSizeSp) }
    var pinchPreviewFontSizeSp by remember { mutableFloatStateOf(fontSizeSp) }
    val latestFontSizeSp by rememberUpdatedState(fontSizeSp)

    LaunchedEffect(fontSizeSp, pinchActive) {
        if (!pinchActive) pinchPreviewFontSizeSp = fontSizeSp
    }
    val effectiveFontSizeSp = if (pinchActive) pinchPreviewFontSizeSp else fontSizeSp
    val terminalStyle = remember(effectiveFontSizeSp) {
        CodeTypography.copy(
            fontSize = effectiveFontSizeSp.sp,
            // Tight line spacing is required for continuous box-drawing in TUIs (mc, htop).
            lineHeight = effectiveFontSizeSp.sp,
            platformStyle = PlatformTextStyle(includeFontPadding = false)
        )
    }

    fun copyTerminalSelection() {
        val text = desktopInputState.selectedText()
        if (text.isNotEmpty()) terminalClipboard.setText(AnnotatedString(text)) else nativeSelectionCopy?.invoke()
    }
    fun scrollTerminal(delta: Float) {
        terminalFlingJob?.cancel()
        terminalScrollState.dispatchRawDelta(delta)
        terminalFollowMode = terminalScrollState.value >= terminalScrollState.maxValue - 2
    }
    DisposableEffect(Unit) { onDispose { onInputFocusChange(false) } }
    Column(
        modifier = modifier
            .background(Color.Black)
            .onFocusChanged { desktopInputState.focused = it.hasFocus }
            .onPreviewKeyEvent { event ->
                desktopInputState.key(event.nativeKeyEvent, connected, emulator.cursorKeysApplicationMode,
                    onSendInput, ::copyTerminalSelection, onPaste,
                    onZoom = { onFontSizeChange(terminalZoomFontSize(latestFontSizeSp, it)) },
                    onResetZoom = { onFontSizeChange(DEFAULT_TERMINAL_FONT_SIZE_SP) }, onScroll = ::scrollTerminal)
            }
            .focusGroup()
            .padding(horizontal = 12.dp, vertical = 10.dp)
    ) {
        TerminalKeyboardInput {
        BasicTextField(
            value = inputCapture,
            onValueChange = { next ->
                if (!connected) {
                    inputCapture = TextFieldValue("")
                    sentInputCapture = ""
                    return@BasicTextField
                }
                val delta = terminalInputDelta(sentInputCapture, next.text)
                if (delta.isNotEmpty()) {
                    if (BuildConfig.DEBUG && delta.contains('~')) {
                        Log.d(
                            "TerminalInput",
                            "IME delta='$delta' old='$sentInputCapture' now='${next.text}' " +
                                "composition=${next.composition}",
                        )
                    }
                    val mapped = delta
                        .replace("\r\n", "\r")
                        .replace('\n', '\r')
                    onSendInput(mapped)
                }
                sentInputCapture = next.text
                // Keep IME context (caps/symbol lock, composing state) stable by
                // preserving TextFieldValue instead of clearing it after each key.
                inputCapture = next.copy(selection = TextRange(next.text.length))
            },
            modifier = Modifier
                .size(1.dp)
                .focusRequester(focusRequester),
            singleLine = false,
            textStyle = terminalStyle,
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.None,
                autoCorrectEnabled = false,
                showKeyboardOnFocus = false,
                imeAction = ImeAction.Send
            ),
            keyboardActions = KeyboardActions(
                onSend = { onSendInput("\r") },
                onDone = { onSendInput("\r") },
                onGo = { onSendInput("\r") }
            )
        )
        }

        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(bottom = contentBottomPadding)
                .onGloballyPositioned { coordinates -> viewportOrigin = coordinates.localToRoot(Offset.Zero) }
                .pointerInput(terminalTextToolbar, connected) {
                    detectTapGestures(
                        onTap = {
                            if (pasteMenuVisible) dismissTerminalSelection()
                            else if (currentTerminalConnected) {
                                focusRequester.requestFocus()
                                keyboard?.show()
                            }
                        },
                    )
                }
        ) {
            val density = LocalDensity.current
            val viewportWidthPx = constraints.maxWidth
            val viewportHeightPx = constraints.maxHeight
            val terminalMetrics = remember(
                effectiveFontSizeSp,
                density.density,
                density.fontScale,
                viewportWidthPx,
                viewportHeightPx,
            ) {
                // One native Paint supplies every grid and drawing metric so resize and Canvas stay aligned.
                val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                    typeface = android.graphics.Typeface.MONOSPACE
                    textSize = with(density) { effectiveFontSizeSp.sp.toPx() }
                }
                val fm = paint.fontMetrics
                val charWidthPx = paint.measureText("X")
                val rowHeightPx = kotlin.math.ceil((fm.descent - fm.ascent).toDouble()).toInt()
                TerminalMetrics(
                    fontSizePx = paint.textSize,
                    charWidthPx = charWidthPx,
                    rowHeightPx = rowHeightPx,
                    baselinePx = -fm.ascent,
                    columns = if (viewportWidthPx > 0) {
                        (viewportWidthPx / charWidthPx).toInt().coerceAtLeast(2)
                    } else 80,
                    rows = if (viewportHeightPx > 0) {
                        (viewportHeightPx / rowHeightPx).coerceAtLeast(1)
                    } else 24,
                )
            }
            val charWidthPx = terminalMetrics.charWidthPx
            val rowHeightPx = terminalMetrics.rowHeightPx
            val termCols = terminalMetrics.columns
            val termRows = terminalMetrics.rows
            val maxScrollbackOffsetRows = remember(terminalVersion, termRows) {
                emulator.maxScrollbackOffset(termRows)
            }
            val totalRows = remember(terminalVersion) {
                emulator.totalRowsWithScrollback().coerceAtLeast(1)
            }
            val renderedOutput = remember(terminalVersion, totalRows) {
                emulator.render(
                    scrollbackOffsetRows = 0,
                    windowRows = totalRows,
                )
            }
            val renderedRuns = remember(terminalVersion, totalRows) {
                emulator.renderRuns(
                    scrollbackOffsetRows = 0,
                    windowRows = totalRows,
                )
            }
            val maxScrollPx = maxScrollbackOffsetRows * rowHeightPx
            val followThresholdPx = (rowHeightPx * 2).coerceAtLeast(1)
            val isNearBottom = terminalScrollState.value >= (maxScrollPx - followThresholdPx).coerceAtLeast(0)
            LaunchedEffect(isNearBottom) {
                if (isNearBottom) {
                    terminalFollowMode = true
                }
            }
            LaunchedEffect(maxScrollPx, terminalVersion, terminalFollowMode) {
                when {
                    terminalFollowMode -> {
                        if (terminalScrollState.value != maxScrollPx) {
                            terminalScrollState.scrollTo(maxScrollPx)
                        }
                    }
                    terminalScrollState.value > maxScrollPx -> {
                        terminalScrollState.scrollTo(maxScrollPx)
                    }
                }
            }
            val firstVisibleRow = (terminalScrollState.value / rowHeightPx)
                .coerceIn(0, maxScrollbackOffsetRows)
            val scrollbackOffsetRows = (maxScrollbackOffsetRows - firstVisibleRow).coerceAtLeast(0)
            val verticalOffsetPx = firstVisibleRow * rowHeightPx
            LaunchedEffect(termCols, termRows, connected, pinchActive) {
                if (!pinchActive && connected && viewportWidthPx > 0 && viewportHeightPx > 0) {
                    onResize(termCols, termRows)
                }
            }

            val cursorPos = remember(terminalVersion, scrollbackOffsetRows, termRows) {
                emulator.getCursorPositionInWindow(
                    scrollbackOffsetRows = scrollbackOffsetRows,
                    windowRows = termRows,
                )
            }
            var cursorBlinkOn by remember { mutableStateOf(true) }
            LaunchedEffect(terminalLifecycleActive, emulator.cursorBlinkEnabled, terminalVersion) {
                cursorBlinkOn = true
                if (terminalLifecycleActive && emulator.cursorBlinkEnabled) {
                    while (true) {
                        delay(500)
                        cursorBlinkOn = !cursorBlinkOn
                    }
                }
            }

            val accessibilityOutput = remember(terminalVersion, scrollbackOffsetRows, termRows) {
                AnnotatedString(
                    emulator.renderSelectionText(
                        scrollbackOffsetRows = scrollbackOffsetRows,
                        windowRows = termRows,
                    ),
                )
            }

            val terminalBgColor = Color.Black
            SideEffect { desktopInputState.pageHeight = viewportHeightPx.toFloat() }
            val mouseInput = terminalMouseInput(desktopInputState, emulator,
                TerminalMouseGrid(charWidthPx, rowHeightPx, termCols, termRows, firstVisibleRow, totalRows), connected,
                onFocus = { focusRequester.requestFocus(); keyboard?.hide() }, onSend = onSendRawInput,
                onScroll = ::scrollTerminal, onZoom = { onFontSizeChange(terminalZoomFontSize(latestFontSizeSp, it)) })
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("terminalViewport")
                    .semantics { text = accessibilityOutput }
                    .then(mouseInput)
                    .pointerInput(Unit) {
                        awaitEachGesture {
                            val firstDown = awaitFirstDown(requireUnconsumed = false)
                            if (firstDown.type == PointerType.Mouse) return@awaitEachGesture
                            terminalFlingJob?.cancel()
                            terminalFlingJob = null
                            val velocityTracker = VelocityTracker().apply {
                                addPosition(firstDown.uptimeMillis, firstDown.position)
                            }
                            var gestureIsPinch = false
                            var gestureScale = 1f
                            var previewFontSizeSp = latestFontSizeSp
                            var gestureContinues: Boolean
                            do {
                                val event = awaitPointerEvent()
                                event.changes.firstOrNull { it.id == firstDown.id }?.let {
                                    velocityTracker.addPosition(it.uptimeMillis, it.position)
                                }
                                val pressedPointers = event.changes.count { it.pressed }
                                if (terminalGestureIsPinch(pressedPointers)) {
                                    if (!gestureIsPinch) {
                                        gestureIsPinch = true
                                        pinchActive = true
                                        pinchStartFontSizeSp = latestFontSizeSp
                                        gestureScale = 1f
                                        previewFontSizeSp = pinchStartFontSizeSp
                                        keyboard?.hide()
                                        if (BuildConfig.DEBUG) Log.d("TerminalGesture", "Pinch started")
                                    }
                                    val zoom = event.calculateZoom()
                                    if (zoom.isFinite() && zoom > 0f) {
                                        gestureScale *= zoom
                                        previewFontSizeSp = terminalZoomFontSize(pinchStartFontSizeSp, gestureScale)
                                        pinchPreviewFontSizeSp = previewFontSizeSp
                                    }
                                    event.changes.forEach { it.consume() }
                                } else if (!gestureIsPinch && maxScrollbackOffsetRows > 0) {
                                    val pan = event.calculatePan()
                                    if (pan.y != 0f) {
                                        terminalScrollState.dispatchRawDelta(-pan.y)
                                        val nearBottomAfterPan = terminalScrollState.value >=
                                            (maxScrollPx - followThresholdPx).coerceAtLeast(0)
                                        terminalFollowMode = nearBottomAfterPan
                                        event.changes.forEach { it.consume() }
                                    }
                                }
                                gestureContinues = event.changes.any { it.pressed }
                            } while (gestureContinues)
                            if (gestureIsPinch) {
                                onFontSizeChange(previewFontSizeSp)
                                pinchActive = false
                                if (BuildConfig.DEBUG) {
                                    Log.d("TerminalGesture", "Pinch committed: ${previewFontSizeSp}sp")
                                }
                            } else if (maxScrollbackOffsetRows > 0) {
                                val flingVelocity = terminalFlingScrollVelocity(
                                    pointerVelocityY = velocityTracker.calculateVelocity().y,
                                    minimumFlingVelocity = minimumTerminalFlingVelocity,
                                )
                                if (flingVelocity != 0f) {
                                    terminalFlingJob = coroutineScope.launch {
                                        var previousValue = 0f
                                        AnimationState(
                                            initialValue = 0f,
                                            initialVelocity = flingVelocity,
                                        ).animateDecay(exponentialDecay()) {
                                            val requestedDelta = value - previousValue
                                            val consumedDelta = terminalScrollState.dispatchRawDelta(requestedDelta)
                                            previousValue = value
                                            terminalFollowMode = terminalScrollState.value >=
                                                (maxScrollPx - followThresholdPx).coerceAtLeast(0)
                                            if (abs(consumedDelta - requestedDelta) > 0.5f) {
                                                cancelAnimation()
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
            ) {
                // Canvas layer: draw each character at its exact grid position to
                // guarantee monospaced alignment for box-drawing characters.
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val nativeCanvas = drawContext.canvas.nativeCanvas

                    // Paint for background fills — no anti-aliasing for pixel-perfect
                    // row tiling (matches Termux approach).
                    val bgPaint = android.graphics.Paint().apply {
                        isAntiAlias = false
                        style = android.graphics.Paint.Style.FILL
                    }

                    // Fill the entire terminal area with the default background.
                    bgPaint.color = terminalBgColor.toArgb()
                    nativeCanvas.drawRect(0f, 0f, size.width, size.height, bgPaint)

                    val textPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                        textSize = terminalMetrics.fontSizePx
                        typeface = android.graphics.Typeface.MONOSPACE
                    }
                    val baseline = terminalMetrics.baselinePx
                    val rowH = rowHeightPx.toFloat()

                    for ((rowIdx, runs) in renderedRuns.withIndex()) {
                        val y = ((rowIdx * rowHeightPx) - verticalOffsetPx).toFloat()
                        if (y + rowH <= 0f || y >= size.height) continue
                        for (run in runs) {
                            val x = run.col * charWidthPx
                            // Draw background rectangle for the whole run.
                            // Integer row height with integer y-positions tiles exactly —
                            // no overlap needed (matches Termux).
                            if (run.bg != Color.Unspecified && run.bg != terminalBgColor) {
                                bgPaint.color = run.bg.toArgb()
                                nativeCanvas.drawRect(
                                    x, y,
                                    x + run.text.length * charWidthPx, y + rowH,
                                    bgPaint
                                )
                            }
                            // Configure paint for this run's style.
                            textPaint.color = run.fg.toArgb()
                            val typefaceStyle = when {
                                run.bold && run.italic -> android.graphics.Typeface.BOLD_ITALIC
                                run.bold -> android.graphics.Typeface.BOLD
                                run.italic -> android.graphics.Typeface.ITALIC
                                else -> android.graphics.Typeface.NORMAL
                            }
                            textPaint.typeface = android.graphics.Typeface.create(android.graphics.Typeface.MONOSPACE, typefaceStyle)
                            textPaint.isUnderlineText = run.underline
                            // Draw each character individually at its grid position.
                            val textY = y + baseline
                            for ((i, ch) in run.text.withIndex()) {
                                if (ch != ' ') {
                                    nativeCanvas.drawText(
                                        ch.toString(),
                                        x + i * charWidthPx,
                                        textY,
                                        textPaint
                                    )
                                }
                            }
                        }
                    }
                }

                val selectionStart = desktopInputState.start
                val selectionEnd = desktopInputState.end
                if (selectionStart != null && selectionEnd != null && selectionStart != selectionEnd) {
                    Canvas(Modifier.fillMaxSize()) {
                        val start = minOf(selectionStart, selectionEnd)
                        val end = maxOf(selectionStart, selectionEnd)
                        val firstRow = maxOf(start.row, firstVisibleRow)
                        val lastRow = minOf(end.row, firstVisibleRow + termRows - 1)
                        for (row in firstRow..lastRow) {
                            val from = if (row == start.row) start.column else 0
                            val to = if (row == end.row) end.column else termCols
                            drawRect(Color(0x664FC3F7),
                                topLeft = Offset(from * charWidthPx, ((row - firstVisibleRow) * rowHeightPx).toFloat()),
                                size = androidx.compose.ui.geometry.Size((to - from).coerceAtLeast(0) * charWidthPx, rowHeightPx.toFloat()))
                        }
                    }
                }

                Box(Modifier.offset { androidx.compose.ui.unit.IntOffset(desktopInputState.menuPosition.x.toInt(), desktopInputState.menuPosition.y.toInt()) }) {
                    DropdownMenu(desktopInputState.menu, { desktopInputState.menu = false }) {
                        DropdownMenuItem(text = { Text(stringResource(R.string.chat_copy)) },
                            enabled = desktopInputState.selectedText().isNotEmpty() || nativeSelectionCopy != null,
                            onClick = ::copyTerminalSelection)
                        DropdownMenuItem(text = { Text(stringResource(R.string.terminal_paste)) }, enabled = connected,
                            onClick = {
                                desktopInputState.menu = false
                                onPaste()
                                focusRequester.requestFocus()
                            })
                        DropdownMenuItem(text = { Text(stringResource(R.string.terminal_select_all)) },
                            onClick = { desktopInputState.selectAll(emulator.renderSelectionText(0, totalRows).lines()) })
                        HorizontalDivider()
                        DropdownMenuItem(text = { Text(stringResource(R.string.terminal_zoom_in)) },
                            onClick = { onFontSizeChange(terminalZoomFontSize(fontSizeSp, 1.1f)) })
                        DropdownMenuItem(text = { Text(stringResource(R.string.terminal_zoom_out)) },
                            onClick = { onFontSizeChange(terminalZoomFontSize(fontSizeSp, 1f / 1.1f)) })
                        DropdownMenuItem(text = { Text(stringResource(R.string.terminal_zoom_reset)) }, onClick = { onFontSizeChange(DEFAULT_TERMINAL_FONT_SIZE_SP) })
                    }
                }

                // Invisible text layer for native text selection (long-press copy).
                // We strip all explicit span colors so text is invisible, but the
                // Compose SelectionContainer still draws a visible selection highlight.
                val selectionOutput = remember(terminalVersion) {
                    buildAnnotatedString {
                        append(
                            emulator.renderSelectionText(
                                scrollbackOffsetRows = 0,
                                windowRows = totalRows,
                            )
                        )
                    }
                }
                // Match the selection overlay line height to the canvas row height
                // so selection handles align with the rendered text.
                val selectionLineHeight = with(LocalDensity.current) { rowHeightPx.toSp() }
                val selectionStyle = remember(fontSizeSp, selectionLineHeight) {
                    terminalStyle.copy(
                        color = Color.Transparent,
                        lineHeight = selectionLineHeight,
                    )
                }
                val selectionColors = TextSelectionColors(
                    handleColor = Color(0xFF4FC3F7),
                    backgroundColor = Color(0xFF4FC3F7).copy(alpha = 0.4f)
                )
                CompositionLocalProvider(
                    LocalTextToolbar provides terminalTextToolbar,
                    LocalTextSelectionColors provides selectionColors
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .pointerInput(terminalTextToolbar, firstVisibleRow, charWidthPx, rowHeightPx, selectionOutput) {
                                // Observe blank-cell gestures before the selection layer, which otherwise
                                // consumes them without offering an action mode. Never intercept text,
                                // scrolling, pinching, or mouse input.
                                awaitEachGesture {
                                    val down = awaitFirstDown(requireUnconsumed = false,
                                        pass = androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                                    if (down.type != PointerType.Touch) return@awaitEachGesture
                                    val row = firstVisibleRow + (down.position.y / rowHeightPx.coerceAtLeast(1)).toInt()
                                    val column = (down.position.x / charWidthPx.coerceAtLeast(1f)).toInt()
                                    val line = selectionOutput.text.lineSequence().drop(row.coerceAtLeast(0)).firstOrNull().orEmpty()
                                    if (line.getOrNull(column)?.isWhitespace() == false) return@awaitEachGesture
                                    val released = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                                        while (true) {
                                            val event = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                                            val change = event.changes.firstOrNull { it.id == down.id }
                                            if (change == null || !change.pressed || event.changes.size != 1 ||
                                                (change.position - down.position).getDistance() > viewConfiguration.touchSlop) {
                                                return@withTimeoutOrNull true
                                            }
                                        }
                                    }
                                    if (released == null) {
                                        val position = viewportOrigin + down.position
                                        do {
                                            val event = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                                            event.changes.forEach { it.consume() }
                                        } while (event.changes.any { it.pressed })
                                        // Finish the selection layer's release processing before opening
                                        // the blank-cell action mode, otherwise it immediately hides it.
                                        awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Final)
                                        terminalTextToolbar.showMenu(Rect(position.x, position.y, position.x + 1f, position.y + 1f),
                                            null, null, null, null)
                                    }
                                }
                            }
                            .verticalScroll(terminalScrollState)
                    ) {
                        key(selectionEpoch) { SelectionContainer {
                            Text(
                                text = selectionOutput,
                                style = selectionStyle,
                                softWrap = false,
                                maxLines = Int.MAX_VALUE,
                                modifier = Modifier.fillMaxWidth()
                                    .clearAndSetSemantics { }
                            )
                        } }
                    }
                }

                if (
                    connected &&
                    terminalLifecycleActive &&
                    emulator.cursorVisible &&
                    (!emulator.cursorBlinkEnabled || !terminalHasFocus || cursorBlinkOn) &&
                    cursorPos != null
                ) {
                    val cursorCol = cursorPos.second.coerceIn(0, (termCols - 1).coerceAtLeast(0))
                    val cursorRow = cursorPos.first.coerceIn(0, (termRows - 1).coerceAtLeast(0))
                    val cursorX = with(LocalDensity.current) { (cursorCol * charWidthPx).toDp() }
                    val cursorY = with(LocalDensity.current) { (cursorRow * rowHeightPx).toDp() }
                    val cursorW = with(LocalDensity.current) { charWidthPx.toDp() }
                    val cursorH = with(LocalDensity.current) { rowHeightPx.toDp() }

                    val cursorModifier = Modifier.offset(x = cursorX, y = cursorY).then(
                        when (emulator.cursorStyle) {
                            TerminalCursorStyle.BLOCK -> Modifier
                                .size(width = cursorW, height = cursorH)
                            TerminalCursorStyle.UNDERLINE -> Modifier
                                .offset(y = cursorH - 2.dp)
                                .size(width = cursorW, height = 2.dp)
                            TerminalCursorStyle.BAR -> Modifier
                                .size(width = 2.dp, height = cursorH)
                        },
                    )
                    Box(modifier = if (terminalHasFocus) cursorModifier.background(Color(0xFFD3D7CF))
                        else cursorModifier.border(1.dp, Color(0xFF888A85)))
                }
            }
        }
    }
}

@Composable
private fun TerminalPanelEdgeHighlight(
    modifier: Modifier = Modifier,
) {
    val accent = MaterialTheme.colorScheme.primary
    val clock = dev.minios.ocremote.ui.components.rememberActivityPhase(durationMillis = 2200)
    val progress = (1f - kotlin.math.cos(clock.value)) / 2f

    Box(
        modifier = modifier
            .graphicsLayer { alpha = 0.5f + progress * 0.5f }
            .background(accent.copy(alpha = 0.2f)),
    )
}

@Composable
private fun TerminalPanelCoachmark(
    usesGestureNavigation: Boolean,
    modifier: Modifier = Modifier,
) {
    val isAmoled = isAmoledTheme()
    val accent = MaterialTheme.colorScheme.primary
    val coachmarkColor = if (isAmoled) Color(0xFF242429) else MaterialTheme.colorScheme.surfaceContainerHigh
    val clock = dev.minios.ocremote.ui.components.rememberActivityPhase(durationMillis = 1800)
    val swipeProgress = clock.value / (2f * kotlin.math.PI.toFloat())
    Row(
        modifier = modifier.offset(x = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Canvas(
            modifier = Modifier
                .width(8.dp)
                .height(18.dp),
        ) {
            val path = Path().apply {
                moveTo(size.width, 0f)
                lineTo(0f, size.height / 2f)
                lineTo(size.width, size.height)
                close()
            }
            drawPath(path = path, color = coachmarkColor)
        }
        Surface(
            modifier = Modifier
                .padding(end = 28.dp)
                .widthIn(max = 260.dp),
            shape = RoundedCornerShape(12.dp),
            color = coachmarkColor,
            contentColor = MaterialTheme.colorScheme.onSurface,
            shadowElevation = if (isAmoled) 0.dp else 5.dp,
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (!usesGestureNavigation) {
                    Canvas(
                        modifier = Modifier
                            .width(34.dp)
                            .height(24.dp),
                    ) {
                        val centerY = size.height / 2f
                        val startX = 3.dp.toPx()
                        val endX = 31.dp.toPx()
                        val movingX = startX + (endX - startX) * swipeProgress
                        drawLine(
                            color = accent.copy(alpha = 0.45f),
                            start = Offset(startX, centerY),
                            end = Offset(endX, centerY),
                            strokeWidth = 2.dp.toPx(),
                        )
                        drawLine(
                            color = accent,
                            start = Offset(endX - 6.dp.toPx(), centerY - 5.dp.toPx()),
                            end = Offset(endX, centerY),
                            strokeWidth = 2.dp.toPx(),
                        )
                        drawLine(
                            color = accent,
                            start = Offset(endX - 6.dp.toPx(), centerY + 5.dp.toPx()),
                            end = Offset(endX, centerY),
                            strokeWidth = 2.dp.toPx(),
                        )
                        drawCircle(accent, radius = 3.dp.toPx(), center = Offset(movingX, centerY))
                    }
                }
                Text(
                    text = stringResource(
                        if (usesGestureNavigation) {
                            R.string.chat_terminal_panel_hint_gestures
                        } else {
                            R.string.chat_terminal_panel_hint_swipe
                        },
                    ),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TerminalKeyboardOverlay(
    connected: Boolean,
    ctrlLatched: Boolean,
    altLatched: Boolean,
    cursorApp: Boolean,
    onToggleDrawer: () -> Unit,
    onToggleCtrl: () -> Unit,
    onToggleAlt: () -> Unit,
    onSendInput: (String) -> Unit,
    onCtrlC: () -> Unit,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isAmoled = isAmoledTheme()
    // Arrow / Home / End sequences depend on DECCKM
    val arrowUp    = if (cursorApp) "\u001BOA" else "\u001B[A"
    val arrowDown  = if (cursorApp) "\u001BOB" else "\u001B[B"
    val arrowRight = if (cursorApp) "\u001BOC" else "\u001B[C"
    val arrowLeft  = if (cursorApp) "\u001BOD" else "\u001B[D"
    val home       = if (cursorApp) "\u001BOH" else "\u001B[H"
    val end        = if (cursorApp) "\u001BOF" else "\u001B[F"

    Surface(
        modifier = modifier,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
        color = if (isAmoled) Color.Black else Color(0xFF1A1A1A),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 0.dp),
        ) {
            // Row 1: matches Termux default extra keys
            TerminalKeyRow(
                isAmoled = isAmoled,
                keys = listOf(
                    TerminalKey("ESC", popupLabel = "☰", popupAction = onToggleDrawer) { onSendInput("\u001B") },
                    TerminalKey("/") { onSendInput("/") },
                    TerminalKey("-", popupLabel = "|", popupAction = { onSendInput("|") }) { onSendInput("-") },
                    TerminalKey("HOME") { onSendInput(home) },
                    TerminalKey(arrow = TerminalArrowDirection.UP, repeatable = true) { onSendInput(arrowUp) },
                    TerminalKey("END") { onSendInput(end) },
                    TerminalKey("PGUP") { onSendInput("\u001B[5~") },
                )
            )
            if (!isAmoled) {
                HorizontalDivider(thickness = 1.dp, color = Color(0xFF333333))
            }
            // Row 2: matches Termux default extra keys
            TerminalKeyRow(
                isAmoled = isAmoled,
                keys = listOf(
                    TerminalKey("\u21B9") { onSendInput("\t") },
                    TerminalKey("CTRL", active = ctrlLatched, action = onToggleCtrl),
                    TerminalKey("ALT", active = altLatched, action = onToggleAlt),
                    TerminalKey(arrow = TerminalArrowDirection.LEFT, repeatable = true) { onSendInput(arrowLeft) },
                    TerminalKey(arrow = TerminalArrowDirection.DOWN, repeatable = true) { onSendInput(arrowDown) },
                    TerminalKey(arrow = TerminalArrowDirection.RIGHT, repeatable = true) { onSendInput(arrowRight) },
                    TerminalKey("PGDN") { onSendInput("\u001B[6~") },
                )
            )
        }
    }
}

private data class TerminalKey(
    val label: String = "",
    val active: Boolean = false,
    val popupLabel: String? = null,
    val popupAction: (() -> Unit)? = null,
    val arrow: TerminalArrowDirection? = null,
    val repeatable: Boolean = false,
    val action: () -> Unit
)

private enum class TerminalArrowDirection { UP, DOWN, LEFT, RIGHT }

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TerminalKeyRow(keys: List<TerminalKey>, isAmoled: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth(),
    ) {
        keys.forEachIndexed { index, key ->
            if (index > 0 && !isAmoled) {
                // Thin vertical divider between keys
                Box(
                    Modifier
                        .width(1.dp)
                        .height(34.dp)
                        .background(Color(0xFF333333))
                )
            }
            val keyColor = when {
                isAmoled && key.active -> MaterialTheme.colorScheme.primary
                isAmoled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f)
                key.active -> Color(0xFF80CBC4)
                else -> Color(0xFFCCCCCC)
            }
            val interactionModifier = if (key.repeatable) {
                Modifier.pointerInput(key.action) {
                    detectTapGestures(
                        onPress = {
                            key.action()
                            kotlinx.coroutines.coroutineScope {
                                val repeatJob = launch {
                                    delay(400)
                                    while (true) {
                                        key.action()
                                        delay(70)
                                    }
                                }
                                try {
                                    tryAwaitRelease()
                                } finally {
                                    repeatJob.cancel()
                                }
                            }
                        },
                    )
                }
            } else {
                Modifier.combinedClickable(
                    onClick = key.action,
                    onLongClick = { key.popupAction?.invoke() },
                )
            }
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .weight(1f)
                    .height(34.dp)
                    .then(
                        when {
                            isAmoled -> Modifier.border(
                                width = 0.5.dp,
                                color = if (key.active) {
                                    MaterialTheme.colorScheme.primary.copy(alpha = 0.75f)
                                } else {
                                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                                },
                            )
                            key.active -> Modifier.background(Color(0xFF333333))
                            else -> Modifier
                        }
                    )
                    .then(interactionModifier)
            ) {
                if (key.arrow != null) {
                    TerminalArrow(key.arrow, keyColor)
                } else {
                    Text(
                        text = key.label,
                        maxLines = 1,
                        softWrap = false,
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontSize = if (key.label.length == 1) 16.sp else 14.sp,
                        ),
                        color = keyColor,
                    )
                }
            }
        }
    }
}

@Composable
private fun TerminalArrow(direction: TerminalArrowDirection, color: Color) {
    Canvas(modifier = Modifier.size(16.dp)) {
        val center = Offset(size.width / 2f, size.height / 2f)
        val shaft = 8.dp.toPx()
        val head = 5.dp.toPx()
        val stroke = 1.25.dp.toPx()
        val (start, end) = when (direction) {
            TerminalArrowDirection.UP -> Offset(center.x, center.y + shaft) to Offset(center.x, center.y - shaft)
            TerminalArrowDirection.DOWN -> Offset(center.x, center.y - shaft) to Offset(center.x, center.y + shaft)
            TerminalArrowDirection.LEFT -> Offset(center.x + shaft, center.y) to Offset(center.x - shaft, center.y)
            TerminalArrowDirection.RIGHT -> Offset(center.x - shaft, center.y) to Offset(center.x + shaft, center.y)
        }
        drawLine(color, start, end, stroke, cap = StrokeCap.Round)
        val heads = when (direction) {
            TerminalArrowDirection.UP -> listOf(Offset(end.x - head, end.y + head), Offset(end.x + head, end.y + head))
            TerminalArrowDirection.DOWN -> listOf(Offset(end.x - head, end.y - head), Offset(end.x + head, end.y - head))
            TerminalArrowDirection.LEFT -> listOf(Offset(end.x + head, end.y - head), Offset(end.x + head, end.y + head))
            TerminalArrowDirection.RIGHT -> listOf(Offset(end.x - head, end.y - head), Offset(end.x - head, end.y + head))
        }
        heads.forEach { drawLine(color, end, it, stroke, cap = StrokeCap.Round) }
    }
}

internal fun applyTerminalModifiers(input: String, ctrl: Boolean, alt: Boolean): String {
    if (input.isEmpty()) return input
    var out = input
    if (ctrl) {
        out = out.map { ch -> ctrlTransform(ch) }.joinToString("")
    }
    if (alt) {
        out = "\u001B$out"
    }
    return out
}

internal data class FnBindingResult(
    val output: String,
    val showVolumeUi: Boolean = false,
    val toggleToolbar: Boolean = false,
)

internal fun applyTermuxFnBindings(input: String, cursorApp: Boolean): FnBindingResult {
    if (input.isEmpty()) return FnBindingResult(output = "")

    val up = if (cursorApp) "\u001BOA" else "\u001B[A"
    val down = if (cursorApp) "\u001BOB" else "\u001B[B"
    val right = if (cursorApp) "\u001BOC" else "\u001B[C"
    val left = if (cursorApp) "\u001BOD" else "\u001B[D"

    val out = StringBuilder()
    var showVolumeUi = false
    var toggleToolbar = false
    for (ch in input) {
        when (ch.lowercaseChar()) {
            'w' -> out.append(up)
            'a' -> out.append(left)
            's' -> out.append(down)
            'd' -> out.append(right)

            'p' -> out.append("\u001B[5~")
            'n' -> out.append("\u001B[6~")

            't' -> out.append('\t')
            'i' -> out.append("\u001B[2~")
            'h' -> out.append('~')
            'u' -> out.append('_')
            'l' -> out.append('|')

            '1' -> out.append("\u001BOP")
            '2' -> out.append("\u001BOQ")
            '3' -> out.append("\u001BOR")
            '4' -> out.append("\u001BOS")
            '5' -> out.append("\u001B[15~")
            '6' -> out.append("\u001B[17~")
            '7' -> out.append("\u001B[18~")
            '8' -> out.append("\u001B[19~")
            '9' -> out.append("\u001B[20~")
            '0' -> out.append("\u001B[21~")

            'e' -> out.append('\u001B')
            '.' -> out.append(28.toChar()) // Ctrl+\

            'b', 'f', 'x' -> {
                out.append('\u001B')
                out.append(ch.lowercaseChar())
            }

            // Termux also handles FN+v (volume UI) and FN+q/k (toggle toolbar),
            // which are app-specific actions. We consume them with no terminal output.
            'v' -> showVolumeUi = true
            'q', 'k' -> toggleToolbar = true

            else -> Unit
        }
    }
    return FnBindingResult(
        output = out.toString(),
        showVolumeUi = showVolumeUi,
        toggleToolbar = toggleToolbar,
    )
}

internal fun ctrlTransform(ch: Char): Char {
    return when {
        ch in 'a'..'z' -> (ch.code - 96).toChar()
        ch in 'A'..'Z' -> (ch.code - 64).toChar()
        ch == ' ' || ch == '2' -> 0.toChar()
        ch == '[' || ch == '3' -> 27.toChar()
        ch == '\\' || ch == '4' -> 28.toChar()
        ch == ']' || ch == '5' -> 29.toChar()
        ch == '^' || ch == '6' -> 30.toChar()
        ch == '_' || ch == '7' || ch == '/' -> 31.toChar()
        ch == '8' -> 127.toChar()
        else -> ch
    }
}

/**
 * Determine the "status text" for a group of step parts (like WebUI).
 * E.g., "Making edits", "Running commands", "Searching codebase", "Thinking"
 */
@Composable
private fun resolveStepsStatus(stepParts: List<Part>): String {
    val toolParts = stepParts.filterIsInstance<Part.Tool>()
    val hasRunning = toolParts.any { it.state is ToolState.Running }
    if (!hasRunning && toolParts.all { it.state is ToolState.Completed || it.state is ToolState.Error }) {
        // All done — summarize
        val editCount = toolParts.count { it.tool in listOf("edit", "write", "apply_patch", "multiedit") }
        val bashCount = toolParts.count { it.tool == "bash" }
        val searchCount = toolParts.count { it.tool in listOf("glob", "grep", "read", "list", "listDirectory") }
        return when {
            editCount > 0 && bashCount == 0 && searchCount == 0 -> {
                if (editCount == 1) 
                    stringResource(R.string.chat_status_edits, editCount)
                else 
                    stringResource(R.string.chat_status_edits_plural, editCount)
            }
            bashCount > 0 && editCount == 0 && searchCount == 0 -> {
                if (bashCount == 1)
                    stringResource(R.string.chat_status_commands, bashCount)
                else
                    stringResource(R.string.chat_status_commands_plural, bashCount)
            }
            else -> {
                if (toolParts.size == 1)
                    stringResource(R.string.chat_status_steps, toolParts.size)
                else
                    stringResource(R.string.chat_status_steps_plural, toolParts.size)
            }
        }
    }
    // Currently running — describe what's happening
    val runningTool = toolParts.lastOrNull { it.state is ToolState.Running }
    return when (runningTool?.tool) {
        "edit", "write", "multiedit" -> stringResource(R.string.chat_status_making_edits)
        "bash" -> stringResource(R.string.chat_status_running_commands)
        "read", "glob", "grep", "list", "listDirectory" -> stringResource(R.string.chat_status_searching)
        "webfetch" -> stringResource(R.string.chat_status_fetching_url)
        "task" -> stringResource(R.string.chat_status_running_subagent)
        "todowrite" -> stringResource(R.string.chat_status_updating_tasks)
        else -> stringResource(R.string.chat_status_thinking)
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
internal fun ChatMessageBubble(
    chatMessages: List<ChatMessage>,
    onRevert: (() -> Unit)? = null,
    onCopyText: (() -> Unit)? = null,
    onNavigateToChildSession: (String) -> Unit = {},
    inboxOwner: String,
    inboxWorking: Boolean,
    inboxConnected: Boolean,
    onInboxAction: (PendingInboxDelivery, Boolean) -> Unit,
) {
    val chatMessage = chatMessages.last()
    val isUser = chatMessage.isUser
    val isAmoled = isAmoledTheme()
    val alignment = if (isUser) Alignment.End else Alignment.Start
    val backgroundColor = conversationBubbleColor(isUser)
    val textColor = conversationBubbleTextColor(isUser)
    val bubbleBorder = conversationBubbleBorder(isUser)
    val hapticView = LocalView.current
    val hapticOn = LocalHapticFeedbackEnabled.current

    // Separate parts into text/reasoning (shown directly) and step parts (behind toggle)
    val allParts = chatMessages.flatMap { it.parts }
    val visibleParts = if (isUser) {
        allParts.filter { part ->
            when (part) {
                is Part.Text -> part.isVisibleChatText()
                else -> true
            }
        }
    } else {
        allParts
    }

    val userMessage = chatMessage.message as? Message.User
    val assistantMessage = chatMessages.mapNotNull { it.message as? Message.Assistant }.lastOrNull()
    val assistantErrorText = chatMessages.firstNotNullOfOrNull {
        formatAssistantErrorMessage((it.message as? Message.Assistant)?.error)
    }
    val userFallbackText = userMessage?.summary?.body?.takeIf { it.isNotBlank() }
        ?: userMessage?.summary?.title?.takeIf { it.isNotBlank() }
    val userCommandLabel = if (isUser) {
        resolveUserCommandLabel(chatMessage.parts)
    } else {
        null
    }

    // Tool cards belong in the response timeline. Each card owns its own collapse state.
    val contentParts: List<Part>
    val stepParts: List<Part>
    if (!isUser) {
        contentParts = visibleParts.filter { part ->
            part is Part.Text || part is Part.Reasoning || part is Part.Patch ||
                    part is Part.File || part is Part.Permission || part is Part.Question ||
                    part is Part.Abort || part is Part.Retry || part is Part.Tool
        }
        stepParts = emptyList()
    } else {
        contentParts = visibleParts
        stepParts = emptyList()
    }

    val hasRenderableUserPart = contentParts.any(::isBubbleRenderablePart)
    val hasRenderableUserContent = !isUser || hasRenderableUserPart || userFallbackText != null || userCommandLabel != null
    val inboxDelivery = chatMessage.pendingInboxDelivery
    val hasRenderableAssistantContent = isUser ||
            contentParts.isNotEmpty() ||
            stepParts.isNotEmpty() ||
            assistantErrorText != null
    if ((!hasRenderableUserContent && inboxDelivery == null) || !hasRenderableAssistantContent) {
        return
    }

    val hasSteps = stepParts.isNotEmpty()
    val autoExpand = LocalCollapseTools.current
    var stepsExpanded by remember(autoExpand) { mutableStateOf(autoExpand) }

    // Check if any tool is currently running (show spinner)
    val hasRunningTool = stepParts.any { it is Part.Tool && it.state is ToolState.Running }
    var showRevertConfirmation by remember { mutableStateOf(false) }

    if (showRevertConfirmation && onRevert != null) {
        RevertConfirmationDialog(
            onDismiss = { showRevertConfirmation = false },
            onConfirm = {
                showRevertConfirmation = false
                onRevert()
            },
        )
    }

    val bubbleContent: @Composable (Modifier) -> Unit = { modifier ->
        ChatBubbleSurface(
            clipContent = !isUser,
            shape = conversationBubbleShape(isUser),
            color = backgroundColor,
            border = bubbleBorder,
            modifier = modifier.fillMaxWidth()
        ) {
            val compact = LocalCompactMessages.current
            Box {
                Column(
                    modifier = Modifier
                        .padding(
                            conversationBubblePadding(isUser, compact),
                        ),
                    verticalArrangement = Arrangement.spacedBy(if (isUser) 1.dp else 2.dp),
                ) {
                    // Steps toggle (like WebUI "Show/Hide steps")
                    if (hasSteps) {
                        val stepsStatus = resolveStepsStatus(stepParts)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { performHaptic(hapticView, hapticOn); stepsExpanded = !stepsExpanded }
                                .padding(vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (hasRunningTool) {
                                PulsingDotsIndicator(
                                    dotSize = 5.dp,
                                    dotSpacing = 3.dp,
                                    color = MaterialTheme.colorScheme.tertiary
                                )
                            } else {
                                Icon(
                                    imageVector = if (stepsExpanded) Lucide.ChevronUp else Lucide.ChevronDown,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                    tint = textColor.copy(alpha = 0.5f)
                                )
                            }
                            Text(
                                text = if (stepsExpanded) stringResource(R.string.chat_hide_steps) else stepsStatus,
                                style = MaterialTheme.typography.labelSmall,
                                color = textColor.copy(alpha = 0.6f)
                            )
                        }

                        // Expanded step parts
                        AnimatedVisibility(visible = stepsExpanded) {
                            Column(
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                for (part in stepParts) {
                                    PartContent(
                                        part = part,
                                        textColor = textColor,
                                        isUser = isUser,
                                        onNavigateToChildSession = onNavigateToChildSession,
                                    )
                                }
                            }
                        }
                    }

                    val contentGroups = if (isUser) {
                        listOf(contentParts)
                    } else {
                        chatMessages.map { message ->
                            message.parts.filter { part ->
                                part is Part.Text || part is Part.Reasoning || part is Part.Patch ||
                                    part is Part.File || part is Part.Permission || part is Part.Question ||
                                    part is Part.Abort || part is Part.Retry || part is Part.Tool
                            }
                        }.filter { it.isNotEmpty() }
                    }
                    var renderedContent = false
                    contentGroups.forEachIndexed { groupIndex, groupParts ->
                        val imageFiles = groupParts.filterIsInstance<Part.File>()
                            .filter { it.mime.startsWith("image/") && !it.url.isNullOrBlank() }
                        val renderableParts = groupParts.filter { part ->
                            !(part is Part.File && part.mime.startsWith("image/") && !part.url.isNullOrBlank())
                        }.filter(::isBubbleRenderablePart)
                        if (imageFiles.isNotEmpty()) {
                            ImageThumbnailRow(imageFiles = imageFiles)
                            renderedContent = true
                        }
                        renderableParts.forEach { part ->
                            PartContent(
                                part = part,
                                textColor = textColor,
                                isUser = isUser,
                                onNavigateToChildSession = onNavigateToChildSession,
                            )
                            renderedContent = true
                        }
                        if (!isUser && LocalShowTurnDividers.current && groupIndex < contentGroups.lastIndex) {
                            HorizontalDivider(
                                modifier = Modifier.padding(vertical = 4.dp),
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                            )
                        }
                    }

                    if (isUser && !renderedContent && userCommandLabel != null) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                imageVector = Lucide.MessageSquareText,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                                tint = textColor.copy(alpha = 0.7f)
                            )
                            Text(
                                text = userCommandLabel,
                                style = MaterialTheme.typography.bodyMedium,
                                color = textColor.copy(alpha = 0.85f)
                            )
                        }
                    }

                    if (!isUser && assistantErrorText != null) {
                        Surface(
                            color = if (isAmoled) Color.Black else MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.2f),
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = if (isAmoled) 0.75f else 0.35f)),
                            tonalElevation = 0.dp,
                        ) {
                            ErrorPayloadContent(
                                text = assistantErrorText,
                                textStyle = MaterialTheme.typography.bodySmall,
                                textColor = MaterialTheme.colorScheme.error,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            )
                        }
                    }

                    // If text parts are absent but server provided a summary, render it.
                    if (visibleParts.isEmpty() && isUser && userFallbackText != null) {
                        Text(
                            text = userFallbackText,
                            style = MaterialTheme.typography.bodyMedium,
                            color = textColor.copy(alpha = 0.5f)
                        )
                    }

                    if (!hasRenderableUserContent && inboxDelivery != null) {
                        Text(
                            text = stringResource(R.string.chat_inbox_pending_request),
                            style = MaterialTheme.typography.bodyMedium,
                            color = textColor,
                        )
                    }

                    MessageMetadataRow(
                        message = chatMessage.message,
                        textColor = textColor,
                        delivery = chatMessage.delivery.takeIf { inboxDelivery == null },
                        inboxStatus = inboxDelivery?.let { delivery ->
                            {
                                key(inboxOwner, chatMessage.message.id) {
                                    PendingInboxStatus(delivery, inboxWorking, inboxConnected) { onInboxAction(delivery, it) }
                                }
                            }
                        },
                        onRevert = if (isUser && onRevert != null) {
                            { showRevertConfirmation = true }
                        } else null,
                        onCopyText = onCopyText?.takeIf {
                            allParts.any { part -> part is Part.Text && part.isVisibleChatText() }
                        },
                    )
                }
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = alignment
    ) {
        bubbleContent(Modifier)
    }
}

@Composable
private fun ChatBubbleSurface(
    clipContent: Boolean,
    shape: androidx.compose.ui.graphics.Shape,
    color: Color,
    border: BorderStroke?,
    modifier: Modifier,
    content: @Composable () -> Unit,
) {
    if (clipContent) {
        Surface(modifier = modifier, shape = shape, color = color, border = border, content = content)
    } else {
        // Keep the rounded drawing separate from the hit region of a tall user message.
        // Its content and footer are already inset by conversationBubblePadding.
        val outline = if (border == null) Modifier else Modifier.border(border, shape)
        val contentColor = contentColorFor(color)
        CompositionLocalProvider(LocalContentColor provides contentColor) {
            Box(modifier.then(outline).background(color, shape), propagateMinConstraints = true) { content() }
        }
    }
}

@Composable
private fun MessageMetadataRow(
    message: Message,
    textColor: Color,
    delivery: MessageDelivery?,
    inboxStatus: (@Composable () -> Unit)?,
    onRevert: (() -> Unit)?,
    onCopyText: (() -> Unit)?,
) {
    val hapticView = LocalView.current
    val hapticOn = LocalHapticFeedbackEnabled.current
    val timestamp = remember(message.time.created) {
        val millis = if (message.time.created < 10_000_000_000L) message.time.created * 1000 else message.time.created
        java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(millis))
    }
    val agent = when (message) {
        is Message.User -> message.agent
        is Message.Assistant -> message.agent
    }
    val model = when (message) {
        is Message.User -> message.model?.modelId
        is Message.Assistant -> message.modelId
    }
    val tokenSummary = when (message) {
        is Message.User -> null
        is Message.Assistant -> message.tokens?.let { tokens ->
            val input = tokens.input + tokens.cache.read
            "↑${formatTokenCount(input)} ↓${formatTokenCount(tokens.output)}"
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth().chatTouchTrace("message-footer"),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(timestamp, style = MaterialTheme.typography.labelSmall, color = textColor.copy(alpha = 0.42f))
        inboxStatus?.invoke()
        if (delivery != null) {
            Surface(
                shape = RoundedCornerShape(5.dp),
                color = MaterialTheme.colorScheme.tertiaryContainer,
            ) {
                Text(
                    text = stringResource(
                        if (delivery == MessageDelivery.PROMOTED) R.string.chat_message_sent
                        else R.string.chat_message_queued,
                    ),
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                )
            }
        }
        if (!agent.isNullOrBlank()) {
            Surface(
                shape = RoundedCornerShape(6.dp),
                color = textColor.copy(alpha = 0.12f),
            ) {
                Text(
                    agent.replaceFirstChar { it.uppercase() },
                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                    style = MaterialTheme.typography.labelSmall,
                    color = textColor.copy(alpha = 0.68f),
                )
            }
        }
        if (!model.isNullOrBlank()) {
            Text(
                model,
                style = MaterialTheme.typography.labelSmall,
                color = textColor.copy(alpha = 0.48f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.weight(1f))
        if (tokenSummary != null) {
            Text(tokenSummary, style = MaterialTheme.typography.labelSmall, color = textColor.copy(alpha = 0.42f))
        }
        if (onRevert != null) {
            Box(
                modifier = Modifier
                    .size(20.dp)
                    .chatTouchTrace("revert")
                    .semantics { role = Role.Button }
                    .clickable {
                        chatTouchTraceLog("revert onClick")
                        performHaptic(hapticView, hapticOn)
                        onRevert()
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    undoIcon(),
                    contentDescription = stringResource(R.string.chat_revert),
                    modifier = Modifier.size(13.dp),
                    tint = textColor.copy(alpha = 0.58f),
                )
            }
        }
        if (onCopyText != null) {
            Spacer(Modifier.width(3.dp))
            Box(
                modifier = Modifier
                    .size(20.dp)
                    .chatTouchTrace("copy")
                    .semantics { role = Role.Button }
                    .clickable {
                        chatTouchTraceLog("copy onClick")
                        performHaptic(hapticView, hapticOn)
                        onCopyText()
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Lucide.Copy,
                    contentDescription = stringResource(R.string.chat_copy),
                    modifier = Modifier.size(13.dp),
                    tint = textColor.copy(alpha = 0.42f),
                )
            }
        }
    }
}

private fun isBubbleRenderablePart(part: Part): Boolean {
    return when (part) {
        is Part.Text,
        is Part.Reasoning,
        is Part.Patch,
        is Part.File,
        is Part.Permission,
        is Part.Question,
        is Part.Abort,
        is Part.Retry,
        is Part.Tool -> true
        else -> false
    }
}

@Composable
private fun resolveUserCommandLabel(parts: List<Part>): String? {
    val subtaskParts = parts.filterIsInstance<Part.Subtask>()

    val commandFromSubtask = subtaskParts
        .firstNotNullOfOrNull { it.command }
        ?.removePrefix("/")
        ?.trim()
        ?.lowercase()

    val commandFromText = parts
        .filterIsInstance<Part.Text>()
        .firstNotNullOfOrNull { textPart ->
            val text = textPart.text.trim()
            if (!text.startsWith("/")) return@firstNotNullOfOrNull null
            text.removePrefix("/").substringBefore(' ').trim().lowercase().takeIf { it.isNotBlank() }
        }

    val inferredReviewFromPrompt = subtaskParts.any { subtask ->
        val prompt = subtask.prompt.lowercase()
        val description = subtask.description?.lowercase().orEmpty()
        "review changes" in prompt || "review" in description
    }

    val command = commandFromSubtask ?: commandFromText ?: if (inferredReviewFromPrompt) "review" else null

    return when (command) {
        "review" -> stringResource(R.string.menu_review_changes)
        null -> {
            val hasNonRenderableOnly = parts.any { part ->
                part !is Part.Text &&
                        part !is Part.Reasoning &&
                        part !is Part.Patch &&
                        part !is Part.File &&
                        part !is Part.Permission &&
                        part !is Part.Question &&
                        part !is Part.Abort &&
                        part !is Part.Retry
            }
            if (hasNonRenderableOnly) stringResource(R.string.chat_tool_running_command) else null
        }
        else -> stringResource(R.string.chat_tool_running_command)
    }
}

/**
 * Banner shown when messages have been reverted.
 * Tapping restores (redo) the reverted messages.
 */
@Composable
private fun RevertBanner(onRedo: () -> Unit) {
    val hapticView = LocalView.current
    val hapticOn = LocalHapticFeedbackEnabled.current
    val isAmoled = isAmoledTheme()
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = if (isAmoled) Color.Black else MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.6f),
        border = if (isAmoled) appAmoledBorder() else null,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 4.dp)
            .semantics { role = Role.Button }
            .clickable { performHaptic(hapticView, hapticOn); onRedo() }
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                undoIcon(),
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = if (isAmoled) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onTertiaryContainer
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.chat_messages_reverted),
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (isAmoled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onTertiaryContainer
                )
                Text(
                    text = stringResource(R.string.chat_tap_restore),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isAmoled) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.7f)
                )
            }
            Icon(
                Lucide.History,
                contentDescription = stringResource(R.string.chat_restore),
                modifier = Modifier.size(20.dp),
                tint = if (isAmoled) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onTertiaryContainer
            )
        }
    }
}

@Composable
private fun PartContent(
    part: Part,
    textColor: Color,
    isUser: Boolean = false,
    onNavigateToChildSession: (String) -> Unit = {},
) {
    when (part) {
        is Part.Text -> {
            // Hide synthetic/ignored text parts (internal system content)
            if (part.isVisibleChatText()) {
                MarkdownContent(
                    markdown = part.text,
                    textColor = textColor,
                    isUser = isUser
                )
            }
        }
        is Part.Reasoning -> {
            if (part.text.isNotBlank()) {
                ReasoningBlock(part = part)
            }
        }
        is Part.Tool -> {
            val hideToolDetails = LocalHideToolDetails.current
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                // todoread parts are filtered out entirely (WebUI convention)
                if (part.tool == "todoread") {
                    // skip
                } else if (part.tool == "task" || part.tool == "subagent") {
                    TaskToolCard(tool = part, onNavigateToChildSession = onNavigateToChildSession)
                } else if (hideToolDetails) {
                    ToolCallCard(
                        tool = part,
                        detailsEnabled = false,
                        onNavigateToChildSession = onNavigateToChildSession,
                    )
                } else if (part.tool == "todowrite") {
                    TodoListCard(tool = part)
                } else {
                    when (part.tool) {
                        "edit", "multiedit" -> EditToolCard(tool = part)
                        "write" -> WriteToolCard(tool = part)
                        "apply_patch" -> ApplyPatchToolCard(tool = part)
                        "bash" -> BashToolCard(tool = part)
                        "read" -> ReadToolCard(tool = part)
                        "glob", "grep" -> SearchToolCard(tool = part)
                        else -> ToolCallCard(tool = part)
                    }
                }
                if (!hideToolDetails) {
                    val attachments = (part.state as? ToolState.Completed)?.attachments.orEmpty()
                        .mapIndexed { index, attachment ->
                            Part.File(
                                id = attachment.id.ifBlank { "${part.id}-attachment-$index" },
                                sessionId = attachment.sessionId.ifBlank { part.sessionId },
                                messageId = attachment.messageId.ifBlank { part.messageId },
                                mime = attachment.mime,
                                filename = attachment.filename,
                                url = attachment.url ?: attachment.data,
                                source = attachment.source,
                            )
                        }
                    val images = attachments.filter { it.mime.startsWith("image/") && !it.url.isNullOrBlank() }
                    if (images.isNotEmpty()) ImageThumbnailRow(images)
                    attachments.filterNot { it in images }.forEach { FileCard(it) }
                }
            }
        }
        is Part.StepStart -> {
            // Visual separator between steps (hidden - WebUI doesn't show these)
        }
        is Part.StepFinish -> {
            // Token/cost info hidden from message bubbles (WebUI convention)
        }
        is Part.Patch -> {
            PatchCard(
                patch = part,
                detailsEnabled = !LocalHideToolDetails.current,
            )
        }
        is Part.File -> {
            FileCard(file = part)
        }
        is Part.Permission -> {
            Text(
                text = stringResource(R.string.chat_permission_label, part.message),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.tertiary
            )
        }
        is Part.Question -> {
            Text(
                text = stringResource(R.string.chat_question_inline, part.question),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.tertiary
            )
        }
        is Part.Abort -> {
            Text(
                text = stringResource(R.string.chat_aborted, part.reason),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }
        is Part.Retry -> {
            Text(
                text = stringResource(R.string.chat_retry, part.attempt, part.errorMessage),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }
        // Ignore less relevant parts
        is Part.Snapshot, is Part.Subtask, is Part.Compaction,
        is Part.Agent, is Part.SessionTurn, is Part.Unknown -> { /* skip */ }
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
                annotator = dev.minios.ocremote.ui.components.rememberInteractiveMarkdownLinks(ChatMarkdownAnnotator,
                    if (isUser) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.primary,
                    allowServerFileLinks = allowServerFileLinks),
                components = components,
                imageTransformer = clickableImageTransformer,
                modifier = Modifier.fillMaxWidth()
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

@Composable
private fun ReasoningBlock(part: Part.Reasoning) {
    val expandByDefault = LocalExpandReasoning.current
    var expanded by rememberSaveable(part.id, expandByDefault) { mutableStateOf(expandByDefault) }
    val extractedTitle = extractReasoningTitle(part.text)
    val reasoningBody = if (extractedTitle != null) removeReasoningTitleLine(part.text) else part.text
    val hasReasoningBody = reasoningBody.isNotBlank()
    val reasoningTitle = extractedTitle ?: part.time?.let { time ->
        time.end?.let { end ->
            val durationMs = (end - time.start).coerceAtLeast(0)
            val duration = if (durationMs < 1000) {
                "${durationMs}ms"
            } else {
                String.format(Locale.getDefault(), "%.1fs", durationMs / 1000.0)
            }
            stringResource(R.string.chat_reasoning_complete, duration)
        }
    } ?: stringResource(R.string.chat_reasoning_active)
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .let { modifier ->
                    if (hasReasoningBody) {
                        modifier.expandableToolHeader(expanded) { expanded = !expanded }
                    } else modifier
                }
                .padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .background(MaterialTheme.colorScheme.primary, CircleShape),
            )
            Text(
                text = reasoningTitle,
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            if (hasReasoningBody) {
                Icon(
                    imageVector = if (expanded) Lucide.ChevronUp else Lucide.ChevronDown,
                    contentDescription = stringResource(if (expanded) R.string.chat_collapse else R.string.chat_expand),
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.42f),
                )
            }
        }
        AnimatedVisibility(visible = expanded && hasReasoningBody) {
            MarkdownContent(
                markdown = reasoningBody,
                textColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f),
                isUser = false,
            )
        }
    }
}

@Composable
private fun ToolCallCard(
    tool: Part.Tool,
    detailsEnabled: Boolean = true,
    onNavigateToChildSession: (String) -> Unit = {},
) {
    val isAmoled = isAmoledTheme()
    val stateColor = when (tool.state) {
        is ToolState.Pending -> MaterialTheme.colorScheme.outline
        is ToolState.Running -> MaterialTheme.colorScheme.tertiary
        is ToolState.Completed -> MaterialTheme.colorScheme.primary
        is ToolState.Error -> MaterialTheme.colorScheme.error
    }

    // Extract input args for context-specific display
    val input = when (val state = tool.state) {
        is ToolState.Pending -> state.input
        is ToolState.Running -> state.input
        is ToolState.Completed -> state.input
        is ToolState.Error -> state.input
    }

    // Resolve display info based on tool type
    val toolDisplay = resolveToolDisplay(tool.tool, tool.state, input)

    val autoExpand = LocalCollapseTools.current
    val hapticView = LocalView.current
    val hapticOn = LocalHapticFeedbackEnabled.current
    var expanded by remember(autoExpand, detailsEnabled) { mutableStateOf(detailsEnabled && autoExpand) }
    val childSessionId = if (tool.tool == "task") {
        when (val state = tool.state) {
            is ToolState.Running -> state.metadata
            is ToolState.Completed -> state.metadata
            is ToolState.Error -> state.metadata
            is ToolState.Pending -> null
        }?.get("sessionId")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
    } else {
        null
    }

    Surface(
        shape = RoundedCornerShape(8.dp),
        color = if (isAmoled) Color.Black else MaterialTheme.colorScheme.surface,
        border = if (isAmoled) BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)) else null,
        tonalElevation = if (isAmoled) 0.dp else 1.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(8.dp)) {
            // Header row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .let { mod ->
                        when {
                            !detailsEnabled && childSessionId != null -> mod.clickable {
                                performHaptic(hapticView, hapticOn)
                                onNavigateToChildSession(childSessionId)
                            }
                            detailsEnabled && (tool.state is ToolState.Completed || tool.state is ToolState.Error) -> {
                                mod.expandableToolHeader(expanded) {
                                    performHaptic(hapticView, hapticOn)
                                    expanded = !expanded
                                }
                            }
                            else -> mod
                        }
                    },
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = when (tool.state) {
                            is ToolState.Running -> Lucide.RefreshCw
                            is ToolState.Completed -> toolDisplay.icon
                            is ToolState.Error -> Lucide.CircleAlert
                            else -> Lucide.Play
                        },
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = if (tool.state is ToolState.Error) stateColor else toolDisplay.iconTint ?: stateColor
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = toolDisplay.title,
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (toolDisplay.subtitle != null) {
                            Text(
                                text = toolDisplay.subtitle,
                                style = CodeTypography.copy(fontSize = 11.sp),
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
                // Expand indicator for completed/errored tools
                if (tool.state is ToolState.Running) {
                    PulsingDotsIndicator(
                        modifier = Modifier.padding(end = 2.dp),
                        dotSize = 5.dp,
                        dotSpacing = 3.dp,
                        color = stateColor
                    )
                } else if (!detailsEnabled && childSessionId != null) {
                    Icon(
                        imageVector = forwardIcon(),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.42f),
                    )
                } else if (detailsEnabled && (tool.state is ToolState.Completed || tool.state is ToolState.Error)) {
                    Icon(
                        imageVector = if (expanded) Lucide.ChevronUp else Lucide.ChevronDown,
                        contentDescription = if (expanded) stringResource(R.string.chat_collapse) else stringResource(R.string.chat_expand),
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f)
                    )
                }
            }

            // Expandable details
            AnimatedVisibility(visible = detailsEnabled && expanded) {
                Column(
                    modifier = Modifier.padding(top = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    val output = when (val s = tool.state) {
                        is ToolState.Completed -> s.output
                        is ToolState.Error -> s.error
                        else -> ""
                    }
                    if (output.isNotBlank()) {
                        Surface(
                            shape = RoundedCornerShape(4.dp),
                            color = toolOutputContainerColor(isAmoled),
                            border = if (isAmoled) BorderStroke(1.dp, stateColor.copy(alpha = 0.6f)) else null,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = output.take(3000),
                                style = CodeTypography.copy(
                                    fontSize = 11.sp,
                                    color = if (isAmoled) MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.92f) else MaterialTheme.colorScheme.onSecondaryContainer
                                ),
                                modifier = Modifier
                                    .padding(8.dp)
                                    .codeHorizontalScroll()
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Display info for a tool call, resolved from tool name and input args.
 */
private data class ToolDisplayInfo(
    val title: String,
    val subtitle: String? = null,
    val icon: androidx.compose.ui.graphics.vector.ImageVector = Lucide.Check,
    val iconTint: Color? = null
)

/**
 * Resolve display info for a tool call based on its type and input arguments.
 * Matches WebUI tool registry behavior with human-readable titles.
 */
@Composable
private fun resolveToolDisplay(
    toolName: String,
    state: ToolState,
    input: Map<String, kotlinx.serialization.json.JsonElement>
): ToolDisplayInfo {
    // Use server-provided title if available
    val serverTitle = when (state) {
        is ToolState.Running -> state.title
        is ToolState.Completed -> state.title
        else -> null
    }

    val filePath = input["filePath"]?.jsonPrimitive?.contentOrNull
        ?: input["path"]?.jsonPrimitive?.contentOrNull
        ?: input["file"]?.jsonPrimitive?.contentOrNull
    val shortPath = filePath?.substringAfterLast('/')

    return when (toolName) {
        "read" -> {
            ToolDisplayInfo(
                title = serverTitle ?: stringResource(R.string.tool_read_file),
                subtitle = shortPath ?: filePath,
                icon = Lucide.FileText
            )
        }
        "write" -> {
            ToolDisplayInfo(
                title = serverTitle ?: stringResource(R.string.tool_write_file),
                subtitle = shortPath ?: filePath,
                icon = Lucide.NotepadText
            )
        }
        "edit" -> {
            ToolDisplayInfo(
                title = serverTitle ?: stringResource(R.string.tool_edit_file),
                subtitle = shortPath ?: filePath,
                icon = Lucide.Pencil
            )
        }
        "bash" -> {
            val command = input["command"]?.jsonPrimitive?.contentOrNull
            val shortCmd = command?.let {
                if (it.length > 60) it.take(57) + "..." else it
            }
            ToolDisplayInfo(
                title = serverTitle ?: stringResource(R.string.tool_terminal),
                subtitle = shortCmd,
                icon = Lucide.Terminal
            )
        }
        "glob" -> {
            val pattern = input["pattern"]?.jsonPrimitive?.contentOrNull
            ToolDisplayInfo(
                title = serverTitle ?: stringResource(R.string.tool_find_files),
                subtitle = pattern,
                icon = Lucide.FolderOpen
            )
        }
        "grep" -> {
            val pattern = input["pattern"]?.jsonPrimitive?.contentOrNull
            ToolDisplayInfo(
                title = serverTitle ?: stringResource(R.string.tool_search_code),
                subtitle = pattern,
                icon = Lucide.Search
            )
        }
        "list", "listDirectory" -> {
            ToolDisplayInfo(
                title = serverTitle ?: stringResource(R.string.tool_list_directory),
                subtitle = filePath,
                icon = Lucide.Folder
            )
        }
        "webfetch" -> {
            val url = input["url"]?.jsonPrimitive?.contentOrNull
            val shortUrl = url?.let {
                try { java.net.URI(it).host } catch (_: Exception) { it.take(40) }
            }
            ToolDisplayInfo(
                title = serverTitle ?: stringResource(R.string.tool_fetch_url),
                subtitle = shortUrl,
                icon = Lucide.Globe
            )
        }
        "task" -> {
            val description = input["description"]?.jsonPrimitive?.contentOrNull
            ToolDisplayInfo(
                title = serverTitle ?: stringResource(R.string.tool_sub_agent),
                subtitle = description,
                icon = Lucide.Network
            )
        }
        "todowrite" -> {
            ToolDisplayInfo(
                title = serverTitle ?: stringResource(R.string.chat_tasks_label),
                subtitle = null,
                icon = Lucide.ListChecks,
            )
        }
        "apply_patch" -> {
            ToolDisplayInfo(
                title = serverTitle ?: stringResource(R.string.tool_apply_patch),
                subtitle = shortPath,
                icon = Lucide.GitCompareArrows
            )
        }
        else -> {
            ToolDisplayInfo(
                title = serverTitle ?: toolName,
                subtitle = null,
                icon = Lucide.Wrench
            )
        }
    }
}

// ============================================================================
// Tool-specific card renderers (matching WebUI tool registry)
// ============================================================================

/**
 * Extract common tool input values.
 */
private fun extractToolInput(tool: Part.Tool): Map<String, kotlinx.serialization.json.JsonElement> {
    return when (val state = tool.state) {
        is ToolState.Pending -> state.input
        is ToolState.Running -> state.input
        is ToolState.Completed -> state.input
        is ToolState.Error -> state.input
    }
}

private fun extractToolOutput(tool: Part.Tool): String {
    return when (val s = tool.state) {
        is ToolState.Completed -> s.output
        is ToolState.Error -> s.error
        else -> ""
    }
}

@Composable
private fun ApplyPatchToolCard(tool: Part.Tool) {
    val isAmoled = isAmoledTheme()
    val input = extractToolInput(tool)
    val metadata = when (val state = tool.state) {
        is ToolState.Running -> state.metadata
        is ToolState.Completed -> state.metadata
        is ToolState.Error -> state.metadata
        is ToolState.Pending -> null
    }
    val files = metadata?.get("files")?.let { element ->
        runCatching { element.jsonArray.mapNotNull { it.jsonObject } }.getOrDefault(emptyList())
    }.orEmpty()
    val patch = metadata?.get("diff")?.jsonPrimitive?.contentOrNull
        ?: input["patchText"]?.jsonPrimitive?.contentOrNull
        ?: metadata?.get("patch")?.jsonPrimitive?.contentOrNull
        ?: input["patch"]?.jsonPrimitive?.contentOrNull
        ?: extractToolOutput(tool)
    val filePath = input["filePath"]?.jsonPrimitive?.contentOrNull
        ?: input["path"]?.jsonPrimitive?.contentOrNull
        ?: files.firstOrNull()?.get("relativePath")?.jsonPrimitive?.contentOrNull
        ?: files.firstOrNull()?.get("filePath")?.jsonPrimitive?.contentOrNull
    val stats = remember(patch, files) {
        if (files.isNotEmpty()) {
            files.sumOf { it["additions"]?.jsonPrimitive?.intOrNull ?: 0 } to
                files.sumOf { it["deletions"]?.jsonPrimitive?.intOrNull ?: 0 }
        } else {
            countUnifiedPatchChanges(patch)
        }
    }
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    val context = LocalContext.current
    val hapticView = LocalView.current
    val hapticOn = LocalHapticFeedbackEnabled.current
    val autoExpand = LocalCollapseTools.current
    var expanded by rememberSaveable(tool.id, autoExpand) { mutableStateOf(autoExpand) }
    val isRunning = tool.state is ToolState.Running
    val hasContent = patch.isNotBlank()

    Surface(
        shape = RoundedCornerShape(6.dp),
        color = if (isAmoled) Color.Black else MaterialTheme.colorScheme.surface,
        border = if (isAmoled) BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)) else null,
        tonalElevation = if (isAmoled) 0.dp else 1.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(4.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .let {
                        if (hasContent) it.expandableToolHeader(expanded) {
                            performHaptic(hapticView, hapticOn)
                            expanded = !expanded
                        } else it
                    },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Lucide.Wrench, contentDescription = null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(3.dp))
                Text(
                    text = buildString {
                        append(stringResource(R.string.tool_apply_patch))
                        filePath?.substringAfterLast('/')?.takeIf { it.isNotBlank() }?.let { append(" · ").append(it) }
                    },
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (stats.first > 0 || stats.second > 0) DiffChangesInline(stats.first, stats.second)
                if (isRunning) {
                    Spacer(Modifier.width(4.dp))
                    PulsingDotsIndicator(
                        modifier = Modifier.padding(end = 2.dp),
                        dotSize = 5.dp,
                        dotSpacing = 3.dp,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                } else if (hasContent) {
                    IconButton(
                        onClick = {
                            clipboard.setText(AnnotatedString(patch))
                            android.widget.Toast.makeText(context, R.string.chat_copied_clipboard, android.widget.Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.size(22.dp),
                    ) {
                        Icon(
                            Lucide.Copy,
                            contentDescription = stringResource(R.string.chat_copy),
                            modifier = Modifier.size(14.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.42f),
                        )
                    }
                    Icon(
                        if (expanded) Lucide.ChevronUp else Lucide.ChevronDown,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.42f),
                    )
                }
            }
            AnimatedVisibility(
                visible = expanded && hasContent,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically(),
            ) {
                UnifiedPatchView(patch)
            }
        }
    }
}

internal fun countUnifiedPatchChanges(patch: String): Pair<Int, Int> {
    var additions = 0
    var deletions = 0
    patch.lineSequence().forEach { line ->
        if (line.startsWith("+") && !line.startsWith("+++")) additions++
        if (line.startsWith("-") && !line.startsWith("---")) deletions++
    }
    return additions to deletions
}

@Composable
private fun UnifiedPatchView(patch: String) {
    val isAmoled = isAmoledTheme()
    Surface(
        shape = RoundedCornerShape(4.dp),
        color = toolOutputContainerColor(isAmoled),
        border = if (isAmoled) BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)) else null,
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 3.dp)
            .heightIn(max = (LocalConfiguration.current.screenHeightDp.dp / 2).coerceAtLeast(200.dp)),
    ) {
        SelectionContainer {
            Column(
                modifier = Modifier
                    .codeHorizontalScroll()
                    .verticalScroll(rememberScrollState())
                    .padding(4.dp),
            ) {
                patch.lineSequence().forEach { line ->
                    val added = line.startsWith("+") && !line.startsWith("+++")
                    val removed = line.startsWith("-") && !line.startsWith("---")
                    val header = line.startsWith("@@") || line.startsWith("***") || line.startsWith("---") || line.startsWith("+++")
                    Text(
                        text = line,
                        style = CodeTypography.copy(
                            color = when {
                                added -> Color(0xFF2E7D32)
                                removed -> Color(0xFFC62828)
                                header -> MaterialTheme.colorScheme.primary
                                else -> MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.75f)
                            },
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(
                                when {
                                    added -> Color(0xFF4CAF50).copy(alpha = 0.10f)
                                    removed -> Color(0xFFE53935).copy(alpha = 0.10f)
                                    else -> Color.Transparent
                                },
                            ),
                    )
                }
            }
        }
    }
}

/**
 * Edit tool card — shows file path + diff with red/green colored lines.
 * Like WebUI: trigger = "Edit" + filename + DiffChanges, content = diff view.
 */
@Composable
private fun EditToolCard(tool: Part.Tool) {
    val isAmoled = isAmoledTheme()
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    val context = LocalContext.current
    val input = extractToolInput(tool)
    val filePath = input["filePath"]?.jsonPrimitive?.contentOrNull ?: ""
    val shortPath = filePath.substringAfterLast('/')
    val dirPath = if (filePath.contains('/')) filePath.substringBeforeLast('/') else ""
    val oldString = input["oldString"]?.jsonPrimitive?.contentOrNull ?: ""
    val newString = input["newString"]?.jsonPrimitive?.contentOrNull ?: ""

    // Try to get filediff from metadata (full file before/after)
    val metadata = when (val s = tool.state) {
        is ToolState.Completed -> s.metadata
        is ToolState.Running -> s.metadata
        else -> null
    }
    val fileDiff = metadata?.get("filediff")?.jsonObject
    val authoritativePatch = fileDiff?.get("patch")?.jsonPrimitive?.contentOrNull
        ?: metadata?.get("diff")?.jsonPrimitive?.contentOrNull
    val filediffBefore = fileDiff?.get("before")?.jsonPrimitive?.contentOrNull
    val filediffAfter = fileDiff?.get("after")?.jsonPrimitive?.contentOrNull

    val diffBefore = filediffBefore ?: oldString
    val diffAfter = filediffAfter ?: newString

    // Compute additions/deletions
    val diffLines = remember(diffBefore, diffAfter) {
        computeSimpleDiff(
            if (diffBefore.isBlank()) emptyList() else diffBefore.lines(),
            if (diffAfter.isBlank()) emptyList() else diffAfter.lines(),
        )
    }
    val additions = fileDiff?.get("additions")?.jsonPrimitive?.intOrNull
        ?: authoritativePatch?.let(::countUnifiedPatchChanges)?.first
        ?: diffLines.count { it.type == DiffLineType.ADDED }
    val deletions = fileDiff?.get("deletions")?.jsonPrimitive?.intOrNull
        ?: authoritativePatch?.let(::countUnifiedPatchChanges)?.second
        ?: diffLines.count { it.type == DiffLineType.REMOVED }

    val autoExpand = LocalCollapseTools.current
    val hapticView = LocalView.current
    val hapticOn = LocalHapticFeedbackEnabled.current
    var expanded by remember(autoExpand) { mutableStateOf(autoExpand) }
    val isRunning = tool.state is ToolState.Running
    val isError = tool.state is ToolState.Error
    val hasContent = !authoritativePatch.isNullOrBlank() || diffBefore.isNotBlank() || diffAfter.isNotBlank()

    Surface(
        shape = RoundedCornerShape(6.dp),
        color = if (isAmoled) Color.Black else MaterialTheme.colorScheme.surface,
        border = if (isAmoled) BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)) else null,
        tonalElevation = if (isAmoled) 0.dp else 1.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(4.dp)) {
            // Header row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .let { mod ->
                        if (hasContent && !isRunning) mod.expandableToolHeader(expanded) {
                            performHaptic(hapticView, hapticOn)
                            expanded = !expanded
                        } else mod
                    },
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = if (isError) Lucide.CircleAlert else Lucide.Pencil,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.chat_edit_label),
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1
                        )
                        if (shortPath.isNotBlank()) {
                            Text(
                                text = shortPath,
                                style = CodeTypography.copy(fontSize = 11.sp),
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
                // Diff stats + expand indicator
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (additions > 0 || deletions > 0) {
                        DiffChangesInline(additions = additions, deletions = deletions)
                    }
                    if (isRunning) {
                        PulsingDotsIndicator(
                            modifier = Modifier.padding(end = 2.dp),
                            dotSize = 5.dp,
                            dotSpacing = 3.dp,
                            color = MaterialTheme.colorScheme.tertiary
                        )
                    } else if (hasContent) {
                        IconButton(
                            onClick = {
                                clipboard.setText(AnnotatedString("Edit: $filePath\n\n${authoritativePatch ?: diffAfter}"))
                                android.widget.Toast.makeText(context, R.string.chat_copied_clipboard, android.widget.Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier.size(22.dp),
                        ) {
                            Icon(
                                Lucide.Copy,
                                contentDescription = stringResource(R.string.chat_copy),
                                modifier = Modifier.size(14.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.42f),
                            )
                        }
                        Icon(
                            imageVector = if (expanded) Lucide.ChevronUp else Lucide.ChevronDown,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.42f)
                        )
                    }
                }
            }

            // Expanded diff view
            AnimatedVisibility(visible = expanded && hasContent) {
                Column(modifier = Modifier.padding(top = 6.dp)) {
                    if (isError) {
                        val errorText = (tool.state as ToolState.Error).error
                        Surface(
                            shape = RoundedCornerShape(4.dp),
                            color = if (isAmoled) Color.Black else MaterialTheme.colorScheme.errorContainer,
                            border = if (isAmoled) BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.7f)) else null,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            ErrorPayloadContent(
                                text = errorText,
                                textStyle = CodeTypography.copy(
                                    fontSize = 13.sp,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                ),
                                textColor = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.padding(8.dp),
                            )
                        }
                    } else {
                        if (!authoritativePatch.isNullOrBlank()) {
                            UnifiedPatchView(authoritativePatch)
                        } else {
                            DiffView(before = diffBefore, after = diffAfter)
                        }
                    }
                }
            }
        }
    }
}

/**
 * Inline diff change counts: +N -N with colors.
 */
@Composable
private fun DiffChangesInline(additions: Int, deletions: Int) {
    val addColor = Color(0xFF4CAF50)
    val delColor = Color(0xFFE53935)
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        if (additions > 0) {
            Text(
                text = "+$additions",
                style = CodeTypography.copy(fontSize = 11.sp, color = addColor)
            )
        }
        if (deletions > 0) {
            Text(
                text = "-$deletions",
                style = CodeTypography.copy(fontSize = 11.sp, color = delColor)
            )
        }
    }
}

/**
 * Unified diff view — shows old lines in red, new lines in green.
 * Simple approach: compute line-level diff between before and after.
 */
@Composable
private fun DiffView(before: String, after: String) {
    val isAmoled = isAmoledTheme()
    val addColor = Color(0xFF4CAF50)
    val delColor = Color(0xFFE53935)
    val addBg = Color(0xFF4CAF50).copy(alpha = 0.1f)
    val delBg = Color(0xFFE53935).copy(alpha = 0.1f)

    // Simple diff: show removed lines, then added lines
    // For a proper diff we'd need a diff library, but line-level comparison works for edit tools
    val beforeLines = if (before.isBlank()) emptyList() else before.lines()
    val afterLines = if (after.isBlank()) emptyList() else after.lines()

    // Compute simple LCS-based diff
    val diffLines = remember(before, after) { computeSimpleDiff(beforeLines, afterLines) }

    Surface(
        shape = RoundedCornerShape(4.dp),
        color = if (isAmoled) Color.Black else MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.3f),
        border = if (isAmoled) BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)) else null,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 400.dp)
    ) {
        Column(
            modifier = Modifier
                .codeHorizontalScroll()
                .verticalScroll(rememberScrollState())
                .padding(4.dp)
        ) {
            for (line in diffLines) {
                val (prefix, text, bgColor, fgColor) = when (line.type) {
                    DiffLineType.REMOVED -> DiffLineStyle("-", line.text, delBg, delColor)
                    DiffLineType.ADDED -> DiffLineStyle("+", line.text, addBg, addColor)
                    DiffLineType.UNCHANGED -> DiffLineStyle(" ", line.text, Color.Transparent, if (isAmoled) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f) else MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.6f))
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(bgColor)
                ) {
                    Text(
                        text = "$prefix ",
                        style = CodeTypography.copy(fontSize = 13.sp, color = fgColor),
                        modifier = Modifier.padding(start = 4.dp)
                    )
                    Text(
                        text = text,
                        style = CodeTypography.copy(fontSize = 13.sp, color = fgColor)
                    )
                }
            }
        }
    }
}

private data class DiffLineStyle(val prefix: String, val text: String, val bgColor: Color, val fgColor: Color)

private enum class DiffLineType { REMOVED, ADDED, UNCHANGED }
private data class DiffLine(val type: DiffLineType, val text: String)

/**
 * Simple diff algorithm: find common prefix/suffix lines, show removed and added lines in between.
 * Not a full LCS but good enough for typical edit tool changes.
 */
private fun computeSimpleDiff(before: List<String>, after: List<String>): List<DiffLine> {
    if (before.isEmpty() && after.isEmpty()) return emptyList()
    if (before.isEmpty()) return after.map { DiffLine(DiffLineType.ADDED, it) }
    if (after.isEmpty()) return before.map { DiffLine(DiffLineType.REMOVED, it) }

    // Find common prefix
    var commonPrefixLen = 0
    while (commonPrefixLen < before.size && commonPrefixLen < after.size &&
        before[commonPrefixLen] == after[commonPrefixLen]) {
        commonPrefixLen++
    }

    // Find common suffix (after prefix)
    var commonSuffixLen = 0
    while (commonSuffixLen < (before.size - commonPrefixLen) &&
        commonSuffixLen < (after.size - commonPrefixLen) &&
        before[before.size - 1 - commonSuffixLen] == after[after.size - 1 - commonSuffixLen]) {
        commonSuffixLen++
    }

    val result = mutableListOf<DiffLine>()

    // Show a few context lines from prefix (max 3)
    val contextLines = 3
    val prefixStart = (commonPrefixLen - contextLines).coerceAtLeast(0)
    for (i in prefixStart until commonPrefixLen) {
        result.add(DiffLine(DiffLineType.UNCHANGED, before[i]))
    }

    // Removed lines (from before, between prefix and suffix)
    for (i in commonPrefixLen until (before.size - commonSuffixLen)) {
        result.add(DiffLine(DiffLineType.REMOVED, before[i]))
    }

    // Added lines (from after, between prefix and suffix)
    for (i in commonPrefixLen until (after.size - commonSuffixLen)) {
        result.add(DiffLine(DiffLineType.ADDED, after[i]))
    }

    // Show a few context lines from suffix (max 3)
    val suffixEnd = commonSuffixLen.coerceAtMost(contextLines)
    for (i in 0 until suffixEnd) {
        result.add(DiffLine(DiffLineType.UNCHANGED, before[before.size - commonSuffixLen + i]))
    }

    return result
}

/**
 * Write tool card — shows file path + code content.
 * Like WebUI: trigger = "Write" + filename, content = code view.
 */
@Composable
private fun WriteToolCard(tool: Part.Tool) {
    val isAmoled = isAmoledTheme()
    val input = extractToolInput(tool)
    val filePath = input["filePath"]?.jsonPrimitive?.contentOrNull
        ?: input["path"]?.jsonPrimitive?.contentOrNull ?: ""
    val shortPath = filePath.substringAfterLast('/')
    val content = input["content"]?.jsonPrimitive?.contentOrNull ?: ""

    val autoExpand = LocalCollapseTools.current
    val hapticView = LocalView.current
    val hapticOn = LocalHapticFeedbackEnabled.current
    var expanded by remember(autoExpand) { mutableStateOf(autoExpand) }
    val isRunning = tool.state is ToolState.Running
    val isError = tool.state is ToolState.Error
    val hasContent = content.isNotBlank()

    Surface(
        shape = RoundedCornerShape(6.dp),
        color = if (isAmoled) Color.Black else MaterialTheme.colorScheme.surface,
        border = if (isAmoled) BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)) else null,
        tonalElevation = if (isAmoled) 0.dp else 1.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(8.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .let { mod ->
                        if (hasContent && !isRunning) mod.expandableToolHeader(expanded) {
                            performHaptic(hapticView, hapticOn)
                            expanded = !expanded
                        } else mod
                    },
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = if (isError) Lucide.CircleAlert else Lucide.NotepadText,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.chat_write_label),
                            style = MaterialTheme.typography.labelMedium
                        )
                        if (shortPath.isNotBlank()) {
                            Text(
                                text = shortPath,
                                style = CodeTypography.copy(fontSize = 11.sp),
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
                if (isRunning) {
                    PulsingDotsIndicator(
                        modifier = Modifier.padding(end = 2.dp),
                        dotSize = 5.dp,
                        dotSpacing = 3.dp,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                } else if (hasContent) {
                    Icon(
                        imageVector = if (expanded) Lucide.ChevronUp else Lucide.ChevronDown,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f)
                    )
                }
            }

            AnimatedVisibility(visible = expanded && hasContent) {
                Surface(
                    shape = RoundedCornerShape(4.dp),
                    color = toolOutputContainerColor(isAmoled),
                    border = if (isAmoled) BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)) else null,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp)
                        .heightIn(max = 400.dp)
                ) {
                    Text(
                        text = content.take(5000),
                        style = CodeTypography.copy(fontSize = 12.sp, color = if (isAmoled) MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.92f) else MaterialTheme.colorScheme.onSecondaryContainer),
                        modifier = Modifier
                            .padding(8.dp)
                            .codeHorizontalScroll()
                            .verticalScroll(rememberScrollState())
                    )
                }
            }
        }
    }
}

/**
 * Bash tool card — shows $ command + output.
 * Like WebUI: trigger = "Shell" + description, content = code block with command+output.
 */
@Composable
private fun BashToolCard(tool: Part.Tool) {
    val isAmoled = isAmoledTheme()
    val clipboardManager = androidx.compose.ui.platform.LocalClipboardManager.current
    val context = LocalContext.current
    val input = extractToolInput(tool)
    val command = input["command"]?.jsonPrimitive?.contentOrNull ?: ""
    val output = (tool.state as? ToolState.Running)
        ?.metadata
        ?.get("output")
        ?.jsonPrimitive
        ?.contentOrNull
        ?: extractToolOutput(tool)
    val cleanedOutput = output.replace(Regex("\u001B\\[[0-9;]*[a-zA-Z]"), "")
    val displayText = buildString {
        if (command.isNotBlank()) {
            append("$ $command")
        }
        if (cleanedOutput.isNotBlank()) {
            if (isNotEmpty()) append("\n\n")
            append(cleanedOutput.take(5000))
        }
    }

    val serverTitle = when (val s = tool.state) {
        is ToolState.Running -> s.title
        is ToolState.Completed -> s.title
        else -> null
    }

    val autoExpand = LocalCollapseTools.current
    val hapticView = LocalView.current
    val hapticOn = LocalHapticFeedbackEnabled.current
    var expanded by rememberSaveable(tool.id, autoExpand) { mutableStateOf(autoExpand) }
    val isRunning = tool.state is ToolState.Running
    val isError = tool.state is ToolState.Error
    val hasContent = command.isNotBlank() || output.isNotBlank()

    Surface(
        shape = RoundedCornerShape(6.dp),
        color = if (isAmoled) Color.Black else MaterialTheme.colorScheme.surface,
        border = if (isAmoled) BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)) else null,
        tonalElevation = if (isAmoled) 0.dp else 1.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(4.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .let { mod ->
                        if (hasContent) mod.expandableToolHeader(expanded) {
                            performHaptic(hapticView, hapticOn)
                            expanded = !expanded
                        } else mod
                    },
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = if (isError) Lucide.CircleAlert else Lucide.Terminal,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = serverTitle ?: stringResource(R.string.tool_shell),
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
                if (isRunning) {
                    PulsingDotsIndicator(
                        modifier = Modifier.padding(end = 2.dp),
                        dotSize = 5.dp,
                        dotSpacing = 3.dp,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                } else if (hasContent) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        if (displayText.isNotBlank()) {
                            IconButton(
                                onClick = {
                                    clipboardManager.setText(androidx.compose.ui.text.AnnotatedString(displayText))
                                    android.widget.Toast.makeText(
                                        context,
                                        context.getString(R.string.chat_copied_clipboard),
                                        android.widget.Toast.LENGTH_SHORT,
                                    ).show()
                                },
                                modifier = Modifier.size(22.dp)
                            ) {
                                Icon(
                                    imageVector = Lucide.Copy,
                                    contentDescription = stringResource(R.string.chat_copy),
                                    modifier = Modifier.size(14.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.42f)
                                )
                            }
                        }
                        Icon(
                            imageVector = if (expanded) Lucide.ChevronUp else Lucide.ChevronDown,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.42f)
                        )
                    }
                }
            }

            AnimatedVisibility(
                visible = expanded && hasContent,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically(),
            ) {
                Surface(
                    shape = RoundedCornerShape(4.dp),
                    color = toolOutputContainerColor(isAmoled),
                    border = if (isAmoled) BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)) else null,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 3.dp)
                        .heightIn(max = (LocalConfiguration.current.screenHeightDp.dp / 2).coerceAtLeast(200.dp))
                        .verticalScroll(rememberScrollState())
                ) {
                    SelectionContainer {
                        Text(
                            text = displayText,
                            style = CodeTypography.copy(color = if (isAmoled) MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.92f) else MaterialTheme.colorScheme.onSecondaryContainer),
                            modifier = Modifier
                                .padding(4.dp)
                                .codeHorizontalScroll()
                        )
                    }
                }
            }
        }
    }
}

/**
 * Read tool card — shows file path only, no expandable content (like WebUI).
 */
@Composable
private fun ReadToolCard(tool: Part.Tool) {
    val isAmoled = isAmoledTheme()
    val input = extractToolInput(tool)
    val filePath = input["filePath"]?.jsonPrimitive?.contentOrNull
        ?: input["path"]?.jsonPrimitive?.contentOrNull ?: ""
    val shortPath = filePath.substringAfterLast('/')
    val offset = input["offset"]?.jsonPrimitive?.contentOrNull
    val limit = input["limit"]?.jsonPrimitive?.contentOrNull

    val serverTitle = when (val s = tool.state) {
        is ToolState.Running -> s.title
        is ToolState.Completed -> s.title
        else -> null
    }

    val isRunning = tool.state is ToolState.Running
    val isError = tool.state is ToolState.Error
    val output = extractToolOutput(tool)
    val autoExpand = LocalCollapseTools.current
    val hapticView = LocalView.current
    val hapticOn = LocalHapticFeedbackEnabled.current
    var expanded by rememberSaveable(tool.id, autoExpand) { mutableStateOf(autoExpand) }
    val hasContent = output.isNotBlank()

    // Build args string like WebUI: [offset=N, limit=N]
    val args = buildList {
        offset?.let { add("offset=$it") }
        limit?.let { add("limit=$it") }
    }.takeIf { it.isNotEmpty() }?.joinToString(", ", "[", "]")

    Surface(
        shape = RoundedCornerShape(6.dp),
        color = if (isAmoled) Color.Black else MaterialTheme.colorScheme.surface,
        border = if (isAmoled) BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)) else null,
        tonalElevation = if (isAmoled) 0.dp else 1.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(4.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .let {
                        if (hasContent) it.expandableToolHeader(expanded) {
                            performHaptic(hapticView, hapticOn)
                            expanded = !expanded
                        } else it
                    },
                horizontalArrangement = Arrangement.spacedBy(3.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = if (isError) Lucide.CircleAlert else Lucide.FileText,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = serverTitle ?: stringResource(R.string.tool_read),
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (shortPath.isNotBlank()) {
                            Text(
                                text = shortPath,
                                style = CodeTypography.copy(fontSize = 11.sp),
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (args != null) {
                            Text(
                                text = args,
                                style = CodeTypography.copy(fontSize = 10.sp),
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f),
                                maxLines = 1
                            )
                        }
                    }
                }
                if (isRunning) {
                    PulsingDotsIndicator(
                        modifier = Modifier.padding(end = 2.dp),
                        dotSize = 5.dp,
                        dotSpacing = 3.dp,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                } else if (hasContent) {
                    Icon(
                        if (expanded) Lucide.ChevronUp else Lucide.ChevronDown,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.42f),
                    )
                }
            }
            AnimatedVisibility(
                visible = expanded && hasContent,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically(),
            ) {
                Surface(
                    shape = RoundedCornerShape(4.dp),
                    color = toolOutputContainerColor(isAmoled),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 3.dp)
                        .heightIn(max = (LocalConfiguration.current.screenHeightDp.dp / 2).coerceAtLeast(200.dp))
                        .verticalScroll(rememberScrollState()),
                ) {
                    SelectionContainer {
                        Text(
                            text = output,
                            style = CodeTypography.copy(fontSize = 11.sp),
                            modifier = Modifier.padding(4.dp).codeHorizontalScroll(),
                        )
                    }
                }
            }
        }
    }
}

/**
 * Search tool card (glob/grep) — shows pattern + expandable output.
 * Like WebUI: trigger = "Glob"/"Grep" + directory + [pattern=...], content = markdown output.
 */
@Composable
private fun SearchToolCard(tool: Part.Tool) {
    val isAmoled = isAmoledTheme()
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    val context = LocalContext.current
    val input = extractToolInput(tool)
    val pattern = input["pattern"]?.jsonPrimitive?.contentOrNull
    val include = input["include"]?.jsonPrimitive?.contentOrNull
    val dirPath = input["path"]?.jsonPrimitive?.contentOrNull
    val output = extractToolOutput(tool)

    val serverTitle = when (val s = tool.state) {
        is ToolState.Running -> s.title
        is ToolState.Completed -> s.title
        else -> null
    }

    val label = when (tool.tool) {
        "glob" -> serverTitle ?: stringResource(R.string.tool_find_files)
        "grep" -> serverTitle ?: stringResource(R.string.tool_search_code)
        else -> serverTitle ?: tool.tool
    }
    val title = pattern?.takeIf { it.isNotBlank() }?.let {
        "$label · ${if (it.length > 40) it.take(37) + "..." else it}"
    } ?: label

    val autoExpand = LocalCollapseTools.current
    val hapticView = LocalView.current
    val hapticOn = LocalHapticFeedbackEnabled.current
    var expanded by rememberSaveable(tool.id, autoExpand) { mutableStateOf(autoExpand) }
    val isRunning = tool.state is ToolState.Running
    val hasOutput = output.isNotBlank()
    val hasContent = hasOutput || pattern != null || !dirPath.isNullOrBlank() || include != null

    Surface(
        shape = RoundedCornerShape(6.dp),
        color = if (isAmoled) Color.Black else MaterialTheme.colorScheme.surface,
        border = if (isAmoled) BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)) else null,
        tonalElevation = if (isAmoled) 0.dp else 1.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(4.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .let { mod ->
                        if (hasContent) mod.expandableToolHeader(expanded) {
                            performHaptic(hapticView, hapticOn)
                            expanded = !expanded
                        } else mod
                    },
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Lucide.Search,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = title,
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
                if (isRunning) {
                    PulsingDotsIndicator(
                        modifier = Modifier.padding(end = 2.dp),
                        dotSize = 5.dp,
                        dotSpacing = 3.dp,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                } else if (hasContent) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(
                            onClick = {
                                clipboard.setText(AnnotatedString(if (hasOutput) output else title))
                                android.widget.Toast.makeText(context, R.string.chat_copied_clipboard, android.widget.Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier.size(22.dp),
                        ) {
                            Icon(
                                Lucide.Copy,
                                contentDescription = stringResource(R.string.chat_copy),
                                modifier = Modifier.size(14.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.42f),
                            )
                        }
                        Icon(
                            imageVector = if (expanded) Lucide.ChevronUp else Lucide.ChevronDown,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.42f),
                        )
                    }
                }
            }

            AnimatedVisibility(
                visible = expanded && hasContent,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically(),
            ) {
                Column(modifier = Modifier.padding(top = 3.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    if (pattern != null || !dirPath.isNullOrBlank() || include != null) {
                        Surface(shape = RoundedCornerShape(4.dp), color = toolOutputContainerColor(isAmoled)) {
                            Text(
                                text = buildList {
                                    pattern?.let { add("pattern: $it") }
                                    dirPath?.takeIf { it.isNotBlank() }?.let { add("path: $it") }
                                    include?.let { add("include: $it") }
                                }.joinToString("\n"),
                                style = CodeTypography.copy(fontSize = 11.sp),
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                    }
                    if (hasOutput) {
                        Surface(
                            shape = RoundedCornerShape(4.dp),
                            color = toolOutputContainerColor(isAmoled),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = (LocalConfiguration.current.screenHeightDp.dp / 2).coerceAtLeast(200.dp))
                                .verticalScroll(rememberScrollState()),
                        ) {
                            SelectionContainer {
                                if (tool.tool == "grep") {
                                    Box(Modifier.padding(4.dp)) {
                                        MarkdownContent(output, MaterialTheme.colorScheme.onSecondaryContainer, false)
                                    }
                                } else {
                                    Text(
                                        text = output,
                                        style = CodeTypography.copy(fontSize = 11.sp),
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Task (sub-agent) tool card — shows description + child info.
 * Like WebUI: trigger = "Agent (task)" + description, content = child tool list.
 */
@Composable
internal fun TaskToolCard(
    tool: Part.Tool,
    onNavigateToChildSession: (String) -> Unit,
) {
    val isAmoled = isAmoledTheme()
    val activity = LocalSubagentActivities.current[tool.id] ?: dev.minios.ocremote.domain.model.SubagentActivity(
        null, null, null, null, dev.minios.ocremote.domain.model.SubagentLifecycle.UNKNOWN,
    )
    val description = activity.title
    val subagentType = activity.agent
    val output = extractToolOutput(tool)

    val autoExpand = LocalCollapseTools.current
    val hapticView = LocalView.current
    val hapticOn = LocalHapticFeedbackEnabled.current
    var expanded by remember(autoExpand) { mutableStateOf(autoExpand) }
    val isRunning = activity.lifecycle == dev.minios.ocremote.domain.model.SubagentLifecycle.RUNNING
    val hasOutput = output.isNotBlank()
    val childSessionId = activity.target?.sessionId
    val lifecycleLabel = stringResource(when (activity.lifecycle) {
        dev.minios.ocremote.domain.model.SubagentLifecycle.RUNNING -> R.string.subagent_status_running
        dev.minios.ocremote.domain.model.SubagentLifecycle.WAITING -> R.string.subagent_status_waiting
        dev.minios.ocremote.domain.model.SubagentLifecycle.COMPLETED -> R.string.subagent_status_completed
        dev.minios.ocremote.domain.model.SubagentLifecycle.FAILED -> R.string.subagent_status_failed
        dev.minios.ocremote.domain.model.SubagentLifecycle.CANCELLED -> R.string.subagent_status_cancelled
        dev.minios.ocremote.domain.model.SubagentLifecycle.UNKNOWN -> R.string.subagent_status_unknown
    })

    Surface(
        shape = RoundedCornerShape(8.dp),
        color = if (isAmoled) Color.Black else MaterialTheme.colorScheme.surface,
        border = if (isAmoled) BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)) else null,
        tonalElevation = if (isAmoled) 0.dp else 1.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(8.dp)) {
            Row(
                modifier = Modifier
                    .testTag("subagent-${tool.id}")
                    .fillMaxWidth()
                    .let { mod ->
                        when {
                            childSessionId != null -> mod.clickable {
                                performHaptic(hapticView, hapticOn)
                                onNavigateToChildSession(childSessionId)
                            }
                            hasOutput && !isRunning -> mod.clickable {
                                performHaptic(hapticView, hapticOn)
                                expanded = !expanded
                            }
                            else -> mod
                        }
                    },
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Lucide.Network,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = subagentType ?: stringResource(R.string.tool_sub_agent),
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1
                        )
                        if (description != null) {
                            Text(
                                text = description,
                                style = CodeTypography.copy(fontSize = 11.sp),
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        activity.model?.let { model ->
                            Text(
                                text = stringResource(R.string.subagent_model, "${model.providerId}/${model.id}"),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (!isRunning) Text(
                            text = lifecycleLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = when (activity.lifecycle) {
                                dev.minios.ocremote.domain.model.SubagentLifecycle.FAILED -> MaterialTheme.colorScheme.error
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }
                }
                if (isRunning) {
                    PulsingDotsIndicator(
                        modifier = Modifier.padding(end = 2.dp).semantics {
                            stateDescription = lifecycleLabel
                        },
                        dotSize = 5.dp,
                        dotSpacing = 3.dp,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                } else if (childSessionId != null) {
                    Icon(
                        imageVector = forwardIcon(),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.42f),
                    )
                } else if (hasOutput) {
                    Icon(
                        imageVector = if (expanded) Lucide.ChevronUp else Lucide.ChevronDown,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f)
                    )
                }
            }

            AnimatedVisibility(visible = expanded && hasOutput) {
                Surface(
                    shape = RoundedCornerShape(4.dp),
                    color = toolOutputContainerColor(isAmoled),
                    border = if (isAmoled) BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)) else null,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp)
                        .heightIn(max = 300.dp)
                ) {
                    Text(
                        text = output.take(5000),
                        style = CodeTypography.copy(fontSize = 12.sp, color = if (isAmoled) MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.92f) else MaterialTheme.colorScheme.onSecondaryContainer),
                        modifier = Modifier
                            .padding(8.dp)
                            .codeHorizontalScroll()
                            .verticalScroll(rememberScrollState())
                    )
                }
            }
        }
    }
}
@Composable
private fun TodoListCard(tool: Part.Tool) {
    val isAmoled = isAmoledTheme()
    // Extract todos from metadata first, then fall back to input
    val todos = remember(tool) {
        val source = when (val state = tool.state) {
            is ToolState.Completed -> state.metadata?.get("todos") ?: state.input["todos"]
            is ToolState.Running -> state.metadata?.get("todos") ?: state.input["todos"]
            is ToolState.Pending -> state.input["todos"]
            is ToolState.Error -> state.metadata?.get("todos") ?: state.input["todos"]
        }
        if (source != null) {
            try {
                source.jsonArray.mapNotNull { element ->
                    try {
                        val obj = element.jsonObject
                        val content = obj["content"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                        val status = obj["status"]?.jsonPrimitive?.contentOrNull ?: "pending"
                        val priority = obj["priority"]?.jsonPrimitive?.contentOrNull ?: "medium"
                        TodoItem(content = content, status = status, priority = priority)
                    } catch (_: Exception) { null }
                }
            } catch (_: Exception) { emptyList() }
        } else {
            emptyList()
        }
    }

    if (todos.isEmpty()) {
        // Fallback to generic tool card if we can't parse todos
        ToolCallCard(tool = tool)
        return
    }

    val completedCount = todos.count { it.status == "completed" }
    val totalCount = todos.size
    var expanded by remember { mutableStateOf(true) }
    val hapticView = LocalView.current
    val hapticOn = LocalHapticFeedbackEnabled.current

    Surface(
        shape = RoundedCornerShape(8.dp),
        color = if (isAmoled) Color.Black else MaterialTheme.colorScheme.surface,
        border = if (isAmoled) BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)) else null,
        tonalElevation = if (isAmoled) 0.dp else 1.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(8.dp)) {
            // Header row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .expandableToolHeader(expanded) {
                        performHaptic(hapticView, hapticOn)
                        expanded = !expanded
                    },
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                    imageVector = Lucide.ListChecks,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = if (completedCount == totalCount) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                    Text(
                        text = stringResource(R.string.chat_tasks_label),
                        style = MaterialTheme.typography.labelMedium
                    )
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "$completedCount/$totalCount",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                    )
                    Icon(
                        imageVector = if (expanded) Lucide.ChevronUp else Lucide.ChevronDown,
                        contentDescription = if (expanded) stringResource(R.string.chat_collapse) else stringResource(R.string.chat_expand),
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                    )
                }
            }

            // Todo items
            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier.padding(top = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    for (todo in todos) {
                        TodoItemRow(todo = todo)
                    }
                }
            }
        }
    }
}

private data class TodoItem(
    val content: String,
    val status: String,
    val priority: String
)

@Composable
private fun TodoItemRow(todo: TodoItem) {
    val isCompleted = todo.status == "completed"
    val isInProgress = todo.status == "in_progress"

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Checkbox(
            checked = isCompleted,
            onCheckedChange = null,
            modifier = Modifier.size(20.dp),
            colors = CheckboxDefaults.colors(
                checkedColor = MaterialTheme.colorScheme.primary,
                uncheckedColor = if (isInProgress) {
                    MaterialTheme.colorScheme.tertiary
                } else {
                    MaterialTheme.colorScheme.outline
                }
            )
        )
        Text(
            text = todo.content,
            style = MaterialTheme.typography.bodySmall.copy(
                color = if (isCompleted) {
                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f)
                } else {
                    MaterialTheme.colorScheme.onSurface
                }
            ),
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun StepFinishInfo(step: Part.StepFinish) {
    if (step.tokens != null || step.cost != null) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            step.tokens?.let { tokens ->
                Text(
                    text = stringResource(R.string.chat_tokens_format, tokens.input, tokens.output),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f)
                )
            }
            step.cost?.let { cost ->
                Text(
                    text = stringResource(R.string.chat_cost_format, String.format("%.4f", cost)),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f)
                )
            }
        }
    }
}

@Composable
private fun PatchCard(
    patch: Part.Patch,
    detailsEnabled: Boolean = true,
) {
    val isAmoled = isAmoledTheme()
    val autoExpand = LocalCollapseTools.current
    val hapticView = LocalView.current
    val hapticOn = LocalHapticFeedbackEnabled.current
    var expanded by remember(autoExpand, detailsEnabled) { mutableStateOf(detailsEnabled && autoExpand) }

    Surface(
        shape = RoundedCornerShape(8.dp),
        color = if (isAmoled) Color.Black else MaterialTheme.colorScheme.surface,
        border = if (isAmoled) BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)) else null,
        tonalElevation = if (isAmoled) 0.dp else 1.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(8.dp)) {
            // Header row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .let { modifier ->
                        if (detailsEnabled) {
                            modifier.expandableToolHeader(expanded) {
                                performHaptic(hapticView, hapticOn)
                                expanded = !expanded
                            }
                        } else {
                            modifier
                        }
                    },
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        Lucide.Code,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = if (patch.files.size == 1)
                            stringResource(R.string.chat_files_changed, patch.files.size)
                        else
                            stringResource(R.string.chat_files_changed_plural, patch.files.size),
                        style = MaterialTheme.typography.labelMedium
                    )
                }
                if (detailsEnabled) {
                    Icon(
                        imageVector = if (expanded) Lucide.ChevronUp else Lucide.ChevronDown,
                        contentDescription = if (expanded) stringResource(R.string.chat_collapse) else stringResource(R.string.chat_expand),
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f)
                    )
                }
            }

            // Expanded file list
            AnimatedVisibility(visible = detailsEnabled && expanded) {
                Column(
                    modifier = Modifier.padding(top = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    for (filePath in patch.files) {
                        Text(
                            text = filePath.substringAfterLast('/'),
                            style = CodeTypography.copy(
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurface
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(vertical = 2.dp)
                        )
                    }
                }
            }
        }
    }
}

/**
 * Compact horizontal row of image thumbnails with tap-to-preview.
 */
@Composable
private fun ImageThumbnailRow(
    imageFiles: List<Part.File>,
) {
    var previewIndex by remember { mutableStateOf(-1) }
    val requestSaveImage = LocalImageSaveRequest.current
    val appCacheDirectory = LocalContext.current.cacheDir
    val loader = LocalMediaImageLoader.current
    val saveMedia = LocalMediaSaveRequest.current
    val connected = LocalMediaConnected.current
    val resolvedFiles = imageFiles.map { file ->
        if (dev.minios.ocremote.data.api.mediaReferenceHash(file.url) == null) file
        else key(file.id, file.url) {
            val resolved by produceState<Part.File?>(null, file.url, connected) {
                loader(requireNotNull(file.url))?.let { value = file.copy(url = it) }
            }
            resolved ?: file
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        for ((index, file) in resolvedFiles.withIndex()) {
            val imageModel = remember(file.url, appCacheDirectory) {
                partFileImageModel(file, appCacheDirectory)
            }

            if (imageModel != null) {
                AsyncImage(
                    model = imageModel,
                    contentDescription = file.filename ?: stringResource(R.string.chat_image),
                    modifier = Modifier
                        .size(80.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { previewIndex = index },
                    contentScale = ContentScale.Crop
                )
            } else {
                // Fallback placeholder for failed decode
                Box(
                    modifier = Modifier
                        .size(80.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.surface)
                        .clickable(enabled = connected && dev.minios.ocremote.data.api.mediaReferenceHash(file.url) != null) { saveMedia(file) },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        if (dev.minios.ocremote.data.api.mediaReferenceHash(file.url) != null) Lucide.Download else Lucide.ImageOff,
                        contentDescription = null,
                        modifier = Modifier.size(24.dp),
                        tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f)
                    )
                }
            }
        }
    }

    // Fullscreen image preview dialog
    if (previewIndex >= 0 && previewIndex < imageFiles.size) {
        val file = resolvedFiles[previewIndex]
        val imageBytes = remember(file.url, appCacheDirectory) {
            decodePartFileBytes(file, appCacheDirectory)
        }
        val imageModel = remember(file.url, appCacheDirectory) {
            partFileImageModel(file, appCacheDirectory)
        }

        if (imageModel != null) {
            ImagePreviewDialog(
                imageModel = imageModel,
                contentDescription = file.filename ?: stringResource(R.string.chat_image),
                onDismiss = { previewIndex = -1 },
                onSave = {
                    if (imageBytes != null) {
                        requestSaveImage(imageBytes, file.mime, file.filename)
                    }
                },
            )
        }
    }
}

@Composable
private fun mediaImageModel(uri: String): Any? {
    if (dev.minios.ocremote.data.api.mediaReferenceHash(uri) == null) return null
    val loader = LocalMediaImageLoader.current
    val connected = LocalMediaConnected.current
    val cache = LocalContext.current.cacheDir
    val path by produceState<String?>(null, uri, connected) { value = loader(uri) }
    return path?.let { resolveCachedMessageImage(it, cache) }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
private fun ImagePreviewDialog(
    imageModel: Any,
    contentDescription: String?,
    onDismiss: () -> Unit,
    onSave: (() -> Unit)? = null,
) {
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .clipToBounds(),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(imageModel) {
                        detectTapGestures(
                            onDoubleTap = { tapPosition ->
                                if (scale > 1f) {
                                    scale = 1f
                                    offset = Offset.Zero
                                } else {
                                    scale = 2f
                                    offset = Offset(
                                        x = size.width / 2f - tapPosition.x,
                                        y = size.height / 2f - tapPosition.y,
                                    )
                                }
                            },
                        )
                    }
                    .pointerInput(imageModel) {
                        detectTransformGestures { centroid, pan, zoom, _ ->
                            val previousScale = scale
                            val newScale = (previousScale * zoom).coerceIn(1f, 5f)
                            if (newScale == 1f) {
                                scale = 1f
                                offset = Offset.Zero
                                return@detectTransformGestures
                            }

                            val appliedZoom = newScale / previousScale
                            val center = Offset(size.width / 2f, size.height / 2f)
                            val requestedOffset = offset * appliedZoom +
                                (center - centroid) * (appliedZoom - 1f) + pan
                            val maxOffsetX = size.width * (newScale - 1f) / 2f
                            val maxOffsetY = size.height * (newScale - 1f) / 2f
                            offset = Offset(
                                x = requestedOffset.x.coerceIn(-maxOffsetX, maxOffsetX),
                                y = requestedOffset.y.coerceIn(-maxOffsetY, maxOffsetY),
                            )
                            scale = newScale
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                AsyncImage(
                    model = imageModel,
                    contentDescription = contentDescription,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                            translationX = offset.x
                            translationY = offset.y
                        },
                    contentScale = ContentScale.Fit,
                )
            }

            Row(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .statusBarsPadding()
                    .padding(10.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val actionContainerColor = Color.Black.copy(alpha = 0.58f)
                val actionBorderColor = Color.White.copy(alpha = 0.32f)
                val actionTintColor = Color.White

                if (onSave != null) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = actionContainerColor,
                        border = BorderStroke(1.dp, actionBorderColor),
                    ) {
                        IconButton(onClick = onSave, modifier = Modifier.size(40.dp)) {
                            Icon(
                                Lucide.Download,
                                contentDescription = stringResource(R.string.chat_save_image),
                                tint = actionTintColor,
                                modifier = Modifier.size(22.dp),
                            )
                        }
                    }
                }

                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = actionContainerColor,
                    border = BorderStroke(1.dp, actionBorderColor),
                ) {
                    IconButton(onClick = onDismiss, modifier = Modifier.size(40.dp)) {
                        Icon(
                            Lucide.X,
                            contentDescription = stringResource(R.string.close),
                            tint = actionTintColor,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FileCard(file: Part.File) {
    // Images are handled by ImageThumbnailRow, so FileCard only handles non-image files
    FileCardFallback(file)
}

@Composable
private fun FileCardFallback(file: Part.File) {
    val saveMedia = LocalMediaSaveRequest.current
    val connected = LocalMediaConnected.current
    val isAmoled = isAmoledTheme()
    val containerColor = if (isAmoled) {
        Color.Black
    } else {
        MaterialTheme.colorScheme.surfaceContainerLow
    }
    val borderColor = if (isAmoled) {
        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.75f)
    } else {
        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.9f)
    }
    val contentColor = if (isAmoled) {
        MaterialTheme.colorScheme.onSurface
    } else {
        MaterialTheme.colorScheme.onSurface
    }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = containerColor,
        border = BorderStroke(1.dp, borderColor),
        tonalElevation = 0.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                Lucide.Paperclip,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = file.filename
                    ?: file.url?.trimEnd('/')?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                    ?: file.mime,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium,
                color = contentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (dev.minios.ocremote.data.api.mediaReferenceHash(file.url) != null) IconButton(onClick = { saveMedia(file) }, enabled = connected) {
                Icon(Lucide.Download, stringResource(R.string.workspace_download_file))
            }
        }
    }
}

@Composable
private fun PermissionCard(
    permission: SseEvent.PermissionAsked,
    position: String,
    onReply: (reply: String, onResult: (Boolean) -> Unit) -> Unit,
) {
    val isAmoled = isAmoledTheme()
    val hapticView = LocalView.current
    val hapticOn = LocalHapticFeedbackEnabled.current
    val containerColor = if (isAmoled) Color.Black else MaterialTheme.colorScheme.tertiaryContainer
    val contentColor = if (isAmoled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onTertiaryContainer
    var submitting by remember(permission.sessionId, permission.id) { mutableStateOf(false) }
    var confirmAlways by remember(permission.sessionId, permission.id) { mutableStateOf(false) }

    if (confirmAlways) {
        ChatDialog(onDismiss = { confirmAlways = false }) {
            Text(stringResource(R.string.permission_always_confirm_title), style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(16.dp))
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.permission_always_confirm_message))
                if (permission.always.isNotEmpty()) {
                    Text(
                        text = stringResource(R.string.permission_always_scope, permission.always.joinToString(", ")),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            Spacer(Modifier.height(20.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                AppSecondaryButton(onClick = { confirmAlways = false }) { Text(stringResource(R.string.cancel)) }
                AppPrimaryButton(onClick = {
                    confirmAlways = false
                    submitting = true
                    onReply("always") { success -> submitting = false }
                }) {
                    Text(stringResource(R.string.permission_allow_always))
                }
            }
        }
    }
    Card(
        colors = CardDefaults.cardColors(
            containerColor = containerColor
        ),
        border = if (isAmoled) BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary.copy(alpha = 0.7f)) else null,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Lucide.Shield,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = if (isAmoled) MaterialTheme.colorScheme.tertiary else contentColor
                )
                Text(
                    text = stringResource(R.string.permission_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = contentColor
                )
                Spacer(Modifier.weight(1f))
                Text(position, style = MaterialTheme.typography.labelSmall, color = contentColor.copy(alpha = 0.7f))
            }
            Text(
                text = permission.permission,
                style = MaterialTheme.typography.bodySmall,
                color = contentColor
            )
            if (permission.patterns.isNotEmpty()) {
                Text(
                    text = permission.patterns.joinToString(", "),
                    style = CodeTypography.copy(
                        fontSize = 11.sp,
                        color = contentColor.copy(alpha = 0.7f)
                    ),
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                AppSecondaryButton(
                    onClick = {
                        performHaptic(hapticView, hapticOn)
                        submitting = true
                        onReply("reject") { submitting = false }
                    },
                    enabled = !submitting,
                    modifier = Modifier.weight(1f),
                    destructive = true,
                ) {
                    Text(stringResource(R.string.permission_deny), maxLines = 1)
                }
                AppSecondaryButton(
                    onClick = {
                        performHaptic(hapticView, hapticOn)
                        submitting = true
                        onReply("once") { submitting = false }
                    },
                    enabled = !submitting,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.permission_allow_once), maxLines = 1)
                }
                AppPrimaryButton(
                    onClick = { performHaptic(hapticView, hapticOn); confirmAlways = true },
                    enabled = !submitting,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.permission_allow_always), maxLines = 1)
                }
            }
        }
    }
}

internal fun isWorkingSessionStatus(status: SessionStatus): Boolean =
    status is SessionStatus.Busy || status is SessionStatus.Retry

internal fun retryDelaySeconds(nextAtMillis: Long, nowMillis: Long): Long =
    ((nextAtMillis - nowMillis).coerceAtLeast(0) + 999) / 1_000

@Composable
private fun RetryStatusBanner(retry: SessionStatus.Retry) {
    var nowMillis by remember(retry.next) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(retry.next) {
        while (true) {
            nowMillis = System.currentTimeMillis()
            val delayMillis = retry.next - nowMillis
            if (delayMillis <= 0) break
            kotlinx.coroutines.delay(minOf(1_000L, delayMillis))
        }
    }
    val remainingSeconds = retryDelaySeconds(retry.next, nowMillis)
    val isAmoled = isAmoledTheme()

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        shape = RoundedCornerShape(12.dp),
        color = if (isAmoled) Color.Black else MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.55f)),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Icon(
                imageVector = Lucide.RefreshCw,
                contentDescription = stringResource(R.string.sessions_retrying),
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.size(18.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = retry.message.ifBlank { stringResource(R.string.error_unknown) },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = if (remainingSeconds > 0) {
                        stringResource(R.string.chat_retry_waiting, remainingSeconds, retry.attempt)
                    } else {
                        stringResource(R.string.chat_retry_now, retry.attempt)
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
internal fun SessionActivityRow(messages: List<ChatMessage>, backgroundCount: Int = 0) {
    val tool = messages.asReversed().firstNotNullOfOrNull { message ->
        message.parts.filterIsInstance<Part.Tool>().lastOrNull { it.state is ToolState.Running }
    }
    val title = (tool?.state as? ToolState.Running)?.title
    if (backgroundCount > 0) {
        Box(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
            WorkActivityBadge(stringResource(R.string.chat_background_agents_compact, backgroundCount),
                pluralStringResource(R.plurals.chat_background_subagent_count, backgroundCount, backgroundCount),
                Lucide.Network, true)
        }
        return
    }
    val text = title ?: when (tool?.tool) {
        null -> stringResource(R.string.chat_tool_thinking)
        "read" -> stringResource(R.string.chat_tool_reading_file)
        "write" -> stringResource(R.string.chat_tool_writing_file)
        "edit" -> stringResource(R.string.chat_tool_editing_file)
        "bash" -> stringResource(R.string.chat_tool_running_command)
        "glob", "list" -> stringResource(R.string.chat_tool_searching_files)
        "grep" -> stringResource(R.string.chat_tool_searching_code)
        "webfetch" -> stringResource(R.string.chat_tool_fetching_url)
        "task" -> stringResource(R.string.chat_tool_running_subagent)
        "todowrite" -> stringResource(R.string.chat_tool_updating_tasks)
        else -> stringResource(R.string.chat_tool_running_tool, tool.tool)
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        WorkActivityPulse()
        Text(text, style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** One elevation owner for the entire lower surface, including agent/model controls and composer. */
@Composable
internal fun ChatBottomPanel(
    collapse: Float,
    elevated: Boolean,
    backgroundModifier: Modifier,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    // Elevation lives outside the collapse clip; its outline follows the remaining visible height.
    Box(modifier) {
        CollapsingChatPanel(collapse, top = false, backgroundModifier = backgroundModifier, content = content)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ChatInputBar(
    textFieldValue: TextFieldValue,
    onTextFieldValueChange: (TextFieldValue) -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
    isSending: Boolean,
    isBusy: Boolean = false,
    attachments: List<ImageAttachment> = emptyList(),
    onAttach: () -> Unit = {},
    onPasteImage: ReceiveChatImage? = null,
    importingImage: Boolean = false,
    onVoiceAssistant: (() -> Unit)? = null,
    onRemoveAttachment: (Int) -> Unit = {},
    onSaveAttachment: (bytes: ByteArray, mime: String, filename: String?) -> Unit = { _, _, _ -> },
    modelLabel: String = "",
    selectedProviderId: String? = null,
    onModelClick: () -> Unit = {},
    agents: List<AgentInfo> = emptyList(),
    selectedAgent: String = "build",
    onAgentSelect: (String) -> Unit = {},
    commands: List<CommandInfo> = emptyList(),
    supportsSideQuestions: Boolean = false,
    fileSearchResults: List<String> = emptyList(),
    confirmedFilePaths: Set<String> = emptySet(),
    onFileSelected: (String) -> Unit = {},
    onSlashCommand: (SlashCommand) -> Unit = {},
    inputMode: ChatInputMode = ChatInputMode.NORMAL,
    onInputModeChange: (ChatInputMode) -> Unit = {},
    contextWindow: Int = 0,
    lastContextTokens: Int = 0,
    contextUsage: ContextUsageDetails = ContextUsageDetails(),
    isServerConnected: Boolean = true,
    imeVisible: Boolean = false,
    mayClearEmptyImeFocus: Boolean = false,
    dictationSessionKey: String = "",
    dictationEnabled: Boolean = false,
    dictationToggleMode: Boolean = false,
    onDictationFailure: (DictationFailure) -> Unit = {},
    onDictationFinal: (String) -> Unit = {},
) {
    val isAmoled = isAmoledTheme()
    val isShellMode = inputMode == ChatInputMode.SHELL
    var editorExpanded by remember(dictationSessionKey) { mutableStateOf(false) }
    val composerFocus = remember { FocusRequester() }
    var fieldFocused by remember(dictationSessionKey) { mutableStateOf(false) }
    var editingComposer by remember(dictationSessionKey) { mutableStateOf(false) }
    val focusManager = LocalFocusManager.current
    var restoreComposerFocus by remember(dictationSessionKey) { mutableStateOf(false) }
    val composerKeyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(editorExpanded, restoreComposerFocus) {
        if (!editorExpanded && restoreComposerFocus) {
            composerFocus.requestFocus()
            composerKeyboard?.show()
            restoreComposerFocus = false
        }
    }
    val canDictate = dictationEnabled && isServerConnected && !isShellMode && !editorExpanded
    val dictation = rememberForegroundDictation(
        sessionKey = dictationSessionKey,
        enabled = canDictate,
        onFinal = onDictationFinal,
        onFailure = onDictationFailure,
        toggleMode = dictationToggleMode,
    )
    val dictationState by dictation.controller.state.collectAsState()
    var dictationHoldActive by remember(dictation.controller) { mutableStateOf(false) }
    var expandedBeforeDictation by remember(dictation.controller) { mutableStateOf(false) }
    val recording = dictationState.phase != DictationPhase.IDLE
    val text = textFieldValue.text
    val emptyComposer = text.isEmpty() && attachments.isEmpty() && !isShellMode
    val expanded = if (dictationHoldActive || recording) {
        expandedBeforeDictation
    } else {
        editingComposer || !emptyComposer
    }
    var showContextDetails by remember { mutableStateOf(false) }
    var previewAttachmentIndex by remember { mutableStateOf(-1) }
    val trackImeDismissal = mayClearEmptyImeFocus && LocalWindowInfo.current.isWindowFocused &&
        !editorExpanded && !showContextDetails && !recording && !dictationHoldActive
    var sawComposerIme by remember(dictationSessionKey) { mutableStateOf(false) }
    // Back is still handled by Android. Only clear an empty editor after its IME was
    // actually visible in this window; neither initial focus nor a dialog should collapse it.
    LaunchedEffect(fieldFocused, imeVisible, trackImeDismissal) {
        when {
            !fieldFocused || !trackImeDismissal -> sawComposerIme = false
            imeVisible -> sawComposerIme = true
            sawComposerIme -> {
                sawComposerIme = false
                if (emptyComposer) {
                    editingComposer = false
                    focusManager.clearFocus()
                }
            }
        }
    }
    val visibleWindow = dev.minios.ocremote.ui.components.rememberVisibleWindowSize()
    val compactHeight = visibleWindow.height < 480.dp
    val suggestionMaxHeight = dev.minios.ocremote.ui.components.composerExtraHeight(visibleWindow.height)
    val placeholder = stringResource(if (isShellMode) R.string.chat_shell_placeholder else R.string.chat_input_hint)
    val hasDraft = text.isNotBlank() || attachments.isNotEmpty()
    val action = if (isServerConnected) {
        composerAction(isBusy, isSending, hasDraft, isShellMode)
    } else {
        ComposerAction.DISABLED
    }
    val canSend = composerSendEnabled(action, dictationState.phase, dictationHoldActive, importingImage)
    val showVoiceAssistant = onVoiceAssistant != null && emptyComposer && action == ComposerAction.DISABLED &&
        !isBusy && !isSending && !importingImage && !recording && !dictationHoldActive

    // Build merged slash commands: client commands + server commands (deduplicated)
    val clientCmds = clientCommands(supportsSideQuestions)
    val allCommands = remember(commands, clientCmds) {
        sessionSlashCommands(clientCmds, commands)
    }

    // Slash command suggestions
    val showSlashSuggestions = !isShellMode && text.startsWith("/") && !text.contains(" ")
    val slashQuery = if (showSlashSuggestions) text.removePrefix("/").lowercase() else ""
    val filteredCommands = if (showSlashSuggestions) {
        allCommands.filter { cmd ->
            slashQuery.isEmpty() || cmd.name.lowercase().contains(slashQuery)
        }
    } else emptyList()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .imePadding()
    ) {
        // Slash command suggestions popup (scrollable, max 40% screen height)
        AnimatedVisibility(
            visible = showSlashSuggestions && filteredCommands.isNotEmpty(),
            enter = fadeIn(),
            exit = fadeOut()
        ) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = suggestionMaxHeight)
                    .background(if (isAmoled) Color.Black else MaterialTheme.colorScheme.surfaceContainerHigh)
                    .padding(vertical = 4.dp)
            ) {
                items(filteredCommands, key = { it.name }) { cmd ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                if (cmd.arguments) {
                                    val commandText = "/${cmd.name} "
                                    onTextFieldValueChange(TextFieldValue(commandText, TextRange(commandText.length)))
                                } else {
                                    onTextFieldValueChange(TextFieldValue(""))
                                    dictation.controller.cancel()
                                    onSlashCommand(cmd)
                                }
                            }
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "/${cmd.name}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary,
                            fontFamily = FontFamily.Monospace
                        )
                        if (cmd.description != null) {
                            Text(
                                text = cmd.description,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }
            }
        }

        // @ file mention suggestions popup
        AnimatedVisibility(
            visible = !isShellMode && !showSlashSuggestions && fileSearchResults.isNotEmpty(),
            enter = fadeIn(),
            exit = fadeOut()
        ) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = suggestionMaxHeight)
                    .background(if (isAmoled) Color.Black else MaterialTheme.colorScheme.surfaceContainerHigh)
                    .padding(vertical = 4.dp)
            ) {
                items(
                    fileSearchResults.take(10),
                    key = { it }
                ) { path ->
                    val isDir = path.endsWith("/")
                    // Split into directory part + filename for display
                    val displayPath = if (isDir) path.trimEnd('/') else path
                    val lastSlash = displayPath.lastIndexOf('/')
                    val dirPart = if (lastSlash >= 0) displayPath.substring(0, lastSlash + 1) else ""
                    val namePart = if (lastSlash >= 0) displayPath.substring(lastSlash + 1) else displayPath

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onFileSelected(path) }
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = if (isDir) Lucide.Folder else Lucide.FileText,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                            tint = if (isDir)
                                MaterialTheme.colorScheme.tertiary
                            else
                                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                        )
                        Text(
                            text = buildAnnotatedString {
                                if (dirPart.isNotEmpty()) {
                                    withStyle(SpanStyle(color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f))) {
                                        append(dirPart)
                                    }
                                }
                                withStyle(SpanStyle(color = MaterialTheme.colorScheme.onSurface)) {
                                    append(namePart)
                                }
                                if (isDir) {
                                    withStyle(SpanStyle(color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f))) {
                                        append("/")
                                    }
                                }
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Clip,
                            modifier = Modifier
                                .weight(1f)
                                .horizontalScroll(rememberScrollState()),
                        )
                    }
                }
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 6.dp, end = 4.dp, top = 2.dp, bottom = 6.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            // Image attachment thumbnails
            if (attachments.isNotEmpty()) {
                LazyRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(attachments.size) { index ->
                        val attachment = attachments[index]
                        Box(
                            modifier = Modifier
                                .width(if (attachment.isImage) { if (compactHeight) 40.dp else 56.dp } else 180.dp)
                                .height(if (compactHeight) 40.dp else 56.dp)
                                .clip(RoundedCornerShape(10.dp))
                        ) {
                            if (attachment.isImage) {
                                AsyncImage(
                                    model = mediaImageModel(attachment.dataUrl) ?: imageThumbnailModel(attachment),
                                    contentDescription = attachment.filename,
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .clickable { previewAttachmentIndex = index },
                                    contentScale = ContentScale.Crop
                                )
                            } else {
                                Surface(
                                    modifier = Modifier.fillMaxSize(),
                                    color = if (isAmoled) Color.Black else MaterialTheme.colorScheme.surfaceContainerHigh,
                                    border = if (isAmoled) BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant) else null,
                                    shape = RoundedCornerShape(10.dp),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(start = 10.dp, end = 26.dp, top = 8.dp, bottom = 8.dp),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Icon(
                                             imageVector = if (attachment.mime == "application/pdf") {
                                                 Lucide.FileType
                                             } else {
                                                 Lucide.FileText
                                            },
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                        )
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = attachment.filename,
                                                style = MaterialTheme.typography.labelMedium,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            if (attachment.sizeBytes > 0 && !compactHeight) {
                                                Text(
                                                    text = formatFileSize(attachment.sizeBytes),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                            Surface(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(2.dp)
                                    .size(18.dp)
                                    .clickable { onRemoveAttachment(index) },
                                shape = RoundedCornerShape(9.dp),
                                color = MaterialTheme.colorScheme.error.copy(alpha = 0.9f)
                            ) {
                                Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                                    Icon(
                                        Lucide.X,
                                        contentDescription = stringResource(R.string.chat_remove),
                                        modifier = Modifier.size(12.dp),
                                        tint = MaterialTheme.colorScheme.onError
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (previewAttachmentIndex >= 0 && previewAttachmentIndex < attachments.size) {
                val attachment = attachments[previewAttachmentIndex]
                val imageBytes = remember(attachment.dataUrl) { decodeDataUrlBytes(attachment.dataUrl) }
                val bitmap = remember(imageBytes) {
                    imageBytes?.let { bytes -> BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }
                }

                val mediaModel = mediaImageModel(attachment.dataUrl)
                val saveMedia = LocalMediaSaveRequest.current
                if (bitmap != null || mediaModel != null) {
                    ImagePreviewDialog(
                        imageModel = bitmap ?: requireNotNull(mediaModel),
                        contentDescription = attachment.filename,
                        onDismiss = { previewAttachmentIndex = -1 },
                        onSave = {
                            if (imageBytes != null) {
                                onSaveAttachment(imageBytes, attachment.mime, attachment.filename)
                            } else if (dev.minios.ocremote.data.api.mediaReferenceHash(attachment.dataUrl) != null) {
                                saveMedia(Part.File("draft", "", "", attachment.mime, attachment.filename, url = attachment.dataUrl))
                            }
                        },
                    )
                }
            }

            AnimatedVisibility(
                visible = isShellMode,
                enter = fadeIn(),
                exit = fadeOut(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(
                            if (isAmoled) {
                                Color.Black
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerHigh
                            }
                        )
                        .then(
                            if (isAmoled) {
                                Modifier.border(
                                    width = 1.dp,
                                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.7f),
                                    shape = RoundedCornerShape(10.dp),
                                )
                            } else {
                                Modifier
                            }
                        )
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = Lucide.Terminal,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = stringResource(R.string.chat_shell_mode_hold_send_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            val mentionHighlightColor = MaterialTheme.colorScheme.primary
            val mentionBgColor = mentionHighlightColor.copy(alpha = 0.12f)
            val visualTransformation = remember(isShellMode, confirmedFilePaths, mentionHighlightColor) {
                if (isShellMode) {
                    VisualTransformation.None
                } else {
                    FileMentionVisualTransformation(confirmedFilePaths, mentionHighlightColor, mentionBgColor)
                }
            }
            val fieldShape = RoundedCornerShape(22.dp)
            val fieldBorder = when {
                isShellMode -> Modifier.border(
                    width = if (isAmoled) 1.5.dp else 1.dp,
                    color = MaterialTheme.colorScheme.primary.copy(alpha = if (isAmoled) 0.9f else 0.65f),
                    shape = fieldShape,
                )
                isAmoled -> Modifier.border(
                    width = 1.dp,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f),
                    shape = fieldShape,
                )
                else -> Modifier
            }

            ChatComposerLayout(
                expanded = expanded,
                modifier = Modifier
                    // Keep settings available when keyboard focus moves from the field to a control.
                    .onFocusChanged { if (!it.hasFocus) editingComposer = false }
                    .focusGroup(),
                field = {
                    DictationComposerSlot(
                        recording = recording,
                        modifier = Modifier
                            .clip(fieldShape)
                            .background(
                                if (isAmoled) Color.Black else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                            )
                            .then(fieldBorder),
                        recordingBar = {
                            DictationRecordingBar(
                                dictationState,
                                onCancel = { dictation.controller.cancel() },
                                onStop = { dictation.controller.stop() },
                                showStop = false,
                                showCancel = false,
                            )
                        },
                    ) {
                        ChatImagePaste(
                            enabled = onPasteImage != null && !recording && !isShellMode && !editorExpanded,
                            onReceive = { uri, mime, release -> onPasteImage?.invoke(uri, mime, release) == true },
                        ) {
                        BasicTextField(
                            value = textFieldValue,
                            enabled = !recording,
                            onValueChange = { value ->
                                // Retire synchronously before the parent converts "!…" to shell mode.
                                if (!isShellMode && value.text.startsWith("!")) dictation.controller.cancel()
                                onTextFieldValueChange(value)
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .focusRequester(composerFocus)
                                .onFocusChanged {
                                    fieldFocused = it.isFocused
                                    if (it.isFocused) editingComposer = true
                                }
                                .testTag("chat-composer-field"),
                            textStyle = MaterialTheme.typography.bodyLarge.copy(
                                color = MaterialTheme.colorScheme.onSurface,
                                fontFamily = if (isShellMode) FontFamily.Monospace else FontFamily.Default,
                            ),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Default),
                            maxLines = 2,
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            visualTransformation = visualTransformation,
                            decorationBox = { innerTextField ->
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(
                                            start = 16.dp,
                                            end = if (text.isNotEmpty()) 48.dp else 16.dp,
                                            top = 10.dp,
                                            bottom = 10.dp,
                                        ),
                                    contentAlignment = Alignment.CenterStart,
                                ) {
                                    if (text.isEmpty()) {
                                        Text(
                                            text = placeholder,
                                            style = MaterialTheme.typography.bodyLarge,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                                            maxLines = 1,
                                            softWrap = false,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    innerTextField()
                                }
                            },
                        )
                        }
                        if (text.isNotEmpty()) {
                            Box(
                                modifier = Modifier.matchParentSize(),
                                contentAlignment = Alignment.CenterEnd,
                            ) {
                                ComposerExpandButton(
                                    text = text,
                                    onExpand = {
                                        // A late final must not replace the selection in the editor window.
                                        dictation.controller.cancel()
                                        editorExpanded = true
                                    },
                                )
                            }
                        }
                    }
                },
                attachment = {
                    if (!isShellMode) {
                        ComposerAttachmentButton(
                            recording = recording,
                            onAttach = onAttach,
                            onCancel = { dictation.controller.cancel() },
                            modifier = Modifier.testTag("chat-composer-attach"),
                        )
                    }
                },
                settings = {
                    ChatComposerSettings(
                        agents = agents,
                        selectedAgent = selectedAgent,
                        onAgentSelect = onAgentSelect,
                        modelLabel = modelLabel,
                        selectedProviderId = selectedProviderId,
                        onModelClick = onModelClick,
                        contextWindow = contextWindow,
                        lastContextTokens = lastContextTokens,
                        onContextClick = { showContextDetails = true },
                    )
                },
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                if (!isShellMode) {
                    key(dictation.controller) {
                        DictationMicButton(
                            state = dictationState,
                            enabled = canDictate,
                            toggleMode = dictationToggleMode,
                            iconSize = 18.dp,
                            modifier = Modifier.testTag("chat-composer-dictation"),
                            readState = { dictation.controller.state.value },
                            onStart = dictation.start,
                            onRelease = { ticket ->
                                if (dictation.controller.state.value.generation == ticket) dictation.controller.stop()
                            },
                            onCancel = { ticket ->
                                if (dictation.controller.state.value.generation == ticket) dictation.controller.cancel()
                            },
                            onActivate = {
                                when (dictation.controller.state.value.phase) {
                                    DictationPhase.IDLE -> {
                                        if (!dictationHoldActive) expandedBeforeDictation = expanded
                                        dictation.start()
                                        true
                                    }
                                    DictationPhase.PERMISSION, DictationPhase.PREPARING, DictationPhase.MODEL_PREPARING,
                                    DictationPhase.LISTENING -> {
                                        dictation.controller.stop()
                                        true
                                    }
                                    DictationPhase.FINISHING -> false
                                }
                            },
                            onAccessibilityCancel = {
                                dictation.controller.cancel()
                                true
                            },
                            onHoldChange = { held ->
                                if (held && !recording) expandedBeforeDictation = expanded
                                dictationHoldActive = held
                            },
                        )
                    }
                }
                    // The primary action stays independent of the small dictation control.
                    Box(
                        modifier = Modifier
                            .size(ComposerActionTouchSize)
                            .clip(RoundedCornerShape(24.dp))
                            .combinedClickable(
                                role = Role.Button,
                                onClick = {
                                    when (action) {
                                        ComposerAction.SEND -> {
                                            if (canSend) {
                                                dictation.controller.cancel()
                                                onSend()
                                            }
                                        }
                                        ComposerAction.STOP -> onStop()
                                        ComposerAction.DISABLED -> if (showVoiceAssistant) onVoiceAssistant?.invoke() else Unit
                                    }
                                },
                                onLongClick = if (recording || dictationHoldActive || importingImage) null else ({
                                    dictation.controller.cancel()
                                    onInputModeChange(
                                        if (isShellMode) ChatInputMode.NORMAL else ChatInputMode.SHELL
                                    )
                                }),
                            )
                            .padding((ComposerActionTouchSize - ComposerActionCircleSize) / 2)
                            .background(
                                if (action == ComposerAction.STOP) {
                                    if (isAmoled) Color.Transparent else MaterialTheme.colorScheme.errorContainer
                                } else if (isShellMode && !isSending) {
                                    if (isAmoled) {
                                        Color.Black
                                    } else {
                                        MaterialTheme.colorScheme.primary.copy(alpha = 0.18f)
                                    }
                                } else {
                                    Color.Transparent
                                },
                                CircleShape,
                            )
                            .then(
                                if (action == ComposerAction.STOP && isAmoled) {
                                    Modifier.border(
                                        width = 1.2.dp,
                                        color = MaterialTheme.colorScheme.error.copy(alpha = 0.88f),
                                        shape = CircleShape,
                                    )
                                } else if (isShellMode && !isSending) {
                                    Modifier.border(
                                        width = if (isAmoled) 1.2.dp else 1.dp,
                                        color = MaterialTheme.colorScheme.primary.copy(alpha = if (isAmoled) 0.88f else 0.75f),
                                        shape = CircleShape,
                                    )
                                } else {
                                    Modifier
                                }
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        if (isSending || (importingImage && action != ComposerAction.STOP)) {
                            BreathingCircleIndicator(
                                size = 20.dp,
                                color = MaterialTheme.colorScheme.primary
                            )
                            if (importingImage && !isSending) {
                                val loading = stringResource(R.string.loading)
                                Spacer(Modifier.semantics { contentDescription = loading })
                            }
                        } else if (action == ComposerAction.STOP) {
                            Icon(
                                Lucide.Square,
                                contentDescription = stringResource(R.string.chat_stop),
                                modifier = Modifier.size(20.dp),
                                tint = if (isAmoled) {
                                    MaterialTheme.colorScheme.error.copy(alpha = 0.88f)
                                } else {
                                    MaterialTheme.colorScheme.onErrorContainer
                                },
                            )
                        } else if (showVoiceAssistant) {
                            Surface(
                                modifier = Modifier.size(ComposerActionCircleSize),
                                shape = CircleShape,
                                color = if (isAmoled) Color.Black else MaterialTheme.colorScheme.primary,
                                border = if (isAmoled) BorderStroke(1.dp, MaterialTheme.colorScheme.primary) else null,
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = Lucide.AudioLines,
                                        contentDescription = stringResource(R.string.voice_control),
                                        tint = if (isAmoled) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.onPrimary,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                            }
                        } else {
                            Icon(
                                Lucide.SendHorizontal,
                                contentDescription = if (isShellMode) {
                                    stringResource(R.string.chat_send_shell)
                                } else {
                                    stringResource(R.string.chat_send)
                                },
                                modifier = Modifier.size(20.dp).mirrorForRtl(),
                                tint = if (canSend) {
                                    MaterialTheme.colorScheme.primary
                                } else if (isShellMode && isAmoled && !isSending) {
                                    MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.3f)
                                }
                            )
                        }
                    }
                }
            }
        }
    }
    if (editorExpanded) {
        FullScreenComposerEditor(
            value = textFieldValue,
            onValueChange = onTextFieldValueChange,
            isShellMode = isShellMode,
            onClose = { restoreKeyboard ->
                editorExpanded = false
                restoreComposerFocus = restoreKeyboard
            },
            onPasteImage = onPasteImage,
        )
    }
    if (showContextDetails) {
        ContextUsageDialog(
            usage = contextUsage,
            contextWindow = contextWindow,
            onDismiss = { showContextDetails = false },
        )
    }
}

@Composable
private fun ChatComposerSettings(
    agents: List<AgentInfo>,
    selectedAgent: String,
    onAgentSelect: (String) -> Unit,
    modelLabel: String,
    selectedProviderId: String?,
    onModelClick: () -> Unit,
    contextWindow: Int,
    lastContextTokens: Int,
    onContextClick: () -> Unit,
) {
    val showContext = contextWindow > 0 && lastContextTokens > 0
    if (agents.size <= 1 && modelLabel.isEmpty() && !showContext) return

    // Let long labels and large fonts scroll without moving the attachment or action targets.
    Row(
        modifier = Modifier
            .testTag("chat-composer-settings")
            .horizontalScroll(rememberScrollState()),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (agents.size > 1) {
            val color = agentColor(selectedAgent, agents)
            Box(
                modifier = Modifier
                    .widthIn(min = 48.dp, max = 112.dp)
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(role = Role.Button) {
                        val currentIndex = agents.indexOfFirst { it.name == selectedAgent }
                        onAgentSelect(agents[(currentIndex + 1) % agents.size].name)
                    },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .background(color.copy(alpha = 0.18f), RoundedCornerShape(6.dp))
                        .padding(horizontal = 6.dp, vertical = 3.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    // Reserve a consistent width without exposing inactive labels to accessibility.
                    agents.forEach { agent ->
                        Text(
                            text = agent.name.replaceFirstChar { it.uppercase() },
                            modifier = Modifier.clearAndSetSemantics {},
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.Transparent,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        text = selectedAgent.replaceFirstChar { it.uppercase() },
                        style = MaterialTheme.typography.labelSmall,
                        color = color,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        if (modelLabel.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .testTag("chat-composer-model")
                    .widthIn(min = 48.dp, max = 160.dp)
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(role = Role.Button, onClick = onModelClick)
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                if (selectedProviderId != null) {
                    ProviderIcon(
                        providerId = selectedProviderId,
                        size = 13.dp,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                    )
                }
                Text(
                    text = modelLabel,
                    modifier = Modifier.weight(1f, fill = false),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Icon(
                    Lucide.ChevronsUpDown,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                )
            }
        }

        if (showContext) {
            val percentage = (lastContextTokens.toDouble() / contextWindow * 100).roundToInt()
            val color = when {
                percentage >= 90 -> MaterialTheme.colorScheme.error.copy(alpha = 0.8f)
                percentage >= 70 -> MaterialTheme.colorScheme.tertiary.copy(alpha = 0.7f)
                else -> MaterialTheme.colorScheme.primary.copy(alpha = 0.75f)
            }
            val label = stringResource(R.string.chat_context_details)
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .semantics { contentDescription = label }
                    .clickable(role = Role.Button, onClick = onContextClick),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(
                    progress = { (lastContextTokens.toFloat() / contextWindow).coerceIn(0f, 1f) },
                    modifier = Modifier.size(27.dp).clearAndSetSemantics {},
                    color = color,
                    trackColor = color.copy(alpha = 0.16f),
                    strokeWidth = 2.dp,
                )
                Text(
                    text = "$percentage%",
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 8.sp),
                    color = color,
                    maxLines = 1,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ContextUsageDialog(
    usage: ContextUsageDetails,
    contextWindow: Int,
    onDismiss: () -> Unit,
) {
    val isAmoled = isAmoledTheme()
    val used = usage.currentTotal
    val percentage = if (contextWindow > 0) (used.toDouble() / contextWindow * 100).roundToInt() else 0
    val remaining = (contextWindow - used).coerceAtLeast(0)
    val progressColor = when {
        percentage >= 90 -> MaterialTheme.colorScheme.error
        percentage >= 70 -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.primary
    }
    AppDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.fillMaxWidth().widthIn(max = 560.dp),
    ) {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(stringResource(R.string.chat_context_details), style = MaterialTheme.typography.titleMedium)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Bottom,
                ) {
                    Text(
                        text = "$percentage%",
                        style = MaterialTheme.typography.headlineMedium,
                        color = progressColor,
                    )
                    Text(
                        text = stringResource(
                            R.string.chat_context_used,
                            formatTokenCount(used),
                            formatTokenCount(contextWindow),
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                LinearProgressIndicator(
                    progress = { if (contextWindow > 0) (used.toFloat() / contextWindow).coerceIn(0f, 1f) else 0f },
                    modifier = Modifier.fillMaxWidth().height(6.dp),
                    color = progressColor,
                    trackColor = progressColor.copy(alpha = 0.16f),
                )
                Text(
                    text = stringResource(R.string.chat_context_remaining, formatTokenCount(remaining)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                HorizontalDivider()
                Text(stringResource(R.string.chat_context_current_turn), style = MaterialTheme.typography.labelLarge)
                ContextTokenRow(stringResource(R.string.chat_context_input), usage.input)
                ContextTokenRow(stringResource(R.string.chat_context_output), usage.output)
                if (usage.reasoning > 0) ContextTokenRow(stringResource(R.string.chat_context_reasoning), usage.reasoning)
                if (usage.cacheRead > 0) ContextTokenRow(stringResource(R.string.chat_context_cache_read), usage.cacheRead)
                if (usage.cacheWrite > 0) ContextTokenRow(stringResource(R.string.chat_context_cache_write), usage.cacheWrite)
                HorizontalDivider()
                Text(stringResource(R.string.chat_context_session_totals), style = MaterialTheme.typography.labelLarge)
                ContextTokenRow(stringResource(R.string.chat_context_tokens_processed), usage.sessionTotal)
                ContextTokenRow(
                    stringResource(R.string.chat_context_messages),
                    usage.userMessages + usage.assistantMessages,
                    raw = true,
                )
                if (usage.totalCost > 0) {
                    ContextTokenRow(
                        stringResource(R.string.chat_context_cost),
                        0,
                        value = String.format(Locale.US, "$%.4f", usage.totalCost),
                    )
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    AppSecondaryButton(onClick = onDismiss) { Text(stringResource(R.string.close)) }
                }
            }
    }
}

@Composable
private fun ContextTokenRow(label: String, tokens: Int, raw: Boolean = false, value: String? = null) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, modifier = Modifier.weight(1f).padding(end = 12.dp),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value ?: if (raw) tokens.toString() else formatTokenCount(tokens), style = MaterialTheme.typography.bodySmall)
    }
}

/**
 * Card that displays a pending question from the server.
 *
 * A standalone single choice submits immediately. Other choices are staged until Submit.
 * "Type your own answer" expands an inline text field.
 */
@Composable
internal fun QuestionCard(
    question: SseEvent.QuestionAsked,
    position: String,
    onSubmit: (answers: List<List<String>>, onResult: (Boolean) -> Unit) -> Unit,
    onReject: (onResult: (Boolean) -> Unit) -> Unit,
) {
    question.nativeForm?.let { form ->
        NativeFormCard(form, position, onSubmit, onReject)
        return
    }
    val isAmoled = isAmoledTheme()
    val isSingle = question.questions.size == 1 && question.questions[0].multiple != true

    val hapticView = LocalView.current
    val hapticOn = LocalHapticFeedbackEnabled.current

    // Prevent multiple submissions
    var submitted by remember(question.sessionId, question.id) { mutableStateOf(false) }

    // Track answers per question
    val answersPerQuestion = remember {
        mutableStateListOf<List<String>>().apply {
            repeat(question.questions.size) { add(emptyList()) }
        }
    }

    val colors = MaterialTheme.colorScheme
    val accentColor = colors.primary

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (isAmoled) appPopupContainerColor() else colors.surfaceContainer,
        ),
        border = appAmoledBorder(),
        shape = AppCardShape,
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    @Suppress("DEPRECATION")
                    Lucide.CircleHelp,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = accentColor
                )
                Text(
                    text = stringResource(R.string.chat_question_label),
                    modifier = Modifier.weight(1f).semantics { heading() },
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(position, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
            }

            // Question sections
            question.questions.forEachIndexed { index, q ->
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (q.header.isNotBlank()) {
                        Text(
                            text = q.header,
                            modifier = Modifier.semantics { heading() },
                            style = MaterialTheme.typography.titleSmall,
                        )
                    }
                    Text(
                        text = q.question,
                        modifier = if (q.header.isBlank()) Modifier.semantics { heading() } else Modifier,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }

                val selectedLabels = if (q.multiple) remember { mutableStateListOf<String>() } else null
                Column(
                    modifier = if (q.multiple || isSingle) Modifier else Modifier.selectableGroup(),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    q.options.forEach { option ->
                        val selected = when {
                            selectedLabels != null -> option.label in selectedLabels
                            isSingle -> null
                            else -> index < answersPerQuestion.size && option.label in answersPerQuestion[index]
                        }
                        QuestionChoiceRow(
                            label = option.label,
                            description = option.description,
                            selected = selected,
                            multiple = q.multiple,
                            enabled = !submitted,
                            onClick = choice@{
                                if (submitted) return@choice
                                if (selectedLabels != null) {
                                    if (option.label in selectedLabels) {
                                        selectedLabels.remove(option.label)
                                    } else {
                                        selectedLabels.add(option.label)
                                    }
                                    if (index < answersPerQuestion.size) {
                                        answersPerQuestion[index] = selectedLabels.toList()
                                    }
                                } else {
                                    performHaptic(hapticView, hapticOn)
                                    if (isSingle) {
                                        submitted = true
                                        onSubmit(listOf(listOf(option.label))) { submitted = false }
                                    } else if (index < answersPerQuestion.size) {
                                        answersPerQuestion[index] = listOf(option.label)
                                    }
                                }
                            },
                        )
                    }
                }

                // "Type your own answer" — inline text field
                if (q.custom != false) {
                    val currentAnswers = if (index < answersPerQuestion.size) answersPerQuestion[index] else emptyList()
                    val customAnswer = currentAnswers.firstOrNull { ans -> q.options.none { it.label == ans } }
                    
                    if (customAnswer != null) {
                        // Show selected custom answer
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = appSelectedItemColor(),
                            border = BorderStroke(1.dp, if (submitted) colors.outline else accentColor),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(start = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Icon(
                                    Lucide.Check,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                    tint = accentColor
                                )
                                Text(
                                    text = customAnswer,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = colors.onSurface,
                                    modifier = Modifier.weight(1f).padding(vertical = 6.dp)
                                )
                                IconButton(
                                    onClick = {
                                        if (!submitted && index < answersPerQuestion.size) {
                                            answersPerQuestion[index] = emptyList()
                                        }
                                    },
                                    enabled = !submitted,
                                ) {
                                    Icon(
                                        Lucide.X,
                                        contentDescription = stringResource(R.string.chat_clear),
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            }
                        }
                    } else {
                        var isEditingCustom by remember { mutableStateOf(false) }
                        var customText by remember { mutableStateOf("") }

                        if (!isEditingCustom) {
                            Surface(
                                onClick = {
                                    isEditingCustom = true
                                },
                                enabled = !submitted,
                                shape = MaterialTheme.shapes.small,
                                color = Color.Transparent,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.heightIn(min = 48.dp).padding(horizontal = 10.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Icon(
                                        Lucide.Pencil,
                                        contentDescription = null,
                                        modifier = Modifier.size(14.dp),
                                        tint = accentColor,
                                    )
                                    Text(
                                        text = stringResource(R.string.question_custom_answer),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = accentColor,
                                    )
                                }
                            }
                        } else {
                            OutlinedTextField(
                                value = customText,
                                onValueChange = { customText = it },
                                enabled = !submitted,
                                placeholder = {
                                    Text(
                                        stringResource(R.string.chat_type_answer),
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                                textStyle = MaterialTheme.typography.bodyMedium,
                                shape = MaterialTheme.shapes.small,
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                                trailingIcon = {
                                    Row {
                                        IconButton(
                                            onClick = {
                                                val trimmed = customText.trim()
                                                if (trimmed.isNotBlank()) {
                                                    performHaptic(hapticView, hapticOn)
                                                    if (isSingle) {
                                                        submitted = true
                                                        onSubmit(listOf(listOf(trimmed))) { submitted = false }
                                                    } else {
                                                        if (index < answersPerQuestion.size) {
                                                            answersPerQuestion[index] = listOf(trimmed)
                                                        }
                                                        isEditingCustom = false
                                                        customText = "" 
                                                    }
                                                }
                                            },
                                            enabled = customText.isNotBlank() && !submitted
                                        ) {
                                            Icon(
                                                Lucide.SendHorizontal,
                                                contentDescription = stringResource(R.string.question_submit),
                                                modifier = Modifier.size(18.dp).mirrorForRtl()
                                            )
                                        }
                                        IconButton(onClick = { isEditingCustom = false; customText = "" }) {
                                            Icon(
                                                Lucide.X,
                                                contentDescription = stringResource(R.string.question_cancel),
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                    }
                                }
                            )
                        }
                    }
                }
            }

            // Bottom actions
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
            ) {
                TextButton(
                    onClick = {
                        performHaptic(hapticView, hapticOn)
                        submitted = true
                        onReject { submitted = false }
                    },
                    enabled = !submitted
                ) {
                    Text(stringResource(R.string.chat_dismiss), style = MaterialTheme.typography.labelMedium)
                }
                if (!isSingle) {
                    AppPrimaryButton(
                        onClick = {
                            performHaptic(hapticView, hapticOn)
                            submitted = true
                            onSubmit(answersPerQuestion.map { it.toList() }) { submitted = false }
                        },
                        enabled = answersPerQuestion.any { it.isNotEmpty() } && !submitted,
                    ) {
                        Text(stringResource(R.string.question_submit), style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
    }
}
