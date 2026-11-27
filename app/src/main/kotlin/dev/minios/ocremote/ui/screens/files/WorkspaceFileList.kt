package dev.minios.ocremote.ui.screens.files

import android.graphics.Bitmap
import android.text.format.Formatter
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.R
import dev.minios.ocremote.data.api.FileNode
import dev.minios.ocremote.ui.components.appAmoledBorder
import dev.minios.ocremote.ui.components.forwardChevronIcon
import dev.minios.ocremote.ui.components.isAmoledTheme
import dev.minios.ocremote.ui.components.readableContentWidth
import java.text.DateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun WorkspaceFileList(
    nodes: List<FileNode>,
    grid: Boolean,
    connected: Boolean,
    showPath: Boolean,
    onOpen: (FileNode) -> Unit,
    thumbnail: suspend (FileNode) -> Bitmap?,
) {
    if (grid) {
        val minTileWidth = 104.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
        LazyVerticalGrid(
            columns = GridCells.Adaptive(minTileWidth),
            modifier = Modifier.fillMaxHeight().readableContentWidth(),
            contentPadding = PaddingValues(12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            gridItems(nodes, key = { it.path }) { node ->
                WorkspaceFileTile(node, connected, showPath, onOpen, thumbnail)
            }
        }
    } else {
        LazyColumn(
            modifier = Modifier.fillMaxHeight().readableContentWidth(),
            contentPadding = PaddingValues(vertical = 4.dp),
        ) {
            items(nodes, key = { it.path }) { node ->
                WorkspaceFileRow(node, connected, showPath, onOpen, thumbnail)
            }
        }
    }
}

@Composable
private fun WorkspaceFileRow(
    node: FileNode,
    connected: Boolean,
    showPath: Boolean,
    onOpen: (FileNode) -> Unit,
    thumbnail: suspend (FileNode) -> Bitmap?,
) {
    val kind = remember(node.name, node.type) { workspaceFileKind(node) }
    val directory = kind == WorkspaceFileKind.Directory
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .workspaceEntryAction(node, directory, connected, onOpen)
            .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        WorkspaceThumbnail(node, kind, connected, thumbnail, Modifier.size(36.dp), grid = false)
        FileLabels(node, directory, showPath, grid = false, modifier = Modifier.weight(1f))
        if (directory) {
            Icon(
                imageVector = forwardChevronIcon(),
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun WorkspaceFileTile(
    node: FileNode,
    connected: Boolean,
    showPath: Boolean,
    onOpen: (FileNode) -> Unit,
    thumbnail: suspend (FileNode) -> Bitmap?,
) {
    val kind = remember(node.name, node.type) { workspaceFileKind(node) }
    val directory = kind == WorkspaceFileKind.Directory
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .workspaceEntryAction(node, directory, connected, onOpen),
    ) {
        WorkspaceThumbnail(node, kind, connected, thumbnail, Modifier.fillMaxWidth().height(72.dp), grid = true)
        FileLabels(
            node,
            directory,
            showPath,
            grid = true,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp),
        )
    }
}

@Composable
private fun Modifier.workspaceEntryAction(
    node: FileNode,
    directory: Boolean,
    connected: Boolean,
    onOpen: (FileNode) -> Unit,
): Modifier {
    val ignored = if (node.ignored) stringResource(R.string.workspace_ignored) else null
    val action = stringResource(if (directory) R.string.open else R.string.workspace_open_file)
    return clickable(enabled = connected, role = Role.Button, onClickLabel = action) { onOpen(node) }
        .then(if (ignored == null) Modifier else Modifier.semantics { stateDescription = ignored })
}

@Composable
private fun WorkspaceThumbnail(
    node: FileNode,
    kind: WorkspaceFileKind,
    connected: Boolean,
    loader: suspend (FileNode) -> Bitmap?,
    modifier: Modifier,
    grid: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    val amoled = isAmoledTheme()
    val folder = kind == WorkspaceFileKind.Directory
    val shape = if (grid) MaterialTheme.shapes.medium else MaterialTheme.shapes.small
    val border = if (grid) appAmoledBorder() else null
    val background = when {
        amoled && grid -> Color.Black
        folder && !amoled -> colors.primaryContainer.copy(alpha = 0.45f)
        grid -> colors.surfaceContainerLow
        else -> Color.Transparent
    }
    // Key the state to the image version so an older image is not shown after a directory refresh.
    val bitmap = if (kind == WorkspaceFileKind.Image) {
        key(node.path, node.modified) {
            produceState<Bitmap?>(null, connected, node.size) { value = loader(node) }.value
        }
    } else {
        null
    }
    Box(
        modifier = modifier
            .alpha(if (node.ignored) 0.6f else 1f)
            .clip(shape)
            .background(background)
            .then(if (border == null) Modifier else Modifier.border(border, shape)),
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            Image(
                bitmap = remember(bitmap) { bitmap.asImageBitmap() },
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
        } else {
            Icon(
                imageVector = workspaceFileIcon(kind),
                contentDescription = null,
                modifier = Modifier.size(if (grid) 32.dp else 24.dp),
                tint = workspaceFileIconColor(kind),
            )
        }
    }
}

@Composable
private fun FileLabels(
    node: FileNode,
    directory: Boolean,
    showPath: Boolean,
    grid: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Column(modifier) {
        Text(
            text = node.name,
            style = if (grid) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium,
            color = if (node.ignored) colors.onSurfaceVariant else colors.onSurface,
            fontWeight = if (directory) FontWeight.Medium else null,
            maxLines = if (grid) 2 else 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (showPath && node.path.isNotEmpty()) {
            FileSupportingText(node.path)
        }
        if (node.size != null || node.modified != null) {
            val context = LocalContext.current
            val locale = LocalConfiguration.current.locales[0] ?: Locale.getDefault()
            val details = remember(context, locale, node.size, node.modified) {
                buildList {
                    node.size?.let { add(Formatter.formatShortFileSize(context, it)) }
                    node.modified?.let {
                        add(DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, locale).format(Date(it)))
                    }
                }.joinToString(" · ")
            }
            FileSupportingText(details)
        }
    }
}

@Composable
private fun FileSupportingText(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}
