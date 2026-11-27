package dev.minios.ocremote.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.Check
import com.composables.icons.lucide.Lucide
import dev.minios.ocremote.R

/** A settings list that applies a single choice immediately, with no separate confirm action. */
@Composable
internal fun <K> AppSettingsPickerDialog(
    title: String,
    options: List<Pair<K, String>>,
    selectedKey: K,
    onSelect: (K) -> Unit,
    onDismiss: () -> Unit,
    maxHeight: Int = 480,
    leadingContent: (@Composable (K) -> Unit)? = null,
    enabled: Boolean = true,
    errorMessage: String? = null,
) {
    val listState = rememberLazyListState()
    val selectedIndex = options.indexOfFirst { it.first == selectedKey }
    LaunchedEffect(selectedIndex, errorMessage) {
        when {
            errorMessage != null -> listState.scrollToItem(0)
            selectedIndex >= 0 -> listState.scrollToItem(selectedIndex)
        }
    }

    AppSettingsDialogLayout(
        title = title,
        onDismissRequest = { if (enabled) onDismiss() },
        maxHeight = maxHeight.dp,
        actions = {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                AppSecondaryButton(onClick = { if (enabled) onDismiss() }, enabled = enabled) {
                    Text(stringResource(R.string.cancel))
                }
            }
        },
    ) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxWidth().weight(1f, fill = false)
                .padding(horizontal = 12.dp).selectableGroup(),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            if (errorMessage != null) item {
                Text(
                    text = errorMessage,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            items(options, key = { it.first.toString() }) { (key, label) ->
                SettingsPickerOption(
                    label = label,
                    selected = key == selectedKey,
                    enabled = enabled,
                    onClick = { if (enabled) onSelect(key) },
                    leadingContent = { leadingContent?.invoke(key) },
                )
            }
        }
    }
}

@Composable
private fun SettingsPickerOption(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    leadingContent: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val outline = if (selected && isAmoledTheme()) {
        Modifier.border(1.dp, colors.primary.copy(alpha = if (enabled) 0.72f else 0.38f), AppPickerItemShape)
    } else Modifier
    Row(
        modifier = Modifier.fillMaxWidth().clip(AppPickerItemShape)
            .background(if (selected) appSelectedItemColor() else Color.Transparent)
            .then(outline)
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .heightIn(min = 48.dp)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        leadingContent()
        Text(
            text = label,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyLarge,
            color = when {
                !enabled -> colors.onSurface.copy(alpha = 0.38f)
                selected -> colors.primary
                else -> colors.onSurface
            },
        )
        if (selected) {
            Icon(
                Lucide.Check,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = colors.primary.copy(alpha = if (enabled) 1f else 0.38f),
            )
        } else {
            Spacer(Modifier.size(20.dp))
        }
    }
}
