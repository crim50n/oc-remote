package dev.minios.ocremote.ui.screens.server

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.Check
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Plus
import dev.minios.ocremote.R
import dev.minios.ocremote.ui.components.AppDialog
import dev.minios.ocremote.ui.components.AppPickerItemShape
import dev.minios.ocremote.ui.components.AppPrimaryButton
import dev.minios.ocremote.ui.components.AppSecondaryButton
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
    AppDialog(onDismissRequest = onDismissRequest,
        modifier = Modifier.fillMaxWidth().heightIn(max = 480.dp).testTag("voiceSettingsDialog")) {
        VoiceSettingsDialogTitle(title)
        LazyColumn(state = listState,
            modifier = Modifier.fillMaxWidth().weight(1f, fill = false).padding(horizontal = 12.dp)
                .selectableGroup().testTag("voiceSettingsChoices"),
            verticalArrangement = Arrangement.spacedBy(2.dp), content = content)
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
            .testTag("voiceSettingsDialogActions"), horizontalArrangement = Arrangement.End) {
            AppSecondaryButton(onClick = onDismissRequest) { Text(closeText) }
        }
    }
}

/** Forms and confirmations share the app shell; only their body scrolls, not the actions. */
@OptIn(ExperimentalLayoutApi::class)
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
    AppDialog(onDismissRequest = onDismissRequest,
        modifier = Modifier.fillMaxWidth().heightIn(max = 620.dp).testTag("voiceSettingsDialog")) {
        VoiceSettingsDialogTitle(title)
        Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
        FlowRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
            .testTag("voiceSettingsDialogActions"),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            AppSecondaryButton(onClick = onDismissRequest, enabled = dismissEnabled) {
                Text(stringResource(R.string.cancel))
            }
            AppPrimaryButton(onClick = onConfirm, enabled = confirmEnabled, destructive = destructive) {
                Text(confirmText)
            }
        }
    }
}

@Composable
private fun VoiceSettingsDialogTitle(title: String) {
    Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 20.dp, bottom = 8.dp)
            .testTag("voiceSettingsDialogTitle").semantics { heading() })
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
internal fun VoiceSettingsAction(text: String, onClick: () -> Unit, enabled: Boolean = true) {
    TextButton(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) {
        Text(text, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Start)
    }
}
