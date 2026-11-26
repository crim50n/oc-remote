package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.data.repository.LocalAttachmentValidation
import dev.minios.ocremote.data.repository.MAX_DOCUMENT_ATTACHMENT_BYTES
import dev.minios.ocremote.data.repository.MAX_TEXT_ATTACHMENT_BYTES
import dev.minios.ocremote.data.repository.attachmentMetadata
import dev.minios.ocremote.data.repository.isTextAttachment
import dev.minios.ocremote.data.repository.readBytesLimited
import dev.minios.ocremote.data.repository.validateLocalAttachment

import dev.minios.ocremote.ui.components.AppDropdownMenu
import dev.minios.ocremote.ui.components.AppDropdownMenuItem
import dev.minios.ocremote.ui.components.readableContentWidth
import dev.minios.ocremote.ui.components.chatPanelBackground

import com.composables.icons.lucide.*
import dev.minios.ocremote.ui.components.backIcon
import dev.minios.ocremote.ui.components.forwardIcon
import dev.minios.ocremote.ui.components.mirrorForRtl
import dev.minios.ocremote.ui.screens.server.hideInAppScreenshots
import dev.minios.ocremote.ui.components.undoIcon

import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable

import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale

import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.graphics.drawscope.Stroke
import dev.minios.ocremote.service.SessionNotificationCoordinator
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.BackHandler
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import coil.compose.AsyncImage
import dev.minios.ocremote.domain.model.*
import dev.minios.ocremote.data.api.PromptPart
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

import android.Manifest
import android.net.Uri
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.os.Build
import android.util.Base64
import dev.minios.ocremote.logging.AppLogger as Log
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
import dev.minios.ocremote.ui.components.AppCardShape
import dev.minios.ocremote.ui.components.AppDialog
import dev.minios.ocremote.ui.components.AppHaptics
import dev.minios.ocremote.ui.components.AppHapticConfig
import dev.minios.ocremote.ui.components.AppLoadingEdge
import dev.minios.ocremote.ui.components.AppPrimaryButton
import dev.minios.ocremote.ui.components.AppSecondaryButton
import dev.minios.ocremote.ui.components.ServerConnectionBanner
import dev.minios.ocremote.ui.components.appAmoledBorder
import dev.minios.ocremote.ui.components.appSelectedItemColor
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
internal val LocalMediaSaveRequest = compositionLocalOf<(Part.File) -> Unit> { { } }
private val LocalMediaConnected = compositionLocalOf { false }

/**
 * Perform a light haptic tick if haptic feedback is enabled.
 * Call from composable context or from a click lambda that has access to a View.
 */
internal fun performHaptic(view: android.view.View, config: AppHapticConfig) {
    AppHaptics.perform(view, config)
}

/** Format a token count to a human-readable string (e.g., 1.2k, 45.3k, 1.2M). */
internal fun formatTokenCount(count: Int): String {
    return when {
        count >= 1_000_000 -> String.format("%.1fM", count / 1_000_000.0)
        count >= 1_000 -> String.format("%.1fk", count / 1_000.0)
        else -> count.toString()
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
internal data class ImageAttachment(
    val uri: Uri,
    val mime: String,
    val filename: String,
    val dataUrl: String, // "data:<mime>;base64,..."
    val sizeBytes: Int = 0,
) {
    val isImage: Boolean get() = mime.startsWith("image/")
}

private data class ImageSaveRequest(
    val bytes: ByteArray,
    val mime: String,
    val filename: String,
)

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

internal fun formatFileSize(bytes: Int): String {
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
    if (mimeType == "application/octet-stream" && isTextAttachment(mimeType, originalFilename)) mimeType = "text/plain"
    if (validateLocalAttachment(mimeType, originalFilename, declaredSize ?: 0) != LocalAttachmentValidation.ACCEPTED) {
        return@withContext null
    }
    val byteLimit = if (isTextAttachment(mimeType, originalFilename)) {
        MAX_TEXT_ATTACHMENT_BYTES
    } else {
        MAX_DOCUMENT_ATTACHMENT_BYTES
    }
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
    onOpenInWebView: (path: String) -> Unit = {},
    onOpenWorkspace: (directory: String, workspaceId: String?) -> Unit = { _, _ -> },
    onOpenServerFile: (directory: String, href: String, workspaceId: String?) -> Unit = { _, _, _ -> },
    onManageModels: () -> Unit = {},
    onVoiceControl: (dev.minios.ocremote.ui.screens.server.VoiceSessionLaunch) -> Unit = {},
    voiceAssistantAvailable: Boolean = false,
    initialSharedAttachments: List<Uri> = emptyList(),
    onSharedAttachmentsConsumed: () -> Unit = {},
    sharedAttachmentDeliveryId: String? = null,
    onSharedAttachmentHandled: (Uri) -> Unit = {},
    startInTerminalMode: Boolean = false,
    isServerConnected: Boolean = true,
    isServerConnecting: Boolean = false,
    onConnectServer: () -> Unit = {},
    viewModel: ChatViewModel,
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
            openInApp = { currentOpenInWebView(it.path) },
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
    LaunchedEffect(sharedAttachmentDeliveryId ?: initialSharedAttachments) {
        if (initialSharedAttachments.isEmpty()) {
            if (sharedAttachmentDeliveryId != null) onSharedAttachmentsConsumed()
            return@LaunchedEffect
        }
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
                } else {
                    attachments.add(prepared.attachment)
                    prepared.comparison?.let { optimizedComparisons.add(it) }
                    viewModel.addDraftAttachment(uri.toString())
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("ChatScreen", "Failed to read shared attachment: ${e.javaClass.simpleName}")
                rejected++
            }
            onSharedAttachmentHandled(uri)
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
        modifier = Modifier.testTag("sessionChat"),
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
                        Text(dev.minios.ocremote.ui.navigation.LocalNavigationServer.current?.displayName
                            ?: viewModel.serverName, style = MaterialTheme.typography.labelSmall,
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
internal fun RevertConfirmationDialog(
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

/**
 * Compact horizontal row of image thumbnails with tap-to-preview.
 */
@Composable
internal fun ImageThumbnailRow(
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
internal fun mediaImageModel(uri: String): Any? {
    if (dev.minios.ocremote.data.api.mediaReferenceHash(uri) == null) return null
    val loader = LocalMediaImageLoader.current
    val connected = LocalMediaConnected.current
    val cache = LocalContext.current.cacheDir
    val path by produceState<String?>(null, uri, connected) { value = loader(uri) }
    return path?.let { resolveCachedMessageImage(it, cache) }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
internal fun ImagePreviewDialog(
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
internal fun FileCard(file: Part.File) {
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
