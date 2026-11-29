package dev.minios.ocremote.ui.screens.files

import android.icu.text.BreakIterator
import android.text.format.Formatter
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.*
import dev.minios.ocremote.R
import dev.minios.ocremote.data.api.FileNode
import dev.minios.ocremote.ui.components.AppDialog
import dev.minios.ocremote.ui.components.AppDropdownMenu
import dev.minios.ocremote.ui.components.AppDropdownMenuItem
import dev.minios.ocremote.ui.components.AppLoadingEdge
import dev.minios.ocremote.ui.components.LocalSettingsDesktopLayout
import dev.minios.ocremote.ui.components.backIcon
import dev.minios.ocremote.ui.components.mirrorForRtl

private val ActionSize = 48.dp

internal enum class FileViewMode { SOURCE, PREVIEW, DIFF }

/** Navigation and view tools stay in the header; on desktop it also contains file actions. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FileViewerChrome(
    name: String,
    loading: Boolean,
    mode: FileViewMode,
    hasPreviewMode: Boolean,
    hasDiffMode: Boolean,
    wordWrap: Boolean,
    onWordWrap: (() -> Unit)?,
    onMode: (FileViewMode) -> Unit,
    onBack: () -> Unit,
    onFolder: (() -> Unit)?,
    onEdit: (() -> Unit)?,
    onOpenExternally: (() -> Unit)?,
    onDownload: (() -> Unit)?,
    moreMenu: @Composable ColumnScope.() -> Unit,
) {
    val desktop = LocalSettingsDesktopLayout.current
    var showMore by remember(name) { mutableStateOf(false) }
    var showIdentity by remember(name) { mutableStateOf(false) }
    val titleStyle = MaterialTheme.typography.titleMedium
    val measurer = rememberTextMeasurer()
    val titleHeight = with(LocalDensity.current) {
        measurer.measure("M\nM", titleStyle).size.height.toDp().coerceAtLeast(56.dp)
    }
    Surface(color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxWidth().windowInsetsPadding(TopAppBarDefaults.windowInsets)) {
            Row(
                // Reserve two scaled lines for every file, even when its title fits on one.
                Modifier.fillMaxWidth().height(titleHeight).padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ViewerIconButton(stringResource(R.string.back), backIcon(), onBack)
                ViewerIdentityText(
                    name,
                    Modifier.weight(1f).padding(horizontal = 8.dp),
                    style = titleStyle,
                    onReveal = { showIdentity = true },
                )
                if (hasPreviewMode || hasDiffMode || onWordWrap != null) {
                    ViewerModeButton(mode, hasPreviewMode, hasDiffMode, wordWrap, onWordWrap, onMode)
                }
                Box {
                    ViewerIconButton(stringResource(R.string.more_options), Lucide.EllipsisVertical, { showMore = true })
                    AppDropdownMenu(showMore, { showMore = false }) {
                        AppDropdownMenuItem(
                            text = { Text(stringResource(R.string.workspace_parent_directory)) },
                            leadingIcon = { Icon(Lucide.FolderUp, null) },
                            enabled = onFolder != null,
                            onClick = { onFolder?.invoke() },
                        )
                        moreMenu()
                    }
                }
            }
            if (desktop) ViewerActionStrip(ActionSize * 3) {
                ViewerFileActions(onEdit, onOpenExternally, onDownload)
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            // Always reserve loading feedback below the strip. Transfer progress remains in Downloads.
            Box(Modifier.fillMaxWidth().height(3.dp)) {
                if (loading) AppLoadingEdge(active = true, modifier = Modifier.progressSemantics())
            }
        }
    }
    if (showIdentity) {
        AppDialog(onDismissRequest = { showIdentity = false }) {
            Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, top = 20.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(name, style = titleStyle)
            }
            TextButton(onClick = { showIdentity = false }, modifier = Modifier.align(Alignment.End).padding(8.dp)) {
                Text(stringResource(R.string.close))
            }
        }
    }
}

@Composable
internal fun FileViewerBottomActions(
    onEdit: (() -> Unit)?,
    onOpenExternally: (() -> Unit)?,
    onDownload: (() -> Unit)?,
) {
    Surface(color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxWidth().windowInsetsPadding(
            WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom),
        )) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            ViewerActionStrip(ActionSize * 3) { ViewerFileActions(onEdit, onOpenExternally, onDownload) }
        }
    }
}

@Composable
private fun ViewerActionStrip(minWidth: Dp, content: @Composable () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val strip = if (maxWidth < minWidth) {
            // A narrow split-screen can scroll rather than clipping or shrinking touch targets.
            Modifier.horizontalScroll(rememberScrollState()).width(minWidth)
        } else {
            Modifier.fillMaxWidth()
        }
        Row(strip, horizontalArrangement = Arrangement.SpaceEvenly) { content() }
    }
}

/** Null callbacks reserve a disabled slot in both layouts. */
@Composable
private fun ViewerFileActions(onEdit: (() -> Unit)?, onOpenExternally: (() -> Unit)?, onDownload: (() -> Unit)?) {
    ViewerIconButton(stringResource(R.string.workspace_edit_file), Lucide.Pencil, onEdit)
    ViewerIconButton(stringResource(R.string.workspace_open_in_another_app), Lucide.ExternalLink, onOpenExternally)
    ViewerIconButton(stringResource(R.string.workspace_download_file), Lucide.Download, onDownload)
}

