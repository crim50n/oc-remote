package dev.minios.ocremote.ui.screens.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.R
import dev.minios.ocremote.ui.components.rememberActivityPhase
import kotlin.math.cos

@Composable
internal fun ChatHistorySkeleton(loadingConversation: Boolean, modifier: Modifier = Modifier) {
    val placeholderColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f)
    val shape = RoundedCornerShape(14.dp)
    val phase = rememberActivityPhase(active = loadingConversation)
    val pulse = Modifier.graphicsLayer {
        alpha = 0.75f + 0.25f * (1f - cos(phase.value)) / 2f
    }
    Column(
        modifier = modifier.fillMaxWidth().testTag("chat-history-skeleton").padding(20.dp),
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
        Box(Modifier.align(Alignment.End).fillMaxWidth(0.46f).height(36.dp).then(pulse).background(placeholderColor, shape))
        Box(Modifier.fillMaxWidth(0.76f).height(58.dp).then(pulse).background(placeholderColor, shape))
        Box(Modifier.align(Alignment.End).fillMaxWidth(0.61f).height(42.dp).then(pulse).background(placeholderColor, shape))
    }
}
