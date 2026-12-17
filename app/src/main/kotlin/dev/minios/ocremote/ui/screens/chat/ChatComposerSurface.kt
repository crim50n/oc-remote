package dev.minios.ocremote.ui.screens.chat


import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.composables.icons.lucide.*
import dev.minios.ocremote.R
import dev.minios.ocremote.data.api.AgentInfo
import dev.minios.ocremote.data.api.CommandInfo
import dev.minios.ocremote.domain.model.Part
import dev.minios.ocremote.ui.components.AppDialog
import dev.minios.ocremote.ui.components.LocalSettingsDesktopLayout
import dev.minios.ocremote.ui.components.ResizeFloatingDialogForIme
import dev.minios.ocremote.ui.components.AppSecondaryButton
import dev.minios.ocremote.ui.components.ProviderIcon
import dev.minios.ocremote.ui.components.chatPanelShadow
import dev.minios.ocremote.ui.components.isAmoledTheme
import dev.minios.ocremote.ui.components.mirrorForRtl
import java.util.Locale
import kotlin.math.roundToInt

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

internal enum class ChatInputMode {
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

/** Breathing circle loading indicator — single circle that pulses smoothly. */
@Composable
private fun BreathingCircleIndicator(
    modifier: Modifier = Modifier,
    size: Dp = 20.dp,
    color: Color = MaterialTheme.colorScheme.primary
) {
    dev.minios.ocremote.ui.components.ActivityIndicator(modifier, width = size, height = size, color = color)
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

private fun decodeDataUrlBytes(dataUrl: String): ByteArray? {
    val encoded = dataUrl.substringAfter(',', missingDelimiterValue = "")
    if (encoded.isBlank()) return null
    return try {
        Base64.decode(encoded, Base64.DEFAULT)
    } catch (_: Exception) {
        null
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

/** One elevation owner for the entire lower surface, including agent/model controls and composer. */
@Composable
internal fun ChatBottomPanel(
    collapse: Float,
    elevated: Boolean,
    backgroundModifier: Modifier,
    modifier: Modifier = Modifier,
    persistentBottomPadding: Dp = 0.dp,
    persistentContent: @Composable () -> Unit = {},
    content: @Composable () -> Unit,
) {
    // Elevation lives outside the collapse clip; its outline follows the remaining visible height.
    val shadowVisibility = if (elevated) 1f - collapse.coerceIn(0f, 1f) else 0f
    Column(
        modifier.chatPanelShadow(top = false, visibility = shadowVisibility)
            .then(backgroundModifier)
            .padding(bottom = persistentBottomPadding),
    ) {
        persistentContent()
        CollapsingChatPanel(collapse, top = false, content = content)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ChatInputBar(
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
    quotes: List<dev.minios.ocremote.data.repository.DraftQuote> = emptyList(),
    onRemoveQuote: (String) -> Unit = {},
    onQuoteComment: (String, String?) -> Unit = { _, _ -> },
) {
    val isAmoled = isAmoledTheme()
    val stopColors = dev.minios.ocremote.ui.theme.classicControlColors()
    val isShellMode = inputMode == ChatInputMode.SHELL
    var editorExpanded by remember(dictationSessionKey) { mutableStateOf(false) }
    var composerCoordinates by remember(dictationSessionKey) { mutableStateOf<LayoutCoordinates?>(null) }
    var composerPanelCoordinates by remember(dictationSessionKey) { mutableStateOf<LayoutCoordinates?>(null) }
    val composerFocus = remember { FocusRequester() }
    var fieldFocused by remember(dictationSessionKey) { mutableStateOf(false) }
    var expandButtonFocused by remember(dictationSessionKey) { mutableStateOf(false) }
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
    // Keep the action present when Tab takes focus from the empty field to the expand button.
    val showExpand = text.isNotEmpty() || fieldFocused || expandButtonFocused
    val emptyComposer = text.isEmpty() && attachments.isEmpty() && quotes.isEmpty() && !isShellMode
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
    val hasDraft = text.isNotBlank() || attachments.isNotEmpty() || (!isShellMode && quotes.isNotEmpty())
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
                .onGloballyPositioned { composerPanelCoordinates = it }
                .padding(start = 2.dp, end = 4.dp, top = 2.dp, bottom = ComposerControlsGap),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            if (quotes.isNotEmpty() && !isShellMode) {
                Column(
                    modifier = Modifier
                        .padding(start = 12.dp, bottom = 4.dp)
                        .heightIn(max = if (compactHeight) 84.dp else 156.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    quotes.forEach { quote ->
                        key(quote.id) {
                            ChatComposerQuote(
                                text = quote.text,
                                comment = quote.comment,
                                modifier = Modifier.testTag("chat-composer-quote-${quote.id}"),
                                onRemove = { onRemoveQuote(quote.id) },
                                onComment = { onQuoteComment(quote.id, it) },
                            )
                        }
                    }
                }
            }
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
                            .onGloballyPositioned { composerCoordinates = it }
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
                            onReceive = { uri, mime, release ->
                                !editorExpanded && onPasteImage?.invoke(uri, mime, release) == true
                            },
                        ) {
                        BasicTextField(
                            value = textFieldValue,
                            enabled = !recording,
                            onValueChange = { value ->
                                if (!editorExpanded) {
                                    // Retire synchronously before the parent converts "!…" to shell mode.
                                    if (!isShellMode && value.text.startsWith("!")) dictation.controller.cancel()
                                    onTextFieldValueChange(value)
                                }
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
                                            end = if (showExpand) 48.dp else 16.dp,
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
                        if (showExpand) {
                            Box(
                                modifier = Modifier.matchParentSize(),
                                contentAlignment = Alignment.CenterEnd,
                            ) {
                                ComposerExpandButton(
                                    modifier = Modifier.onFocusChanged { expandButtonFocused = it.isFocused },
                                    onExpand = expand@{
                                        if (editorExpanded) return@expand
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
                            onAttach = { if (!editorExpanded) onAttach() },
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
                                onClick = actionClick@{
                                    if (editorExpanded) return@actionClick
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
                                    if (isAmoled) Color.Transparent else stopColors.errorContainer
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
                                    Modifier.border(1.2.dp, stopColors.error.copy(alpha = 0.88f), CircleShape)
                                } else if (action != ComposerAction.STOP && isShellMode && !isSending) {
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
                                tint = if (isAmoled) stopColors.error.copy(alpha = 0.88f) else stopColors.onErrorContainer,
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
        key(dictationSessionKey) {
            FullScreenComposerEditor(
                value = textFieldValue,
                onValueChange = onTextFieldValueChange,
                isShellMode = isShellMode,
                onClose = { restoreKeyboard ->
                    editorExpanded = false
                    restoreComposerFocus = restoreKeyboard
                },
                onPasteImage = onPasteImage,
                inlineAnchor = {
                    val field = composerCoordinates?.boundsOnScreen()
                    val panel = composerPanelCoordinates?.boundsOnScreen()
                    if (field != null && panel != null) {
                        ComposerEditorAnchor(field, (panel.bottom - field.bottom).coerceAtLeast(0f))
                    } else {
                        null
                    }
                },
            )
        }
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

    val modelStyle = MaterialTheme.typography.labelSmall
    val modelPadding = 4.dp
    val modelGap = 3.dp
    val providerSize = 13.dp
    val modelChevronSize = 14.dp
    val modelMinWidth = if (modelLabel.isNotEmpty()) {
        with(LocalDensity.current) {
            // Include space for an ellipsis at the current font scale, not just the icons.
            val providerWidth = if (selectedProviderId != null) providerSize.roundToPx() + modelGap.roundToPx() else 0
            val chromeWidth = 2 * modelPadding.roundToPx() + modelGap.roundToPx() +
                modelChevronSize.roundToPx() + providerWidth
            maxOf(ComposerSettingTouchSize, (chromeWidth + modelStyle.fontSize.toDp().roundToPx()).toDp())
        }
    } else {
        null
    }
    ComposerSettingsLayout(
        hasAgent = agents.size > 1,
        modelMinWidth = modelMinWidth,
        hasContext = showContext,
        modifier = Modifier.testTag("chat-composer-settings"),
    ) {
        if (agents.size > 1) {
            val color = agentColor(selectedAgent, agents)
            Box(
                modifier = Modifier
                    .widthIn(min = ComposerSettingTouchSize, max = 112.dp)
                    .heightIn(min = ComposerSettingTouchSize)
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

        if (modelMinWidth != null) {
            Row(
                modifier = Modifier
                    .testTag("chat-composer-model")
                    .widthIn(min = modelMinWidth, max = maxOf(modelMinWidth, 160.dp))
                    .heightIn(min = ComposerSettingTouchSize)
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(role = Role.Button, onClick = onModelClick)
                    .padding(horizontal = modelPadding),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(modelGap),
            ) {
                if (selectedProviderId != null) {
                    ProviderIcon(
                        providerId = selectedProviderId,
                        size = providerSize,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                    )
                }
                Text(
                    text = modelLabel,
                    modifier = Modifier.weight(1f, fill = false),
                    style = modelStyle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Icon(
                    Lucide.ChevronsUpDown,
                    contentDescription = null,
                    modifier = Modifier.size(modelChevronSize),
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
            // The percentage is inside a fixed-size glyph; the dialog uses normal scaled text.
            val percentageSize = with(LocalDensity.current) { minOf(8.sp.toDp(), 10.dp).toSp() }
            Box(
                modifier = Modifier
                    .size(ComposerSettingTouchSize)
                    .semantics { contentDescription = label }
                    .clickable(
                        interactionSource = null,
                        indication = ripple(bounded = false, radius = ComposerSettingTouchSize / 2),
                        role = Role.Button,
                        onClick = onContextClick,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(
                    progress = { (lastContextTokens.toFloat() / contextWindow).coerceIn(0f, 1f) },
                    modifier = Modifier.size(27.dp).testTag("chat-composer-context-ring").clearAndSetSemantics {},
                    color = color,
                    trackColor = color.copy(alpha = 0.16f),
                    strokeWidth = 2.dp,
                )
                Text(
                    text = "$percentage%",
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = percentageSize),
                    color = color,
                    maxLines = 1,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ContextUsageDialog(
    usage: ContextUsageDetails,
    contextWindow: Int,
    onDismiss: () -> Unit,
) {
    val desktop = LocalSettingsDesktopLayout.current
    val used = usage.currentTotal
    val percentage = if (contextWindow > 0) (used.toDouble() / contextWindow * 100).roundToInt() else 0
    val remaining = (contextWindow - used).coerceAtLeast(0)
    val progressColor = when {
        percentage >= 90 -> MaterialTheme.colorScheme.error
        percentage >= 70 -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.primary
    }
    val close: @Composable (Modifier) -> Unit = { modifier ->
        Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            AppSecondaryButton(onClick = onDismiss) { Text(stringResource(R.string.close)) }
        }
    }
    AppDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.fillMaxWidth().widthIn(max = 560.dp),
    ) {
            if (!desktop) ResizeFloatingDialogForIme()
            val body = if (desktop) Modifier else Modifier.weight(1f, fill = false)
            Column(
                modifier = body.verticalScroll(rememberScrollState()).padding(20.dp),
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
                if (desktop) close(Modifier)
            }
            if (!desktop) {
                HorizontalDivider()
                close(Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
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
