package dev.minios.ocremote.ui.components

import com.composables.icons.lucide.*

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.R

@Composable
fun ServerConnectionBanner(
    connecting: Boolean,
    onConnect: () -> Unit,
    modifier: Modifier = Modifier,
    canConnect: Boolean = true,
    containerColor: Color = if (isAmoledTheme()) Color.Black else MaterialTheme.colorScheme.surfaceContainer,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = containerColor,
    ) {
        Column {
            BoxWithConstraints(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp)) {
                val actionMaxWidth = maxWidth * 0.48f
                Row(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (connecting) {
                        ConnectionIndicator(
                            modifier = Modifier.size(18.dp),
                            color = MaterialTheme.colorScheme.primary,
                            announceProgress = false,
                        )
                    } else {
                        Icon(
                            imageVector = Lucide.CloudOff,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    Text(
                        text = stringResource(
                            if (connecting) R.string.home_connecting else R.string.chat_server_disconnected,
                        ),
                        modifier = Modifier.weight(1f).padding(vertical = 6.dp)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    if (!connecting) {
                        TextButton(
                            onClick = onConnect,
                            enabled = canConnect,
                            modifier = Modifier.widthIn(max = actionMaxWidth).heightIn(min = 48.dp),
                        ) {
                            Text(stringResource(R.string.connect))
                        }
                    }
                }
            }
            HorizontalDivider()
        }
    }
}
