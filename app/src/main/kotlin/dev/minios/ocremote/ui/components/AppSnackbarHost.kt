package dev.minios.ocremote.ui.components

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Surface
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.X
import dev.minios.ocremote.R

/** Keep actions below the message so translated labels and large fonts cannot squeeze it. */
@Composable
fun AppSnackbarHost(state: SnackbarHostState, modifier: Modifier = Modifier) {
    SnackbarHost(state, modifier) { data ->
        val shape = MaterialTheme.shapes.medium
        val visuals = data.visuals
        val amoled = isAmoledTheme()
        // One surface owns background AND border; the outer margin is never outlined.
        Surface(
            modifier = Modifier.padding(12.dp).fillMaxWidth().semantics {
                liveRegion = LiveRegionMode.Polite
                dismiss { data.dismiss(); true }
            },
            shape = shape,
            color = if (amoled) Color.Black else MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurface,
            border = if (amoled) BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant) else null,
            shadowElevation = if (amoled) 0.dp else 6.dp,
        ) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(visuals.message, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    if (visuals.withDismissAction) IconButton(onClick = data::dismiss) {
                        Icon(Lucide.X, stringResource(R.string.cancel))
                    }
                }
                visuals.actionLabel?.let { label ->
                    TextButton(onClick = data::performAction, modifier = Modifier.align(Alignment.End),
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.primary)) {
                        Text(label)
                    }
                }
            }
        }
    }
}
