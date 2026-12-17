package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.ui.theme.baseThemeColors

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.composables.icons.lucide.*
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.Message
import dev.minios.ocremote.domain.model.Part
import dev.minios.ocremote.domain.model.ToolState
import dev.minios.ocremote.ui.components.forwardIcon
import dev.minios.ocremote.ui.components.isAmoledTheme
import dev.minios.ocremote.ui.components.undoIcon
import dev.minios.ocremote.ui.theme.CodeTypography
import dev.minios.ocremote.ui.theme.CustomBubbleColors
import dev.minios.ocremote.ui.theme.customBubbleColors
import dev.minios.ocremote.ui.theme.standardBubbleBackground
import dev.minios.ocremote.ui.theme.standardBubbleForeground
import java.util.Locale
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

@Composable
internal fun toolOutputContainerColor(isAmoled: Boolean): Color {
    val colors = MaterialTheme.colorScheme
    return when {
        isAmoled -> Color.Black
        LocalConversationBubbleColors.current?.legacyStyling == true -> colors.secondaryContainer
        // Use the palette actually drawing this screen, including a forced light/dark theme.
        colors.surface.luminance() < 0.5f -> colors.secondaryContainer
        else -> colors.secondaryContainer.copy(alpha = 0.82f)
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

private fun formatAssistantErrorMessage(error: Message.Assistant.ErrorInfo?): String? {
    if (error == null) return null
    val raw = error.message.ifBlank { error.name }
    return raw.ifBlank { null }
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
    historyHandoff: ChatHistoryHandoff? = null,
    historyKey: String? = null,
    onOpenSessionMention: ((String) -> Unit)? = null,
) {
    val chatMessage = chatMessages.last()
    val isUser = chatMessage.isUser
    val isAmoled = isAmoledTheme()
    val alignment = if (isUser) Alignment.End else Alignment.Start
    val customColors = customBubbleColors(isUser)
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
    val quotedReplies = remember(chatMessage.parts, userMessage) {
        if (userMessage?.role == "user") chatMessage.repliedQuotes() else emptyList()
    }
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

    // Only groups that actually draw content participate in turn dividers.
    val hideToolDetails = LocalHideToolDetails.current
    val contentGroups = chatMessages.mapNotNull { message ->
        message.parts.filter { isBubbleRenderablePart(it, hideToolDetails) }
            .takeIf { it.isNotEmpty() }
            ?.let { message.message.id to it }
    }
    // Tool cards belong in the response timeline. Each card owns its own collapse state.
    val stepParts = emptyList<Part>()

    val hasRenderableUserPart = contentGroups.isNotEmpty()
    val hasRenderableUserContent = !isUser || hasRenderableUserPart || quotedReplies.isNotEmpty() ||
        userFallbackText != null || userCommandLabel != null
    val inboxDelivery = chatMessage.pendingInboxDelivery
    val hasRenderableAssistantContent = isUser ||
            contentGroups.isNotEmpty() ||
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
            customColors = customColors,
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
                                )
                            } else {
                                Icon(
                                    imageVector = if (stepsExpanded) Lucide.ChevronUp else Lucide.ChevronDown,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                    tint = customColors?.muted ?: textColor.copy(alpha = 0.5f)
                                )
                            }
                            Text(
                                text = if (stepsExpanded) stringResource(R.string.chat_hide_steps) else stepsStatus,
                                style = MaterialTheme.typography.labelSmall,
                                color = customColors?.muted ?: textColor.copy(alpha = 0.6f)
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

                    quotedReplies.forEachIndexed { index, quote ->
                        key(index, quote) {
                            ChatComposerQuote(text = quote.text, comment = quote.comment, bubbleInk = textColor,
                                modifier = Modifier.padding(vertical = 2.dp))
                        }
                    }
                    var renderedContent = quotedReplies.isNotEmpty()
                    contentGroups.forEachIndexed { groupIndex, (messageId, groupParts) ->
                        key(messageId) {
                            val imageFiles = groupParts.filterIsInstance<Part.File>()
                                .filter { it.mime.startsWith("image/") && !it.url.isNullOrBlank() }
                            if (imageFiles.isNotEmpty()) {
                                ImageThumbnailRow(imageFiles = imageFiles)
                            }
                            groupParts.filterNot { it in imageFiles }.forEach { part ->
                                key(part.id) {
                                    PartContent(
                                        part = part,
                                        textColor = textColor,
                                        isUser = isUser,
                                        onNavigateToChildSession = onNavigateToChildSession,
                                        currentSessionId = chatMessage.message.sessionId,
                                        onOpenSessionMention = onOpenSessionMention,
                                    )
                                }
                            }
                        }
                        renderedContent = true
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
                                tint = customColors?.muted ?: textColor.copy(alpha = 0.7f)
                            )
                            Text(
                                text = userCommandLabel,
                                style = MaterialTheme.typography.bodyMedium,
                                color = customColors?.muted ?: textColor.copy(alpha = 0.85f)
                            )
                        }
                    }

                    if (!isUser && assistantErrorText != null) {
                        Surface(
                            color = when {
                                customColors?.legacyStyling == true -> MaterialTheme.colorScheme.errorContainer
                                isAmoled -> Color.Black
                                else -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.2f)
                            },
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = if (isAmoled) 0.75f else 0.35f)),
                            tonalElevation = 0.dp,
                        ) {
                            ErrorPayloadContent(
                                text = assistantErrorText,
                                textStyle = MaterialTheme.typography.bodySmall,
                                textColor = if (customColors?.legacyStyling != true) MaterialTheme.colorScheme.error
                                    else MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            )
                        }
                    }

                    // If text parts are absent but server provided a summary, render it.
                    if (visibleParts.isEmpty() && isUser && quotedReplies.isEmpty() && userFallbackText != null) {
                        Text(
                            text = userFallbackText,
                            style = MaterialTheme.typography.bodyMedium,
                            color = customColors?.muted ?: textColor.copy(alpha = 0.5f)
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
        ChatHistoryField(historyHandoff, historyKey, userBubble = isUser) { bubbleContent(Modifier) }
    }
}

