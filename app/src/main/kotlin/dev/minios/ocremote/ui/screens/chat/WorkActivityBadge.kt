package dev.minios.ocremote.ui.screens.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.ui.components.isAmoledTheme

/** Decorative activity only, never fabricated progress or an estimate of work remaining. */
@Composable
internal fun WorkActivityPulse(modifier: Modifier = Modifier) {
    dev.minios.ocremote.ui.components.ActivityIndicator(
        modifier, width = 22.dp, height = 14.dp, color = MaterialTheme.colorScheme.primary,
    )
}

internal val LocalFloatingBadgeBackground = staticCompositionLocalOf<Modifier?> { null }

@Composable
internal fun WorkActivityBadge(text: String, description: String, icon: ImageVector, active: Boolean,
     modifier: Modifier = Modifier, maxLines: Int = 1, onClick: (() -> Unit)? = null) {
    val amoled = isAmoledTheme()
    val background = LocalFloatingBadgeBackground.current
    val shape = RoundedCornerShape(12.dp)
    Surface(modifier = modifier.clip(shape).then(background ?: Modifier)
        .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
        .semantics(mergeDescendants = true) { contentDescription = description },
        shape = shape,
        color = if (background != null) Color.Transparent else if (amoled) MaterialTheme.colorScheme.background else MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.6f),
        border = if (amoled) BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)) else null) {
        Row(Modifier.heightIn(min = 40.dp).padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(text, style = MaterialTheme.typography.labelMedium, maxLines = maxLines,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            if (active) WorkActivityPulse()
        }
    }
}
