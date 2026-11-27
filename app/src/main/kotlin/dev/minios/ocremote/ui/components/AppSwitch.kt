package dev.minios.ocremote.ui.components

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color

/** Common switch treatment; pass null when the surrounding settings row owns the toggle. */
@Composable
internal fun AppSwitch(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val colors = if (isAmoledTheme()) {
        val scheme = MaterialTheme.colorScheme
        SwitchDefaults.colors(
            checkedThumbColor = scheme.primary,
            checkedTrackColor = Color.Black,
            checkedBorderColor = scheme.primary.copy(alpha = 0.8f),
            uncheckedThumbColor = scheme.outline,
            uncheckedTrackColor = Color.Black,
            uncheckedBorderColor = scheme.outlineVariant.copy(alpha = 0.8f),
        )
    } else {
        SwitchDefaults.colors()
    }
    Switch(
        checked = checked,
        onCheckedChange = onCheckedChange,
        modifier = modifier,
        enabled = enabled,
        colors = colors,
    )
}
