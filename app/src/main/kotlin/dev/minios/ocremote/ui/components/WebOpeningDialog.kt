package dev.minios.ocremote.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.Globe
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.CircleHelp
import com.composables.icons.lucide.Smartphone
import com.composables.icons.lucide.ChevronRight
import com.composables.icons.lucide.X
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.WebOpeningPreference

internal fun WebOpeningPreference.label(): Int = when (this) {
    WebOpeningPreference.ASK -> R.string.web_opening_ask
    WebOpeningPreference.IN_APP -> R.string.web_opening_in_app
    WebOpeningPreference.EXTERNAL_BROWSER -> R.string.web_opening_external
}

@Composable
internal fun WebOpeningChoiceDialog(
    onChoose: (WebOpeningPreference, Boolean) -> Unit,
    onDismiss: () -> Unit,
    busy: Boolean = false,
    failed: Boolean = false,
) {
    var rememberChoice by rememberSaveable { mutableStateOf(false) }
    AppDialog(onDismissRequest = { if (!busy) onDismiss() }) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.settings_web_opening), style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
                IconButton(onClick = onDismiss, enabled = !busy) {
                    Icon(Lucide.X, stringResource(R.string.cancel), Modifier.size(20.dp))
                }
            }
            if (failed) Text(stringResource(R.string.web_opening_failed), color = MaterialTheme.colorScheme.error)
            WebOpeningChoiceRow(WebOpeningPreference.IN_APP, Lucide.Smartphone, !busy) {
                onChoose(WebOpeningPreference.IN_APP, rememberChoice)
            }
            WebOpeningChoiceRow(WebOpeningPreference.EXTERNAL_BROWSER, Lucide.Globe, !busy) {
                onChoose(WebOpeningPreference.EXTERNAL_BROWSER, rememberChoice)
            }
            Text(stringResource(R.string.web_opening_browser_auth),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
            Row(Modifier.fillMaxWidth().clip(AppCardShape)
                .toggleable(rememberChoice, enabled = !busy, role = Role.Checkbox,
                    onValueChange = { rememberChoice = it })
                .heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Checkbox(rememberChoice, onCheckedChange = null, enabled = !busy, modifier = Modifier.size(24.dp))
                Spacer(Modifier.width(16.dp))
                Text(stringResource(R.string.web_opening_remember), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun WebOpeningChoiceRow(
    preference: WebOpeningPreference,
    icon: ImageVector,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().clip(AppCardShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .heightIn(min = 56.dp).padding(vertical = 12.dp, horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(24.dp),
            tint = MaterialTheme.colorScheme.primary.copy(alpha = if (enabled) 1f else 0.38f))
        Spacer(Modifier.width(16.dp))
        Text(stringResource(preference.label()), style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else 0.38f),
            modifier = Modifier.weight(1f))
        Spacer(Modifier.width(12.dp))
        Icon(Lucide.ChevronRight, contentDescription = null, modifier = Modifier.size(18.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (enabled) 1f else 0.38f))
    }
}

@Composable
private fun WebOpeningRow(
    preference: WebOpeningPreference,
    icon: ImageVector,
    enabled: Boolean,
    selected: Boolean? = null,
    onClick: () -> Unit,
) {
    ListItem(
        headlineContent = { Text(stringResource(preference.label())) },
        leadingContent = { Icon(icon, contentDescription = null) },
        trailingContent = selected?.let { { RadioButton(it, onClick = null, enabled = enabled) } },
        modifier = Modifier.clickable(enabled = enabled, onClick = onClick),
    )
}

@Composable
internal fun WebOpeningPreferenceDialog(
    current: WebOpeningPreference,
    onSelected: (WebOpeningPreference) -> Unit,
    onDismiss: () -> Unit,
    busy: Boolean = false,
    failed: Boolean = false,
) {
    AppDialog(onDismissRequest = { if (!busy) onDismiss() }) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.settings_web_opening), style = MaterialTheme.typography.titleLarge)
            if (failed) Text(stringResource(R.string.web_opening_save_failed), color = MaterialTheme.colorScheme.error)
            WebOpeningPreference.entries.forEach { preference ->
                val icon = when (preference) {
                    WebOpeningPreference.ASK -> Lucide.CircleHelp
                    WebOpeningPreference.IN_APP -> Lucide.Smartphone
                    WebOpeningPreference.EXTERNAL_BROWSER -> Lucide.Globe
                }
                WebOpeningRow(preference, icon, !busy, current == preference) { onSelected(preference) }
            }
            TextButton(onClick = onDismiss, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.cancel))
            }
        }
    }
}
