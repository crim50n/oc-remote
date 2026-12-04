package dev.minios.ocremote.ui.screens.server

import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.Bot
import com.composables.icons.lucide.ChevronDown
import com.composables.icons.lucide.ChevronUp
import com.composables.icons.lucide.Copy
import com.composables.icons.lucide.Lucide
import dev.minios.ocremote.R
import dev.minios.ocremote.ui.components.isAmoledTheme
import dev.minios.ocremote.data.voice.VoiceBackendAnswerDisplay
import dev.minios.ocremote.ui.screens.chat.LocalChatFontSize
import dev.minios.ocremote.ui.screens.chat.MarkdownContent
import dev.minios.ocremote.data.voice.VoiceTranscriptMessage
import dev.minios.ocremote.data.voice.VoiceTranscriptRole
import dev.minios.ocremote.data.voice.visibleVoiceTranscript
import dev.minios.ocremote.ui.screens.chat.conversationBubbleShape
import dev.minios.ocremote.ui.screens.chat.conversationBubbleColor
import dev.minios.ocremote.ui.screens.chat.conversationBubbleTextColor
import dev.minios.ocremote.ui.screens.chat.conversationBubbleBorder
import dev.minios.ocremote.ui.screens.chat.conversationBubblePadding
import dev.minios.ocremote.ui.screens.chat.conversationBodyMetrics

/** Flat, keyed reading order shared by the compact preview and the lazy transcript reader. */
internal sealed interface VoiceTranscriptRow {
    val key: String

    data class Message(val message: VoiceTranscriptMessage) : VoiceTranscriptRow {
        override val key get() = "voiceTranscriptMessage-${message.id}"
    }

    data class TextReply(val answer: VoiceBackendAnswerDisplay) : VoiceTranscriptRow {
        override val key get() = "voiceTextReply-${answer.requestId}"
    }

    data class BackendAnswer(val answer: VoiceBackendAnswerDisplay, val requestAnchored: Boolean) : VoiceTranscriptRow {
        override val key get() = "voiceBackendAnswer-${answer.requestId}"
    }
}

internal fun voiceTranscriptRows(
    messages: List<VoiceTranscriptMessage>,
    backendAnswers: List<VoiceBackendAnswerDisplay>,
    showBackendAnswers: Boolean,
): List<VoiceTranscriptRow> {
    val displayedMessages = visibleVoiceTranscript(messages)
    val answers = backendAnswers.filter { it.text.isNotBlank() }
    val textReplies = answers.filter { it.replyInText }.groupBy { it.requestMessageId }
    val requestGroupEnds = buildMap<Long, Long> {
        var requestMessageId: Long? = null
        displayedMessages.forEach { message ->
            if (message.role == VoiceTranscriptRole.USER) requestMessageId = message.id
            requestMessageId?.let { put(it, message.id) }
        }
    }
    val supplemental = if (showBackendAnswers) answers.filterNot { it.replyInText }
        .groupBy { answer -> answer.requestMessageId?.let(requestGroupEnds::get) } else emptyMap()
    return buildList {
        displayedMessages.forEach { message ->
            add(VoiceTranscriptRow.Message(message))
            textReplies[message.id].orEmpty().forEach { add(VoiceTranscriptRow.TextReply(it)) }
            supplemental[message.id].orEmpty().forEach { add(VoiceTranscriptRow.BackendAnswer(it, requestAnchored = true)) }
        }
        // An unknown user-message anchor remains explicit rather than joining an unrelated reply.
        supplemental[null].orEmpty().forEach { add(VoiceTranscriptRow.BackendAnswer(it, requestAnchored = false)) }
    }
}

@Composable
internal fun VoiceTranscriptMessages(
    messages: List<VoiceTranscriptMessage>,
    modifier: Modifier = Modifier,
    fontSize: String = "medium",
    compact: Boolean = false,
    backendAnswers: List<VoiceBackendAnswerDisplay> = emptyList(),
    showBackendAnswers: Boolean = false,
    onAnswerInteraction: () -> Unit = {},
) {
    val rows = remember(messages, backendAnswers, showBackendAnswers) {
        voiceTranscriptRows(messages, backendAnswers, showBackendAnswers)
    }
    VoiceTranscriptRows(rows, fontSize, compact, modifier, onAnswerInteraction)
}

@Composable
internal fun VoiceTranscriptRows(
    rows: List<VoiceTranscriptRow>,
    fontSize: String,
    compact: Boolean,
    modifier: Modifier = Modifier,
    onAnswerInteraction: () -> Unit = {},
) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 12.dp)) {
        rows.forEach { row -> key(row.key) { VoiceTranscriptItem(row, fontSize, compact, onAnswerInteraction) } }
    }
}

