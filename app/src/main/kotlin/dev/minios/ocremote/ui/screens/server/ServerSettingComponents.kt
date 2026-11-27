package dev.minios.ocremote.ui.screens.server

import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.*
import dev.minios.ocremote.R
import dev.minios.ocremote.ui.components.AppPickerItemShape
import dev.minios.ocremote.ui.components.AppSearchShape
import dev.minios.ocremote.ui.components.appAmoledBorder
import dev.minios.ocremote.ui.components.appSelectedItemColor
import dev.minios.ocremote.ui.components.backIcon
import dev.minios.ocremote.ui.components.isAmoledTheme

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ServerSettingsTopBar(title: String, onBack: () -> Unit, actions: @Composable RowScope.() -> Unit = {}) {
    Column {
        TopAppBar(
            title = { Text(title, style = MaterialTheme.typography.titleLarge) },
            navigationIcon = { IconButton(onClick = onBack) { Icon(backIcon(), stringResource(R.string.back)) } },
            actions = actions,
            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
        )
        HorizontalDivider()
    }
}

@Composable
internal fun ServerSettingDialogHeader(
    title: String,
    onClose: () -> Unit,
    actions: @Composable RowScope.() -> Unit = {},
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            title,
            modifier = Modifier.weight(1f).semantics { heading() },
            style = MaterialTheme.typography.titleMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        actions()
        IconButton(onClick = onClose) {
            Icon(Lucide.X, stringResource(R.string.close), Modifier.size(20.dp))
        }
    }
}

@Composable
internal fun ServerSettingCard(inDialog: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        border = appAmoledBorder(0.65f),
        colors = CardDefaults.cardColors(containerColor = when {
            isAmoledTheme() -> Color.Black
            inDialog -> MaterialTheme.colorScheme.surface
            else -> MaterialTheme.colorScheme.surfaceContainerLow
        }),
        content = content,
    )
}

@Composable
internal fun ServerSettingRow(
    title: String,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    subtitle: String? = null,
    subtitleColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    heading: Boolean = false,
    enabled: Boolean = true,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    Row(
        modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 14.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (leading != null) leading()
        else if (icon != null) Icon(
            icon, null, Modifier.size(if (heading) 22.dp else 20.dp),
            tint = if (heading) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Column(Modifier.weight(1f).padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                title,
                modifier = if (heading) Modifier.semantics { heading() } else Modifier,
                style = if (heading) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyMedium,
                color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f),
            )
            if (!subtitle.isNullOrBlank()) ServerSettingNote(subtitle, color = subtitleColor)
        }
        trailing?.invoke(this)
    }
}

@Composable
internal fun ServerSettingChoice(
    title: String,
    selected: Boolean,
    enabled: Boolean,
    subtitle: String? = null,
    onClick: () -> Unit,
) {
    val accent = MaterialTheme.colorScheme.primary
    ServerSettingRow(
        title = title,
        subtitle = subtitle,
        modifier = Modifier.padding(horizontal = 4.dp).clip(AppPickerItemShape)
            .background(if (selected) appSelectedItemColor() else Color.Transparent)
            .then(if (selected && isAmoledTheme()) Modifier.border(1.dp, accent.copy(alpha = 0.72f), AppPickerItemShape)
                else Modifier)
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick),
        enabled = selected || enabled,
        trailing = {
            if (selected) Icon(Lucide.Check, null, Modifier.size(20.dp), tint = accent)
            else Spacer(Modifier.size(20.dp))
        },
    )
}

@Composable
internal fun ServerSettingDivider() {
    HorizontalDivider(Modifier.padding(horizontal = 14.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
}

@Composable
internal fun ServerSettingNote(text: String, modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    Text(text, modifier, style = MaterialTheme.typography.bodySmall, color = color)
}

@Composable
internal fun ServerSettingSearch(
    query: String,
    onQueryChange: (String) -> Unit,
    label: String = stringResource(R.string.websearch_search),
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    fieldModifier: Modifier = Modifier,
) {
    val focus = LocalFocusManager.current
    val textColor = MaterialTheme.colorScheme.onSurface.let { if (enabled) it else it.copy(alpha = 0.38f) }
    val secondaryColor = if (enabled) MaterialTheme.colorScheme.onSurfaceVariant else textColor
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = AppSearchShape,
        color = if (isAmoledTheme()) Color.Black else MaterialTheme.colorScheme.surfaceContainerLow,
        border = appAmoledBorder(),
    ) {
        Row(
            Modifier.heightIn(min = 48.dp).padding(start = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(Lucide.Search, null, Modifier.size(18.dp), tint = secondaryColor)
            BasicTextField(
                value = query,
                onValueChange = onQueryChange,
                modifier = Modifier.weight(1f).then(fieldModifier).semantics { contentDescription = label },
                enabled = enabled,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = textColor),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
                decorationBox = { field ->
                    Box(Modifier.padding(vertical = 8.dp), contentAlignment = Alignment.CenterStart) {
                        if (query.isEmpty()) Text(label, style = MaterialTheme.typography.bodyMedium,
                            color = secondaryColor, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        field()
                    }
                },
            )
            if (query.isNotEmpty()) IconButton(onClick = { onQueryChange("") }, enabled = enabled) {
                Icon(Lucide.X, stringResource(R.string.chat_clear), Modifier.size(18.dp))
            }
        }
    }
}

@Composable
internal fun ServerSettingDisclosure(
    title: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    icon: ImageVector? = null,
) {
    val state = stringResource(if (expanded) R.string.chat_collapse else R.string.chat_expand)
    ServerSettingRow(title, Modifier.clickable(onClick = onToggle).semantics { stateDescription = state }, icon = icon, trailing = {
        Icon(
            if (expanded) Lucide.ChevronUp else Lucide.ChevronDown,
            null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    })
}

@Composable
internal fun ServerSettingDirectory(
    directory: String,
    onChange: ((String) -> Unit)?,
    enabled: Boolean,
    inDialog: Boolean = true,
    onRefresh: (() -> Unit)? = null,
    refreshEnabled: Boolean = enabled,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    // Edits stay visible until the user explicitly collapses this control. A scoped path
    // remains distinguishable from the server default without exposing its full prefix.
    val scopeLabel = directory.trim().trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\')
        .ifBlank { directory.trim() }
    ServerSettingCard(inDialog) {
        ServerSettingDisclosure(
            title = scopeLabel.takeIf { it.isNotBlank() } ?: stringResource(R.string.client_mcp_default_directory),
            expanded = expanded,
            onToggle = { expanded = !expanded },
            icon = Lucide.Folder,
        )
        if (expanded) {
            if (onChange != null) Column(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 8.dp)) {
                OutlinedTextField(
                    value = directory, onValueChange = onChange, modifier = Modifier.fillMaxWidth(),
                    singleLine = true, enabled = enabled, textStyle = MaterialTheme.typography.bodyMedium,
                    label = { Text(stringResource(R.string.websearch_directory)) },
                    supportingText = { Text(stringResource(R.string.websearch_directory_hint)) },
                )
                if (onRefresh != null) TextButton(
                    onClick = { focus.clearFocus(); onRefresh() }, enabled = refreshEnabled,
                    modifier = Modifier.align(Alignment.End),
                ) { Text(stringResource(R.string.usage_refresh)) }
            }
            else ServerSettingNote(directory, Modifier.padding(start = 14.dp, end = 14.dp, bottom = 12.dp))
        }
    }
}
