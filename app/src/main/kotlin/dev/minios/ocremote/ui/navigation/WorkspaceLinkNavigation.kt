package dev.minios.ocremote.ui.navigation

import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController

/** A delayed chat context lookup must not open a link over another chat/server. */
internal fun NavHostController.openWorkspaceLink(
    origin: NavBackStackEntry,
    directory: String,
    href: String,
    workspaceId: String?,
) {
    if (currentBackStackEntry?.id != origin.id) return
    val serverId = origin.arguments?.getString(ServerRouteArgument.SERVER_ID.key)?.takeIf { it.isNotBlank() } ?: return
    navigate(Screen.WorkspaceFiles.createRoute(
        serverId = serverId,
        directory = directory,
        filePath = href,
        workspaceId = workspaceId,
    )) { launchSingleTop = true }
}
