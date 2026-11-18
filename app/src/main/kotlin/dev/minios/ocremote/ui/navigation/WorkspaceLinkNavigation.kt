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
    val args = origin.arguments ?: return
    navigate(Screen.WorkspaceFiles.createRoute(
        serverUrl = args.getString("serverUrl").orEmpty(),
        username = args.getString("username").orEmpty(),
        password = args.getString("password").orEmpty(),
        directory = directory,
        filePath = href,
        serverId = args.getString("serverId").orEmpty(),
        workspaceId = workspaceId,
    )) { launchSingleTop = true }
}