@Composable
private fun ViewerIdentityText(
    fullText: String,
    modifier: Modifier,
    style: TextStyle,
    onReveal: () -> Unit,
) {
    BoxWithConstraints(modifier) {
        val measurer = rememberTextMeasurer()
        val maxPixels = constraints.maxWidth
        val (visibleText, shortened) = remember(fullText, style, measurer, maxPixels) {
            fun fits(text: String) = !measurer.measure(
                text, style, maxLines = 2, constraints = Constraints(maxWidth = maxPixels),
            ).hasVisualOverflow
            if (fits(fullText)) fullText to false else middleEllipsize(fullText, ::fits) to true
        }
        val revealLabel = stringResource(R.string.voice_notice_show_details)
        val reveal = if (shortened) Modifier.clickable(onClickLabel = revealLabel, role = Role.Button, onClick = onReveal)
            else Modifier
        Text(
            visibleText,
            Modifier.fillMaxWidth().then(reveal).semantics {
                if (visibleText != fullText) contentDescription = fullText
            },
            style = style,
            color = MaterialTheme.colorScheme.onSurface,
            textDecoration = if (shortened) TextDecoration.Underline else TextDecoration.None,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Compose 1.7 has no middle ellipsis; cut on grapheme boundaries, not UTF-16 offsets. */
private fun middleEllipsize(text: String, fits: (String) -> Boolean): String {
    val graphemes = graphemeBoundaries(text)
    var low = 1
    var high = graphemes.lastIndex - 1
    var best = "…"
    while (low <= high) {
        val count = (low + high) / 2
        val candidate = text.take(graphemes[(count + 1) / 2]) + "…" +
            text.substring(graphemes[graphemes.lastIndex - count / 2])
        if (fits(candidate)) {
            best = candidate
            low = count + 1
        } else {
            high = count - 1
        }
    }
    return best
}

private fun graphemeBoundaries(text: String): List<Int> {
    val iterator = BreakIterator.getCharacterInstance().apply { setText(text) }
    return buildList {
        var offset = iterator.first()
        while (offset != BreakIterator.DONE) {
            add(offset)
            offset = iterator.next()
        }
    }
}

@Composable
private fun ViewerModeButton(
    mode: FileViewMode,
    hasPreviewMode: Boolean,
    hasDiffMode: Boolean,
    wordWrap: Boolean,
    onWordWrap: (() -> Unit)?,
    onMode: (FileViewMode) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        ViewerIconButton(
            stringResource(R.string.workspace_view_mode), Lucide.Eye,
            { expanded = true },
        )
        AppDropdownMenu(expanded, { expanded = false }) {
            if (onWordWrap != null) AppDropdownMenuItem(
                text = { Text(stringResource(R.string.workspace_word_wrap)) },
                onClick = onWordWrap,
                modifier = Modifier.semantics {
                    role = Role.Checkbox
                    toggleableState = ToggleableState(wordWrap)
                },
                leadingIcon = { Icon(Lucide.WrapText, null, Modifier.mirrorForRtl()) },
                trailingIcon = if (wordWrap) ({ Icon(Lucide.Check, null) }) else null,
            )
            if (hasPreviewMode) {
                ViewerModeSwitch(R.string.workspace_show_preview, Lucide.ScanEye, mode == FileViewMode.PREVIEW) {
                    onMode(if (mode == FileViewMode.PREVIEW) FileViewMode.SOURCE else FileViewMode.PREVIEW)
                }
            }
            if (hasDiffMode) {
                ViewerModeSwitch(R.string.workspace_show_diff, Lucide.GitBranch, mode == FileViewMode.DIFF) {
                    onMode(if (mode == FileViewMode.DIFF) FileViewMode.SOURCE else FileViewMode.DIFF)
                }
            }
        }
    }
}

@Composable
private fun ViewerModeSwitch(label: Int, icon: ImageVector, active: Boolean, onClick: () -> Unit) {
    AppDropdownMenuItem(
        text = { Text(stringResource(label)) },
        onClick = onClick,
        modifier = Modifier.semantics { role = Role.Switch; toggleableState = ToggleableState(active) },
        leadingIcon = { Icon(icon, null) },
        trailingIcon = { Switch(checked = active, onCheckedChange = null) },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ViewerIconButton(label: String, icon: ImageVector, onClick: (() -> Unit)?) {
    TooltipBox(
        positionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider(),
        tooltip = { PlainTooltip { Text(label) } },
        state = rememberTooltipState(),
    ) {
        IconButton(onClick = { onClick?.invoke() }, enabled = onClick != null, modifier = Modifier.size(ActionSize)) {
            Icon(icon, contentDescription = label, modifier = Modifier.size(22.dp))
        }
    }
}

@Composable
internal fun FilePreviewUnavailable(node: FileNode, modifier: Modifier = Modifier) {
    val kind = workspaceFileKind(node)
    val icon = if (node.name.endsWith(".apk", ignoreCase = true)) Lucide.Package else workspaceFileIcon(kind)
    val context = LocalContext.current
    Box(modifier, contentAlignment = Alignment.Center) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(40.dp), tint = workspaceFileIconColor(kind))
            node.size?.let {
                Text(Formatter.formatShortFileSize(context, it), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(
                stringResource(R.string.workspace_preview_unavailable),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}
