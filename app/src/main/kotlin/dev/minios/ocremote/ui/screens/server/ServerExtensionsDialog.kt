package dev.minios.ocremote.ui.screens.server

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.R
import dev.minios.ocremote.ui.components.AppDialog
import dev.minios.ocremote.ui.components.LocalSettingsDesktopLayout
import dev.minios.ocremote.ui.components.ResizeFloatingDialogForIme
import dev.minios.ocremote.ui.components.SettingsModalClose
import dev.minios.ocremote.ui.components.backIcon

/** Chat keeps a scoped catalog overlay so activating a skill returns to the same session. */
@Composable
internal fun ServerExtensionsDialog(
    state: ServerExtensionsUiState,
    controller: ServerExtensionsController,
    connected: Boolean,
) {
    LaunchedEffect(controller, connected) { controller.connectionChanged(connected) }
    val actions = remember(controller) { ServerExtensionsActions(controller) }
    ServerExtensionsOverlay(state, connected, actions, onClose = controller::close)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ServerExtensionsOverlay(
    state: ServerExtensionsUiState,
    connected: Boolean,
    actions: ServerExtensionsActions,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val desktop = LocalSettingsDesktopLayout.current
    val selected = state.openSkill
    val title = selected?.name ?: stringResource(if (state.v2) R.string.extensions_title else R.string.skills_title)
    val backToList = { if (!state.working) actions.onSelect(null) }
    AppDialog(
        onDismissRequest = if (selected == null) onClose else backToList,
        modifier = modifier.fillMaxWidth(),
    ) {
        if (!desktop) ResizeFloatingDialogForIme()
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = if (desktop) 14.dp else 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (selected != null) {
                    IconButton(onClick = backToList, enabled = !state.working) {
                        Icon(backIcon(), stringResource(R.string.back), Modifier.size(20.dp))
                    }
                }
                Text(
                    title, Modifier.weight(1f).semantics { heading() },
                    style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
                if (desktop) {
                    ExtensionRefreshButton(state.canRefresh(connected), actions.onRefresh)
                    SettingsModalClose(onClose)
                }
            }
            if (desktop && !connected) {
                ServerSettingNote(stringResource(R.string.chat_server_disconnected), color = MaterialTheme.colorScheme.error)
            }
            ServerExtensionsCatalog(
                state, connected, actions, inDialog = true,
                modifier = Modifier.weight(1f, fill = false),
                pinWindowActions = !desktop,
            )
            if (!desktop) {
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    val enabled = state.canRefresh(connected)
                    if (selected == null && !state.unsupported && state.catalog == ExtensionCatalog.PLUGINS && state.v2) {
                        PluginCatalogActions(enabled, actions.onCheckUpdates)
                    }
                    if (selected != null && state.canActivateSkill(selected)) {
                        SkillActivateAction(enabled && !state.activationRequested, actions.onActivate)
                    }
                    ExtensionRefreshButton(enabled, actions.onRefresh)
                    SettingsModalClose(onClose)
                }
            }
        }
    }
}
