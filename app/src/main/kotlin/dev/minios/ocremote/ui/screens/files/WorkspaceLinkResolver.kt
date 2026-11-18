package dev.minios.ocremote.ui.screens.files

import dev.minios.ocremote.data.api.FileNode
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.OpenCodeHttpException
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerFileLink
import dev.minios.ocremote.data.api.isWindowsServerPath
import dev.minios.ocremote.data.api.resolveServerPath
import dev.minios.ocremote.data.api.sameServerFile
import dev.minios.ocremote.data.api.serverFileRequest

/** Direct-child metadata is the authority. Neither a suffix nor a failed read identifies a folder. */
internal class WorkspaceLinkResolver(
    private val api: OpenCodeApi,
    private val connection: ServerConnection,
    private val directory: String,
    private val workspaceId: String?,
) {
    suspend fun resolve(link: ServerFileLink, base: String, boundary: String = directory): FileNode {
        val absolute = resolveServerPath(link.path, base)
        val inside = workspaceRelativeDirectory(absolute, directory)
        // A relative link cannot expand a workspace's boundary. Explicit absolute links retain
        // the existing non-workspace file-link behavior, with their own bounded browsing root.
        require(inside != null || (workspaceId == null &&
            (link.path.startsWith('/') || isWindowsServerPath(link.path) ||
                workspaceRelativeDirectory(absolute, boundary) != null))) { "Path is outside the workspace" }
        if (inside == "" || absolute == "/" || Regex("^[A-Za-z]:/$").matches(absolute)) {
            // Roots have no parent entry. A successful listing proves they are directories,
            // including empty roots. The caller lists the target before publishing it.
            return FileNode(absolute, absolute, "directory")
        }
        val parent = serverFileRequest(absolute, directory).directory
        return list(parent).singleOrNull { sameServerFile(it.path, directory, absolute, directory) }
            ?: throw OpenCodeHttpException(404, "FileNotFoundError")
    }

    suspend fun list(path: String): List<FileNode> {
        val absolute = resolveServerPath(path.ifEmpty { "." }, directory)
        val relative = workspaceRelativeDirectory(absolute, directory)
        require(relative != null || workspaceId == null) { "Path is outside the workspace" }
        // V1 list is confined to its location. Only an explicitly selected external browsing
        // root may rebase it; workspace routing must always retain its original directory/ID.
        val scope = if (relative == null) absolute else directory
        val entries = api.listDirectory(connection, relative ?: "", scope, workspaceId)
        return entries.mapNotNull { node ->
            if (node.type !in setOf("file", "directory")) return@mapNotNull null
            val child = resolveServerPath(node.path, scope)
            if (!sameServerFile(workspaceParentPath(child), directory, absolute, directory) || child == absolute) {
                return@mapNotNull null
            }
            node.copy(name = child.substringAfterLast('/'), path = workspaceRelativeDirectory(child, directory) ?: child)
        }
    }
}
