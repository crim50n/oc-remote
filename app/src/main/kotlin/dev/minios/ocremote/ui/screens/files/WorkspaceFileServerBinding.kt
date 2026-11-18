package dev.minios.ocremote.ui.screens.files

import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.domain.model.ServerConfig

internal data class WorkspaceFileServerBinding(
    val server: ServerConfig?,
    val connected: Boolean,
    val connecting: Boolean,
)

/** Route ownership and the VM's immutable endpoint/auth binding must agree before offering controls. */
internal fun workspaceFileServerBinding(
    servers: List<ServerConfig>,
    routeServerId: String,
    connection: ServerConnection,
    connectedIds: Set<String> = emptySet(),
    connectingIds: Set<String> = emptySet(),
): WorkspaceFileServerBinding {
    fun matches(server: ServerConfig) = ServerConnection.from(server.url, server.username, server.password) == connection
    val server = if (routeServerId.isNotBlank()) {
        servers.firstOrNull { it.id == routeServerId }?.takeIf(::matches)
    } else {
        // Legacy routes have no owner ID. Do not guess between duplicate endpoint/auth owners.
        servers.filter(::matches).singleOrNull()
    }
    return WorkspaceFileServerBinding(server, server != null && server.id in connectedIds,
        server != null && server.id in connectingIds)
}
