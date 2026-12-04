package dev.minios.ocremote.ui.screens.server

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.ArrowDownToLine
import com.composables.icons.lucide.Lucide
import dev.minios.ocremote.R
import dev.minios.ocremote.ui.components.backIcon
import kotlinx.coroutines.launch

/** A read-only page in the same voice window: opening it never detaches from the current call. */
@Composable
internal fun VoiceTranscriptReader(
    rows: List<VoiceTranscriptRow>,
    title: String,
    listState: LazyListState,
    fontSize: String,
    compactMessages: Boolean,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val label = stringResource(R.string.voice_call_transcript)
    Column(modifier.fillMaxSize().testTag("voiceTranscriptReader").semantics { paneTitle = label }) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onBack, Modifier.size(48.dp).testTag("voiceTranscriptBack")) {
                Icon(backIcon(), stringResource(R.string.back))
            }
            Column(Modifier.weight(1f).padding(horizontal = 4.dp)) {
                Text(
                    label,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.semantics { heading() },
                )
                Text(title, style = MaterialTheme.typography.bodySmall, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            IconButton(
                onClick = {
                    // A trailing item reaches the end even when the final answer is taller than the viewport.
                    scope.launch { listState.scrollToItem(rows.size) }
                },
                modifier = Modifier.size(48.dp).testTag("voiceTranscriptLatest"),
                enabled = listState.canScrollForward,
            ) { Icon(Lucide.ArrowDownToLine, stringResource(R.string.voice_transcript_latest)) }
        }
        HorizontalDivider()
        if (rows.isEmpty()) {
            Text(stringResource(R.string.voice_transcript_unavailable), Modifier.padding(16.dp),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            // No auto-follow here: stable keys keep the reader at the same turn when another
            // turn arrives, an earlier partial is revised, or older turns are evicted.
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f).testTag("voiceTranscriptReaderList"),
                state = listState,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(if (compactMessages) 8.dp else 12.dp),
            ) {
                items(rows, key = { it.key }) { row ->
                    VoiceTranscriptItem(row, fontSize, compactMessages)
                }
                item(key = "voiceTranscriptEnd") { Spacer(Modifier.height(1.dp)) }
            }
        }
    }
}
