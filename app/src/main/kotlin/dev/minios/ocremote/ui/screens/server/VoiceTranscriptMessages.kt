package dev.minios.ocremote.ui.screens.server

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.ChevronDown
import com.composables.icons.lucide.ChevronUp
import com.composables.icons.lucide.Copy
import com.composables.icons.lucide.Lucide
import dev.minios.ocremote.R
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

/** One spoken conversation with optional final answers grouped by their original user request. */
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
    val metrics = conversationBodyMetrics(fontSize)
    val displayedMessages = visibleVoiceTranscript(messages)
    val answers = if (showBackendAnswers) backendAnswers.filter { it.text.isNotBlank() } else emptyList()
    val requestGroupEnds = buildMap<Long, Long> {
        var requestMessageId: Long? = null
        displayedMessages.forEach { message ->
            if (message.role == VoiceTranscriptRole.USER) requestMessageId = message.id
            requestMessageId?.let { put(it, message.id) }
        }
    }
    val supplemental = answers.groupBy { answer -> answer.requestMessageId?.let(requestGroupEnds::get) }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 12.dp)) {
        displayedMessages.forEach { message ->
            key(message.id) {
                val user = message.role == VoiceTranscriptRole.USER
                Surface(
                    modifier = Modifier.fillMaxWidth().testTag("voiceTranscriptMessage-${message.id}")
                        .semantics(mergeDescendants = true) {},
                    shape = conversationBubbleShape(user), color = conversationBubbleColor(user),
                    border = conversationBubbleBorder(user), contentColor = conversationBubbleTextColor(user), tonalElevation = 0.dp,
                ) {
                    Column(Modifier.padding(conversationBubblePadding(user, compact)),
                        verticalArrangement = Arrangement.spacedBy(2.dp), horizontalAlignment = Alignment.Start) {
                        SelectionContainer {
                            Text(message.text.trim(), style = MaterialTheme.typography.bodyMedium.copy(
                                fontSize = metrics.first, lineHeight = metrics.second))
                        }
                        Text(stringResource(if (user) R.string.voice_transcript_user else R.string.voice_transcript_assistant),
                            style = MaterialTheme.typography.labelSmall,
                            color = conversationBubbleTextColor(user).copy(alpha = 0.55f))
                    }
                }
            }
            supplemental[message.id].orEmpty().forEach { answer -> key(answer.requestId) {
                VoiceBackendAnswer(answer, fontSize,
                    modifier = Modifier.padding(horizontal = 12.dp), onAnswerInteraction = onAnswerInteraction)
            } }
        }
        // An unknown user-message anchor remains explicit rather than joining an unrelated reply.
        supplemental[null].orEmpty().forEach { answer -> key(answer.requestId) {
            VoiceBackendAnswer(answer, fontSize,
                modifier = Modifier.padding(horizontal = 12.dp), onAnswerInteraction = onAnswerInteraction)
        } }
    }
}

@Composable
private fun VoiceBackendAnswer(
    answer: VoiceBackendAnswerDisplay,
    fontSize: String,
    modifier: Modifier = Modifier,
    onAnswerInteraction: () -> Unit,
) {
    var expanded by rememberSaveable(answer.requestId) { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val expandLabel = stringResource(if (expanded) R.string.chat_collapse else R.string.chat_expand)
    Column(modifier.fillMaxWidth().testTag("voiceBackendAnswer-" + answer.requestId),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        HorizontalDivider(Modifier.padding(top = 8.dp),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).heightIn(min = 48.dp)
                .testTag("voiceBackendAnswerToggle-" + answer.requestId)
                .semantics { stateDescription = expandLabel }
                .clickable(role = Role.Button, onClickLabel = expandLabel) {
                    onAnswerInteraction()
                    expanded = !expanded
                }.padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(stringResource(R.string.voice_backend_answer), style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(answer.modelLabel, style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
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
                    modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        SelectionContainer {
            Text(stringResource(R.string.voice_backend_answer_request, answer.requestText),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = if (expanded) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis)
        }
        if (expanded) {
            Column(Modifier.fillMaxWidth().padding(top = 4.dp).testTag("voiceBackendAnswerBody-" + answer.requestId)) {
                CompositionLocalProvider(LocalChatFontSize provides fontSize) {
                    MarkdownContent(answer.text, MaterialTheme.colorScheme.onSurface, isUser = false,
                        allowServerFileLinks = false, allowImageSaving = false)
                }
            }
        }
    }
}