@Composable
private fun ChatBubbleSurface(
    clipContent: Boolean,
    shape: androidx.compose.ui.graphics.Shape,
    color: Color,
    border: BorderStroke?,
    customColors: CustomBubbleColors?,
    modifier: Modifier,
    content: @Composable () -> Unit,
) {
    val defaultText = MaterialTheme.colorScheme.standardBubbleForeground(user = !clipContent, amoled = isAmoledTheme())
    val contentColor = customColors?.takeIf { it.legacyStyling || it.foreground != defaultText }?.foreground
        ?: contentColorFor(color)
    val editedFill = customColors != null && color != MaterialTheme.colorScheme.standardBubbleBackground(
        user = !clipContent, amoled = isAmoledTheme(),
    )
    val elevation = if (customColors?.legacyStyling == true || editedFill) 0.dp else LocalAbsoluteTonalElevation.current
    CompositionLocalProvider(
        LocalConversationBubbleColors provides customColors,
        LocalAbsoluteTonalElevation provides elevation,
    ) {
        if (clipContent) {
            Surface(modifier = modifier, shape = shape, color = color, contentColor = contentColor,
                border = border, content = content)
        } else {
            // Keep the rounded drawing separate from the hit region of a tall user message.
            // Its content and footer are already inset by conversationBubblePadding.
            val outline = if (border == null) Modifier else Modifier.border(border, shape)
            CompositionLocalProvider(LocalContentColor provides contentColor) {
                Box(modifier.then(outline).background(color, shape), propagateMinConstraints = true) { content() }
            }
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
    val customColors = LocalConversationBubbleColors.current
    fun muted(alpha: Float) = customColors?.muted ?: textColor.copy(alpha = alpha)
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
        Text(timestamp, style = MaterialTheme.typography.labelSmall, color = muted(0.42f))
        inboxStatus?.invoke()
        if (delivery != null) {
            Surface(
                shape = RoundedCornerShape(5.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
            ) {
                Text(
                    text = stringResource(
                        if (delivery == MessageDelivery.PROMOTED) R.string.chat_message_sent
                        else R.string.chat_message_queued,
                    ),
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            }
        }
        if (!agent.isNullOrBlank()) {
            Surface(
                shape = RoundedCornerShape(6.dp),
                color = if (customColors?.legacyStyling != true) textColor.copy(alpha = 0.12f) else Color.Transparent,
            ) {
                Text(
                    agent.replaceFirstChar { it.uppercase() },
                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                    style = MaterialTheme.typography.labelSmall,
                    color = muted(0.68f),
                )
            }
        }
        if (!model.isNullOrBlank()) {
            Text(
                model,
                style = MaterialTheme.typography.labelSmall,
                color = muted(0.48f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.weight(1f))
        if (tokenSummary != null) {
            Text(tokenSummary, style = MaterialTheme.typography.labelSmall, color = muted(0.42f))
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
                    tint = muted(0.58f),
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
                    tint = muted(0.42f),
                )
            }
        }
    }
}

private fun isBubbleRenderablePart(part: Part, hideToolDetails: Boolean): Boolean {
    return when (part) {
        is Part.Text -> part.isVisibleChatText()
        is Part.Reasoning -> part.text.isNotBlank()
        // A hidden todoread header can still have visible completed attachments.
        is Part.Tool -> part.tool != "todoread" ||
            (!hideToolDetails && (part.state as? ToolState.Completed)?.attachments?.isNotEmpty() == true)
        is Part.Patch,
        is Part.File,
        is Part.Permission,
        is Part.Question,
        is Part.Abort,
        is Part.Retry -> true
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

@Composable
private fun PartContent(
    part: Part,
    textColor: Color,
    isUser: Boolean = false,
    onNavigateToChildSession: (String) -> Unit = {},
    currentSessionId: String? = null,
    onOpenSessionMention: ((String) -> Unit)? = null,
) {
    val customColors = LocalConversationBubbleColors.current
    when (part) {
        is Part.Text -> {
            // Hide synthetic/ignored text parts (internal system content)
            if (part.isVisibleChatText()) {
                val requestQuote = LocalChatQuoteRequest.current
                MarkdownContent(
                    markdown = part.text,
                    textColor = textColor,
                    isUser = isUser,
                    currentSessionId = currentSessionId,
                    onOpenSessionMention = onOpenSessionMention,
                    onQuote = requestQuote,
                    customColors = customColors,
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
                color = customColors?.warning ?: MaterialTheme.colorScheme.tertiary
            )
        }
        is Part.Question -> {
            Text(
                text = stringResource(R.string.chat_question_inline, part.question),
                style = MaterialTheme.typography.bodySmall,
                color = customColors?.warning ?: MaterialTheme.colorScheme.tertiary
            )
        }
        is Part.Abort -> {
            Text(
                text = stringResource(R.string.chat_aborted, part.reason),
                style = MaterialTheme.typography.bodySmall,
                color = customColors?.error ?: MaterialTheme.colorScheme.error
            )
        }
        is Part.Retry -> {
            Text(
                text = stringResource(R.string.chat_retry, part.attempt, part.errorMessage),
                style = MaterialTheme.typography.bodySmall,
                color = customColors?.error ?: MaterialTheme.colorScheme.error
            )
        }
        // Ignore less relevant parts
        is Part.Snapshot, is Part.Subtask, is Part.Compaction,
        is Part.Agent, is Part.SessionTurn, is Part.Unknown -> { /* skip */ }
    }
}

@Composable
private fun ReasoningBlock(part: Part.Reasoning) {
    val customColors = LocalConversationBubbleColors.current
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
                    .background(
                        customColors?.takeIf { it.legacyStyling }?.link ?: MaterialTheme.colorScheme.primary,
                        CircleShape,
                    ),
            )
            Text(
                text = reasoningTitle,
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
                color = customColors?.muted ?: MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            if (hasReasoningBody) {
                Icon(
                    imageVector = if (expanded) Lucide.ChevronUp else Lucide.ChevronDown,
                    contentDescription = stringResource(if (expanded) R.string.chat_collapse else R.string.chat_expand),
                    modifier = Modifier.size(18.dp),
                    tint = customColors?.muted ?: MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.42f),
                )
            }
        }
        AnimatedVisibility(visible = expanded && hasReasoningBody) {
            MarkdownContent(
                markdown = reasoningBody,
                textColor = customColors?.muted ?: MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f),
                isUser = false,
                customColors = customColors,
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
        is ToolState.Running -> MaterialTheme.colorScheme.primary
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
                                header -> baseThemeColors().primary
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
                    MaterialTheme.colorScheme.primary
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
