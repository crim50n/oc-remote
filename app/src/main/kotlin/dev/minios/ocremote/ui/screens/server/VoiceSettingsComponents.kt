package dev.minios.ocremote.ui.screens.server

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.*
import dev.minios.ocremote.R

@Composable
internal fun VoiceSettingSection(title: String, icon: ImageVector, content: @Composable ColumnScope.() -> Unit) {
    Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(icon, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary)
                Text(title, style = MaterialTheme.typography.titleMedium)
            }
            content()
        }
    }
}

@Composable
internal fun VoiceSettingField(label: String, value: String, enabled: Boolean, onClick: () -> Unit,
    modifier: Modifier = Modifier) {
    OutlinedCard(onClick = onClick, enabled = enabled, modifier = modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(value, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Icon(Lucide.ChevronDown, null, Modifier.size(20.dp))
        }
    }
}

@Composable
internal fun <T> VoiceSourceChoice(label: String, selected: T, choices: List<Pair<T, String>>,
    enabled: Boolean, choose: (T) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    LaunchedEffect(enabled, selected) { expanded = false }
    VoiceSettingField(label, choices.single { it.first == selected }.second, enabled, { expanded = true })
    if (expanded && enabled) VoiceChoiceDialog(label, { expanded = false },
        selectedIndex = choices.indexOfFirst { it.first == selected }) {
        choices.forEach { (id, title) ->
            item(key = id.toString()) {
                VoiceChoiceRow(title, selected = id == selected, enabled = enabled) {
                    expanded = false
                    choose(id)
                }
            }
        }
    }
}

/** The same key UI for voice and text. Parent key(scope) binds every action to its credential store. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun VoiceKeySettings(phone: VoicePhoneAccessState, enabled: Boolean,
    deleteHint: String, submit: (CharArray, Boolean) -> Unit, delete: () -> Unit) {
    var editing by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    LaunchedEffect(enabled) { if (!enabled) { editing = false; deleting = false } }
    val busy = phone.busy || phone.saved == VoiceSavedKeyStatus.UNKNOWN && !phone.oneCallReady
    val status = when {
        busy -> R.string.voice_key_loading
        phone.oneCallReady -> R.string.voice_once_ready
        phone.useSaved && phone.saved == VoiceSavedKeyStatus.AVAILABLE -> R.string.voice_saved_selected
        phone.saved == VoiceSavedKeyStatus.CORRUPT -> R.string.voice_saved_corrupt
        phone.saved == VoiceSavedKeyStatus.AVAILABLE -> R.string.voice_saved_on_device
        else -> R.string.voice_saved_missing
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (busy) dev.minios.ocremote.ui.components.LoadingIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        else Icon(if (phone.ready) Lucide.CircleCheck else Lucide.KeyRound, null, Modifier.size(18.dp),
            tint = MaterialTheme.colorScheme.primary)
        Text(stringResource(status), style = MaterialTheme.typography.bodySmall)
    }
    phone.problem?.let { problem ->
        val error = when (problem) {
            VoiceKeyProblem.INVALID -> R.string.voice_invalid_key
            VoiceKeyProblem.CORRUPT -> R.string.voice_saved_corrupt
            VoiceKeyProblem.MISSING -> R.string.voice_saved_missing
            VoiceKeyProblem.STORAGE -> R.string.voice_key_storage_error
        }
        if (error != status) Text(stringResource(error), color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall)
    }
    val showEditor = editing || !phone.ready && !busy
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (phone.ready || editing) TextButton(onClick = { editing = !editing }, enabled = enabled && !busy) {
            Text(stringResource(if (editing) R.string.cancel else R.string.voice_edit_key))
        }
        if (phone.saved in setOf(VoiceSavedKeyStatus.AVAILABLE, VoiceSavedKeyStatus.CORRUPT))
            TextButton(onClick = { deleting = true }, enabled = enabled && !busy) { Text(stringResource(R.string.voice_delete_key)) }
    }
    if (showEditor) VoiceKeyEntry(enabled && !busy, phone.saved == VoiceSavedKeyStatus.AVAILABLE,
        submit = { input, save -> editing = false; submit(input, save) })
    if (deleting && enabled) VoiceSettingsFormDialog(
        title = stringResource(R.string.voice_delete_key), onDismissRequest = { deleting = false },
        confirmText = stringResource(R.string.delete), confirmEnabled = !busy, destructive = true,
        onConfirm = { deleting = false; delete() },
    ) { Text(deleteHint, style = MaterialTheme.typography.bodyMedium) }
}
