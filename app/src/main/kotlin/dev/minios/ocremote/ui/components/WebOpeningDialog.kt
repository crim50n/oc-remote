package dev.minios.ocremote.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.ChevronRight
import com.composables.icons.lucide.CircleHelp
import com.composables.icons.lucide.Globe
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Smartphone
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
    WebOpeningChooser(onChoose, onDismiss, busy, initiallyRemember = false,
        errorMessage = if (failed) stringResource(R.string.web_opening_failed) else null)
}

@Composable
private fun WebOpeningChooser(
    onChoose: (WebOpeningPreference, Boolean) -> Unit,
    onDismiss: () -> Unit,
    busy: Boolean,
    initiallyRemember: Boolean,
    errorMessage: String?,
    modifier: Modifier = Modifier,
) {
    var rememberChoice by rememberSaveable { mutableStateOf(initiallyRemember) }
    WebOpeningDialog(
        onDismiss = onDismiss,
        busy = busy,
        errorMessage = errorMessage,
        modifier = modifier,
    ) {
        WebOpeningOptionRow(WebOpeningPreference.IN_APP, enabled = !busy) {
            onChoose(WebOpeningPreference.IN_APP, rememberChoice)
        }
        WebOpeningOptionRow(WebOpeningPreference.EXTERNAL_BROWSER, enabled = !busy) {
            onChoose(WebOpeningPreference.EXTERNAL_BROWSER, rememberChoice)
        }
        Text(
            stringResource(R.string.web_opening_browser_auth),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
        )
        Row(
            Modifier.fillMaxWidth().clip(AppCardShape)
                .toggleable(
                    rememberChoice, enabled = !busy, role = Role.Checkbox,
                    onValueChange = { if (!busy) rememberChoice = it },
                )
                .heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(rememberChoice, onCheckedChange = null, enabled = !busy, modifier = Modifier.size(24.dp))
            Spacer(Modifier.width(16.dp))
            Text(
                stringResource(R.string.web_opening_remember),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
internal fun WebOpeningPreferenceDialog(
    current: WebOpeningPreference,
    onSelected: (WebOpeningPreference) -> Unit,
    onDismiss: () -> Unit,
    busy: Boolean = false,
    failed: Boolean = false,
    modifier: Modifier = Modifier,
) {
    WebOpeningChooser(
        onChoose = { preference, remember -> onSelected(if (remember) preference else WebOpeningPreference.ASK) },
        onDismiss = onDismiss,
        busy = busy,
        initiallyRemember = current != WebOpeningPreference.ASK,
        errorMessage = if (failed) stringResource(R.string.web_opening_save_failed) else null,
        modifier = modifier,
    )
}

@Composable
private fun WebOpeningDialog(
    onDismiss: () -> Unit,
    busy: Boolean,
    errorMessage: String?,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val scroll = rememberScrollState()
    LaunchedEffect(errorMessage) {
        if (errorMessage != null) scroll.scrollTo(0)
    }
    val dismiss = { if (!busy) onDismiss() }
    AppSettingsDialogLayout(
        title = stringResource(R.string.settings_web_opening),
        onDismissRequest = dismiss,
        modifier = modifier,
        actions = {
            AppSecondaryButton(onClick = dismiss, enabled = !busy) {
                Text(stringResource(R.string.cancel))
            }
        },
    ) {
        Column(Modifier.fillMaxWidth().weight(1f, fill = false).padding(horizontal = 12.dp).verticalScroll(scroll)) {
            if (errorMessage != null) {
                Text(
                    errorMessage,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            content()
        }
    }
}

@Composable
private fun WebOpeningOptionRow(
    preference: WebOpeningPreference,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val activate = { if (enabled) onClick() }
    val interaction = Modifier.clickable(enabled = enabled, role = Role.Button, onClick = activate)
    val colors = MaterialTheme.colorScheme
    val alpha = if (enabled) 1f else 0.38f
    Row(
        modifier = Modifier.fillMaxWidth().clip(AppCardShape).then(interaction)
            .heightIn(min = 56.dp).padding(vertical = 12.dp, horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            preference.icon(), contentDescription = null, modifier = Modifier.size(24.dp),
            tint = colors.primary.copy(alpha = alpha),
        )
        Spacer(Modifier.width(16.dp))
        Text(
            stringResource(preference.label()),
            style = MaterialTheme.typography.bodyLarge,
            color = colors.onSurface.copy(alpha = alpha),
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(12.dp))
        Icon(Lucide.ChevronRight, contentDescription = null, modifier = Modifier.size(18.dp),
            tint = colors.onSurfaceVariant.copy(alpha = alpha))
    }
}

private fun WebOpeningPreference.icon(): ImageVector = when (this) {
    WebOpeningPreference.ASK -> Lucide.CircleHelp
    WebOpeningPreference.IN_APP -> Lucide.Smartphone
    WebOpeningPreference.EXTERNAL_BROWSER -> Lucide.Globe
}
