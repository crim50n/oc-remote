package dev.minios.ocremote.ui.screens.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.ChevronRight
import com.composables.icons.lucide.Lucide
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.SubagentJob
import dev.minios.ocremote.ui.components.AppDialog
import dev.minios.ocremote.ui.components.AppPickerItemShape
import dev.minios.ocremote.ui.components.AppSecondaryButton

/** Same live scoped jobs as the badge; no remembered list or second network snapshot. */
@Composable
internal fun BackgroundAgentsDialog(
    jobs: List<SubagentJob>,
    onDismiss: () -> Unit,
    onOpenSession: (String) -> Unit,
) {
    AppDialog(onDismissRequest = onDismiss,
        modifier = Modifier.fillMaxWidth().heightIn(max = 600.dp).testTag("background-agents-dialog")) {
        Text(stringResource(R.string.chat_background_agents_compact, jobs.size),
            Modifier.padding(start = 24.dp, end = 24.dp, top = 20.dp, bottom = 8.dp)
                .testTag("background-agents-title"),
            style = MaterialTheme.typography.titleMedium)
        LazyColumn(Modifier.weight(1f, fill = false).fillMaxWidth().testTag("background-agents-list"),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(jobs, key = { it.childSessionId }) { job ->
                val title = job.title?.takeIf(String::isNotBlank)
                    ?: job.description.takeIf(String::isNotBlank)
                    ?: job.agent.takeIf(String::isNotBlank)
                    ?: stringResource(R.string.chat_subagent_session)
                Surface(onClick = { onOpenSession(job.childSessionId) },
                    modifier = Modifier.fillMaxWidth().testTag("background-agent-${job.childSessionId}"),
                    shape = AppPickerItemShape, color = Color.Transparent,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(title, style = MaterialTheme.typography.labelLarge, maxLines = 2,
                            overflow = TextOverflow.Ellipsis)
                        job.description.takeIf { it.isNotBlank() && it != title }?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 3,
                                overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Row(verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            WorkActivityPulse()
                            Text(listOfNotNull(job.agent.takeIf(String::isNotBlank),
                                stringResource(R.string.subagent_status_running)).joinToString(" · "),
                                Modifier.weight(1f), style = MaterialTheme.typography.labelSmall,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Icon(Lucide.ChevronRight, null, Modifier.size(16.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
            .testTag("background-agents-actions"), horizontalArrangement = Arrangement.End) {
            AppSecondaryButton(onClick = onDismiss) { Text(stringResource(R.string.close)) }
        }
    }
}