@Composable
internal fun VoiceTranscriptItem(
    row: VoiceTranscriptRow,
    fontSize: String,
    compact: Boolean,
    onAnswerInteraction: () -> Unit = {},
) {
    when (row) {
        is VoiceTranscriptRow.Message -> VoiceConversationMessage(row.message.text.trim(),
            row.message.role == VoiceTranscriptRole.USER, fontSize, compact, Modifier.testTag(row.key))
        is VoiceTranscriptRow.TextReply -> VoiceConversationMessage(row.answer.text, false,
            fontSize, compact, Modifier.testTag(row.key))
        is VoiceTranscriptRow.BackendAnswer -> VoiceBackendAnswer(row.answer, fontSize, row.requestAnchored,
            onAnswerInteraction = onAnswerInteraction)
    }
}

@Composable
private fun VoiceConversationMessage(
    text: String, user: Boolean, fontSize: String, compact: Boolean, modifier: Modifier,
) {
    val metrics = conversationBodyMetrics(fontSize)
    Surface(
        modifier = modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
        shape = conversationBubbleShape(user), color = conversationBubbleColor(user),
        border = conversationBubbleBorder(user), contentColor = conversationBubbleTextColor(user),
        tonalElevation = 0.dp,
    ) {
        Column(Modifier.padding(conversationBubblePadding(user, compact)),
            verticalArrangement = Arrangement.spacedBy(2.dp), horizontalAlignment = Alignment.Start) {
            SelectionContainer {
                Text(text, style = MaterialTheme.typography.bodyMedium.copy(
                    fontSize = metrics.first, lineHeight = metrics.second))
            }
            Text(stringResource(if (user) R.string.voice_transcript_user else R.string.voice_transcript_assistant),
                style = MaterialTheme.typography.labelSmall,
                color = conversationBubbleTextColor(user).copy(alpha = 0.55f))
        }
    }
}

@Composable
private fun VoiceBackendAnswer(
    answer: VoiceBackendAnswerDisplay,
    fontSize: String,
    requestAnchored: Boolean,
    modifier: Modifier = Modifier,
    onAnswerInteraction: () -> Unit,
) {
    var expanded by rememberSaveable(answer.requestId) { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val isAmoled = isAmoledTheme()
    val expandLabel = stringResource(if (expanded) R.string.chat_collapse else R.string.chat_expand)
    Surface(
        modifier = modifier.fillMaxWidth().testTag("voiceBackendAnswer-" + answer.requestId),
        shape = conversationBubbleShape(user = false),
        color = if (isAmoled) Color.Black else MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isAmoled) 0.75f else 0.9f)),
        tonalElevation = 0.dp,
    ) {
        Column {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).heightIn(min = 64.dp)
                    .testTag("voiceBackendAnswerToggle-" + answer.requestId)
                    .semantics { stateDescription = expandLabel }
                    .clickable(role = Role.Button, onClickLabel = expandLabel) {
                        onAnswerInteraction()
                        expanded = !expanded
                    }.padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Lucide.Bot, contentDescription = null, modifier = Modifier.size(20.dp),
                        tint = MaterialTheme.colorScheme.primary)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(stringResource(R.string.voice_backend_answer),
                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(answer.modelLabel, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = if (expanded) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis)
                    }
                    Icon(if (expanded) Lucide.ChevronUp else Lucide.ChevronDown, contentDescription = null,
                        modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                IconButton(onClick = {
                    onAnswerInteraction()
                    clipboard.setText(AnnotatedString(answer.text))
                    Toast.makeText(context, R.string.chat_copied_clipboard, Toast.LENGTH_SHORT).show()
                }, modifier = Modifier.size(48.dp).testTag("voiceBackendAnswerCopy-" + answer.requestId)) {
                    Icon(Lucide.Copy, contentDescription = stringResource(R.string.chat_copy),
                        modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            // Without an exact visible request, retain the context even while the answer is collapsed.
            if (!requestAnchored) {
                VoiceBackendAnswerRequest(answer, maxLines = if (expanded) Int.MAX_VALUE else 2,
                    modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 12.dp))
            }
            AnimatedVisibility(
                visible = expanded,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically(),
            ) {
                Column(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 12.dp)
                    .testTag("voiceBackendAnswerBody-" + answer.requestId),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    CompositionLocalProvider(LocalChatFontSize provides fontSize) {
                        MarkdownContent(answer.text, MaterialTheme.colorScheme.onSurface, isUser = false,
                            allowServerFileLinks = false, allowImageSaving = false)
                    }
                    if (requestAnchored) VoiceBackendAnswerRequest(answer)
                }
            }
        }
    }
}

@Composable
private fun VoiceBackendAnswerRequest(
    answer: VoiceBackendAnswerDisplay,
    modifier: Modifier = Modifier,
    maxLines: Int = Int.MAX_VALUE,
) {
    SelectionContainer(modifier.fillMaxWidth().testTag("voiceBackendAnswerRequest-" + answer.requestId)) {
        Text(stringResource(R.string.voice_backend_answer_request, answer.requestText),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = maxLines, overflow = TextOverflow.Ellipsis)
    }
}
