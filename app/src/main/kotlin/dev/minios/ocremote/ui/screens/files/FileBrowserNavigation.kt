package dev.minios.ocremote.ui.screens.files

import dev.minios.ocremote.data.api.resolveServerPath

internal data class WorkspaceFolderBreadcrumb(
    val relativePath: String,
    val name: String?,
)

/** Display only the final component, never the enclosing server path. */
internal fun workspaceFolderName(workspace: String, path: String): String? =
    try {
        resolveServerPath(path.ifEmpty { "." }, workspace).trimEnd('/').substringAfterLast('/')
            .takeIf(String::isNotBlank)
    } catch (_: IllegalArgumentException) {
        null
    }

/** Only listed folders inside the original workspace have a workspace breadcrumb trail. */
internal fun workspaceFolderBreadcrumbs(workspace: String, listedPath: String?): List<WorkspaceFolderBreadcrumb> {
    val relative = listedPath?.let { workspaceRelativeDirectory(it, workspace) } ?: return emptyList()
    return buildList {
        add(WorkspaceFolderBreadcrumb("", workspaceFolderName(workspace, "")))
        if (relative.isNotEmpty()) {
            var prefix = ""
            for (name in relative.split('/')) {
                prefix = if (prefix.isEmpty()) name else "$prefix/$name"
                add(WorkspaceFolderBreadcrumb(prefix, name))
            }
        }
    }
}

internal fun workspaceDirectoryParent(path: String, workspace: String, boundary: String): String? {
    if (path.isEmpty()) return null
    val parent = workspaceParentPath(path)
    if (parent == path) return null
    val target = resolveServerPath(parent.ifEmpty { "." }, workspace)
    return parent.takeIf { workspaceRelativeDirectory(target, boundary) != null }
}
