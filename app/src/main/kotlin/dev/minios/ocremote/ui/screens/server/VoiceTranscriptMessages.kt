package dev.minios.ocremote.ui.screens.server

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.R
import dev.minios.ocremote.data.voice.VoiceTranscriptMessage
import dev.minios.ocremote.data.voice.VoiceTranscriptRole
import dev.minios.ocremote.data.voice.visibleVoiceTranscript
import dev.minios.ocremote.ui.screens.chat.conversationBubbleShape
import dev.minios.ocremote.ui.screens.chat.conversationBubbleColor
import dev.minios.ocremote.ui.screens.chat.conversationBubbleTextColor
import dev.minios.ocremote.ui.screens.chat.conversationBubbleBorder
import dev.minios.ocremote.ui.screens.chat.conversationBubblePadding
import dev.minios.ocremote.ui.screens.chat.conversationBodyMetrics

/** One user-facing conversation; internal reasoning never supplies a visible assistant bubble. */
@Composable
internal fun VoiceTranscriptMessages(messages: List<VoiceTranscriptMessage>, modifier: Modifier = Modifier,
    fontSize: String = "medium", compact: Boolean = false) {
    val metrics = conversationBodyMetrics(fontSize)
    SelectionContainer {
        Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 12.dp)) {
            visibleVoiceTranscript(messages).forEach { message -> key(message.id) {
                val user = message.role == VoiceTranscriptRole.USER
                Surface(
                    modifier = Modifier.fillMaxWidth().testTag("voiceTranscriptMessage-${message.id}")
                        .semantics(mergeDescendants = true) {},
                    shape = conversationBubbleShape(user), color = conversationBubbleColor(user),
                    border = conversationBubbleBorder(user), contentColor = conversationBubbleTextColor(user), tonalElevation = 0.dp,
                ) {
                    Column(Modifier.padding(conversationBubblePadding(user, compact)),
                        verticalArrangement = Arrangement.spacedBy(2.dp), horizontalAlignment = Alignment.Start) {
                        Text(message.text.trim(), style = MaterialTheme.typography.bodyMedium.copy(
                            fontSize = metrics.first, lineHeight = metrics.second))
                        Text(stringResource(if (user) R.string.voice_transcript_user else R.string.voice_transcript_assistant),
                            style = MaterialTheme.typography.labelSmall,
                            color = conversationBubbleTextColor(user).copy(alpha = 0.55f))
                    }
                }
            } }
        }
    }
}
