package dev.minios.ocremote.ui.components

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.R

@Composable
fun SessionTabsButton(count: Int, onClick: () -> Unit) {
    if (!LocalSessionFeatures.current.tabs) return
    val description = stringResource(R.string.session_tabs_count, count)
    IconButton(onClick = onClick) {
        Box(
            modifier = Modifier.clearAndSetSemantics { contentDescription = description }
                .defaultMinSize(minWidth = 23.dp, minHeight = 23.dp)
                .border(1.8.dp, LocalContentColor.current, RoundedCornerShape(5.dp))
                .padding(horizontal = 2.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(if (count > 99) "99+" else count.toString(), maxLines = 1, style = MaterialTheme.typography.labelSmall)
        }
    }
}
