package dev.minios.ocremote.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** A settings window with a fixed heading and actions and a scrollable form between them. */
@Composable
internal fun AppSettingsDialog(
    title: String,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    maxHeight: Dp = 620.dp,
    horizontalContentPadding: Dp = 24.dp,
    bodySpacing: Dp = 12.dp,
    actions: (@Composable () -> Unit)? = null,
    titleModifier: Modifier = Modifier,
    actionsModifier: Modifier = Modifier,
    modalClose: (() -> Unit)? = null,
    modalCloseEnabled: Boolean = true,
    scrollState: ScrollState = rememberScrollState(),
    content: @Composable ColumnScope.() -> Unit,
) {
    AppSettingsDialogLayout(title, onDismissRequest, modifier, maxHeight, actions, titleModifier, actionsModifier, modalClose, modalCloseEnabled) {
        Column(
            Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(scrollState)
                .padding(horizontal = horizontalContentPadding, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(bodySpacing),
            content = content,
        )
    }
}

/** For settings with a custom body, such as a weighted lazy list. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AppSettingsDialogLayout(
    title: String,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    maxHeight: Dp = 620.dp,
    actions: (@Composable () -> Unit)? = null,
    titleModifier: Modifier = Modifier,
    actionsModifier: Modifier = Modifier,
    modalClose: (() -> Unit)? = null,
    modalCloseEnabled: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    val desktop = LocalSettingsDesktopLayout.current
    AppDialog(onDismissRequest, modifier.fillMaxWidth().heightIn(max = maxHeight)) {
        ResizeFloatingDialogForIme()
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(start = 24.dp, end = 24.dp, top = 20.dp, bottom = 8.dp)
                    .then(titleModifier).semantics { heading() },
            )
            if (desktop && modalClose != null) SettingsModalClose(onClose = modalClose, enabled = modalCloseEnabled)
        }
        content()
        if (actions != null || (!desktop && modalClose != null)) {
            FlowRow(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).then(actionsModifier),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                actions?.invoke()
                if (!desktop && modalClose != null) SettingsModalClose(onClose = modalClose, enabled = modalCloseEnabled)
            }
        }
    }
}
