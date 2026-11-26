package dev.minios.ocremote.ui.screens.server

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.Check
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Plus
import dev.minios.ocremote.R
import dev.minios.ocremote.ui.components.AppPickerItemShape
import dev.minios.ocremote.ui.components.AppPrimaryButton
import dev.minios.ocremote.ui.components.AppSecondaryButton
import dev.minios.ocremote.ui.components.AppSettingsDialog
import dev.minios.ocremote.ui.components.AppSettingsDialogLayout
import dev.minios.ocremote.ui.components.appSelectedItemColor
import dev.minios.ocremote.ui.components.isAmoledTheme

/** Same shell, title, spacing and selection treatment as SettingsPickerDialog. */
@Composable
internal fun VoiceChoiceDialog(
    title: String,
    onDismissRequest: () -> Unit,
    closeText: String = stringResource(R.string.close),
    selectedIndex: Int = 0,
    content: LazyListScope.() -> Unit,
) {
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = selectedIndex.coerceAtLeast(0))
    AppSettingsDialogLayout(
        title, onDismissRequest,
        modifier = Modifier.testTag("voiceSettingsDialog"),
        maxHeight = 480.dp,
        titleModifier = Modifier.testTag("voiceSettingsDialogTitle"),
        actionsModifier = Modifier.testTag("voiceSettingsDialogActions"),
        actions = {
            AppSecondaryButton(onClick = onDismissRequest, modifier = Modifier.testTag("voiceSettingsDialogClose")) {
                Text(closeText)
            }
        },
    ) {
        LazyColumn(state = listState,
            modifier = Modifier.fillMaxWidth().weight(1f, fill = false).padding(horizontal = 12.dp)
                .selectableGroup().testTag("voiceSettingsChoices"),
            verticalArrangement = Arrangement.spacedBy(2.dp), content = content)
    }
}

/** Forms and confirmations share the app shell; only their body scrolls, not the actions. */
@Composable
internal fun VoiceSettingsFormDialog(
    title: String,
    onDismissRequest: () -> Unit,
    confirmText: String,
    onConfirm: () -> Unit,
    confirmEnabled: Boolean = true,
    dismissEnabled: Boolean = true,
    destructive: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    AppSettingsDialog(
        title, onDismissRequest,
        modifier = Modifier.testTag("voiceSettingsDialog"),
        titleModifier = Modifier.testTag("voiceSettingsDialogTitle"),
        actionsModifier = Modifier.testTag("voiceSettingsDialogActions"),
        actions = {
            AppSecondaryButton(onClick = onDismissRequest, enabled = dismissEnabled) {
                Text(stringResource(R.string.cancel))
            }
            AppPrimaryButton(onClick = onConfirm, enabled = confirmEnabled, destructive = destructive) {
                Text(confirmText)
            }
        },
        content = content,
    )
}

/** Full-height, full-width options, with a trailing check instead of a stack of radio cards. */
@Composable
internal fun VoiceChoiceRow(title: String, subtitle: String? = null, selected: Boolean, enabled: Boolean,
    onClick: () -> Unit) {
    val alpha = if (enabled) 1f else 0.38f
    Row(Modifier.fillMaxWidth().clip(AppPickerItemShape)
        .background(if (selected) appSelectedItemColor() else Color.Transparent)
        .then(if (selected && isAmoledTheme()) Modifier.border(1.dp,
            MaterialTheme.colorScheme.primary.copy(alpha = 0.72f), AppPickerItemShape) else Modifier)
        .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
        .heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge,
                color = (if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                    .copy(alpha = alpha))
            subtitle?.let { Text(it, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = alpha)) }
        }
        if (selected) Icon(Lucide.Check, null, Modifier.size(20.dp),
            tint = MaterialTheme.colorScheme.primary.copy(alpha = alpha))
        else Spacer(Modifier.size(20.dp))
    }
}

@Composable
internal fun VoiceActionRow(title: String, enabled: Boolean = true, subtitle: String? = null,
    icon: ImageVector = Lucide.Plus, onClick: () -> Unit) {
    val alpha = if (enabled) 1f else 0.38f
    Row(Modifier.fillMaxWidth().clip(AppPickerItemShape)
        .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
        .heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.primary.copy(alpha = alpha))
            subtitle?.let { Text(it, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = alpha)) }
        }
        Icon(icon, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary.copy(alpha = alpha))
    }
}

/** Keep refresh/account actions on one text edge, without squeezing long translations. */
@Composable
internal fun VoiceSettingsAction(
    text: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    TextButton(onClick = onClick, enabled = enabled, modifier = modifier.fillMaxWidth().heightIn(min = 48.dp),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) {
        Text(text, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Start)
    }
}
