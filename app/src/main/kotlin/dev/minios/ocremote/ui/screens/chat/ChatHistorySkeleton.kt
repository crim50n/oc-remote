package dev.minios.ocremote.ui.screens.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.R
import dev.minios.ocremote.ui.components.skeletonPulse

@Composable
internal fun ChatHistorySkeleton(
    loadingConversation: Boolean,
    phase: State<Float>,
    modifier: Modifier = Modifier,
    handoff: ChatHistoryHandoff? = null,
) {
    val placeholderColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.16f)
    val shape = RoundedCornerShape(14.dp)
    Column(
        modifier = modifier.fillMaxWidth().fillMaxHeight().testTag("chat-history-skeleton")
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // During connection the banner already states the phase; these blocks are decorative.
        if (loadingConversation) {
            Text(
                text = stringResource(R.string.chat_history_loading),
                modifier = Modifier.align(Alignment.CenterHorizontally)
                    .semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().testTag("chat-history-skeleton-bubbles")) {
            val count = ((maxHeight + 12.dp) / 64.dp).toInt().coerceIn(1, 16)
            val rowCap = (maxHeight - 12.dp * (count - 1)) / count
            if (handoff != null) SideEffect {
                handoff.phase = phase
                handoff.trimGeneric(count)
            }
            Column(Modifier.fillMaxWidth().fillMaxHeight(), verticalArrangement = Arrangement.SpaceBetween) {
                repeat(count) { index ->
                    val width = when (index % 4) { 0 -> 0.46f; 1 -> 0.76f; 2 -> 0.61f; else -> 0.84f }
                    val height = when (index % 4) { 0 -> 36.dp; 1 -> 58.dp; 2 -> 42.dp; else -> 52.dp }
                    Box(
                        Modifier.align(if (index % 2 == 0) Alignment.End else Alignment.Start)
                            .fillMaxWidth(width).height(minOf(height, rowCap))
                            .testTag("chat-history-skeleton-bubble")
                            .then(if (handoff != null) Modifier.onGloballyPositioned {
                                handoff.recordGeneric(index, it.boundsInRoot())
                            } else Modifier)
                            .skeletonPulse(phase, offset = index * 0.42f).background(placeholderColor, shape),
                    )
                }
            }
        }
    }
}
