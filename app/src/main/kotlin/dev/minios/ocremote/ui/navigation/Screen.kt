package dev.minios.ocremote.ui.navigation

import java.net.URLEncoder
import java.nio.charset.StandardCharsets

internal fun encodeNavigationArgument(value: String): String =
    URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20")

/**
 * Navigation routes for the app
 */
sealed class Screen(val route: String) {
    data object Home : Screen("home")
    data object UpdateDetails : Screen("update_details")
    data object CrossServerSessions : Screen("cross_server_sessions")
    data object Voice : Screen("voice") {
        const val routePattern = "voice?serverId={serverId}&sessionId={sessionId}&directory={directory}&workspaceId={workspaceId}&configurationRevision={configurationRevision}&locationRevision={locationRevision}&launchProcess={launchProcess}&sessionCreatedAt={sessionCreatedAt}&sessionProjectId={sessionProjectId}&settingsOnly={settingsOnly}"
        /** No connection credentials or display labels enter this route. */
        fun createRoute() = "voice"
        fun createRoute(target: dev.minios.ocremote.ui.screens.server.VoiceSessionLaunch?): String =
            if (target == null) createRoute() else
            "voice?serverId=${encodeNavigationArgument(target.serverId)}" +
                "&sessionId=${encodeNavigationArgument(target.sessionId)}" +
                "&directory=${encodeNavigationArgument(target.directory)}" +
                "&workspaceId=${encodeNavigationArgument(target.workspaceId.orEmpty())}" +
                "&configurationRevision=${target.configurationRevision}&locationRevision=${target.locationRevision}" +
                "&launchProcess=${encodeNavigationArgument(target.processIdentity)}" +
                "&sessionCreatedAt=${target.sessionCreatedAt ?: -1L}" +
                "&sessionProjectId=${encodeNavigationArgument(target.sessionProjectId.orEmpty())}"
        fun createSettingsRoute(target: dev.minios.ocremote.ui.screens.server.VoiceSessionLaunch? = null): String =
            createRoute(target).let { it + (if ('?' in it) "&" else "?") + "settingsOnly=true" }
    }
    
    data object WebView : Screen("webview") {
        fun createRoute(
            serverUrl: String,
            username: String,
            password: String,
            serverName: String,
            initialPath: String = ""
        ): String {
            val encodedUrl = encodeNavigationArgument(serverUrl)
            val encodedUsername = encodeNavigationArgument(username)
            val encodedPassword = encodeNavigationArgument(password)
            val encodedName = encodeNavigationArgument(serverName)
            val encodedPath = encodeNavigationArgument(initialPath)
            return "webview?serverUrl=$encodedUrl&username=$encodedUsername&password=$encodedPassword&serverName=$encodedName&initialPath=$encodedPath"
        }
    }
    
    data object SessionList : Screen("sessions") {
        fun createRoute(
            serverUrl: String,
            username: String,
            password: String,
            serverName: String,
            serverId: String
        ): String {
            val encodedUrl = encodeNavigationArgument(serverUrl)
            val encodedUsername = encodeNavigationArgument(username)
            val encodedPassword = encodeNavigationArgument(password)
            val encodedName = encodeNavigationArgument(serverName)
            val encodedServerId = encodeNavigationArgument(serverId)
            return "sessions?serverUrl=$encodedUrl&username=$encodedUsername&password=$encodedPassword&serverName=$encodedName&serverId=$encodedServerId"
        }
    }
    
    data object Chat : Screen("chat") {
        const val routePattern = "chat?serverUrl={serverUrl}&username={username}&password={password}&serverName={serverName}&serverId={serverId}&sessionId={sessionId}&openTerminal={openTerminal}&ownerTabKey={ownerTabKey}"
        fun createRoute(
            serverUrl: String,
            username: String,
            password: String,
            serverName: String,
            serverId: String,
            sessionId: String,
            openTerminal: Boolean = false,
            ownerTabKey: String? = null,
        ): String {
            val encodedUrl = encodeNavigationArgument(serverUrl)
            val encodedUsername = encodeNavigationArgument(username)
            val encodedPassword = encodeNavigationArgument(password)
            val encodedName = encodeNavigationArgument(serverName)
            val encodedServerId = encodeNavigationArgument(serverId)
            val encodedSessionId = encodeNavigationArgument(sessionId)
            return "chat?serverUrl=$encodedUrl&username=$encodedUsername&password=$encodedPassword&serverName=$encodedName&serverId=$encodedServerId&sessionId=$encodedSessionId&openTerminal=$openTerminal" +
                ownerTabKey?.takeIf { it.isNotBlank() }?.let { "&ownerTabKey=${encodeNavigationArgument(it)}" }.orEmpty()
        }
    }

    data object WorkspaceFiles : Screen("workspace_files") {
        const val routePattern = "workspace_files?serverUrl={serverUrl}&username={username}&password={password}&directory={directory}&filePath={filePath}&serverId={serverId}&workspaceId={workspaceId}"
        fun createRoute(
            serverUrl: String,
            username: String,
            password: String,
            directory: String,
            filePath: String = "",
            serverId: String = "",
            workspaceId: String? = null,
        ): String {
            return "workspace_files?serverUrl=${encodeNavigationArgument(serverUrl)}" +
                "&username=${encodeNavigationArgument(username)}" +
                "&password=${encodeNavigationArgument(password)}" +
                "&directory=${encodeNavigationArgument(directory)}" +
                "&filePath=${encodeNavigationArgument(filePath)}&serverId=${encodeNavigationArgument(serverId)}" +
                workspaceId?.takeIf { it.isNotBlank() }?.let { "&workspaceId=${encodeNavigationArgument(it)}" }.orEmpty()
        }
    }

    data object ServerSettings : Screen("server_settings") {
        fun createRoute(
            serverUrl: String,
            username: String,
            password: String,
            serverName: String,
            serverId: String
        ): String {
            val encodedUrl = encodeNavigationArgument(serverUrl)
            val encodedUsername = encodeNavigationArgument(username)
            val encodedPassword = encodeNavigationArgument(password)
            val encodedName = encodeNavigationArgument(serverName)
            val encodedServerId = encodeNavigationArgument(serverId)
            return "server_settings?serverUrl=$encodedUrl&username=$encodedUsername&password=$encodedPassword&serverName=$encodedName&serverId=$encodedServerId"
        }
    }

    data object ServerProviders : Screen("server_providers") {
        fun createRoute(
            serverUrl: String,
            username: String,
            password: String,
            serverName: String,
            serverId: String
        ): String {
            val encodedUrl = encodeNavigationArgument(serverUrl)
            val encodedUsername = encodeNavigationArgument(username)
            val encodedPassword = encodeNavigationArgument(password)
            val encodedName = encodeNavigationArgument(serverName)
            val encodedServerId = encodeNavigationArgument(serverId)
            return "server_providers?serverUrl=$encodedUrl&username=$encodedUsername&password=$encodedPassword&serverName=$encodedName&serverId=$encodedServerId"
        }
    }

    data object ServerModelFilter : Screen("server_model_filter") {
        fun createRoute(
            serverUrl: String,
            username: String,
            password: String,
            serverName: String,
            serverId: String
        ): String {
            val encodedUrl = encodeNavigationArgument(serverUrl)
            val encodedUsername = encodeNavigationArgument(username)
            val encodedPassword = encodeNavigationArgument(password)
            val encodedName = encodeNavigationArgument(serverName)
            val encodedServerId = encodeNavigationArgument(serverId)
            return "server_model_filter?serverUrl=$encodedUrl&username=$encodedUsername&password=$encodedPassword&serverName=$encodedName&serverId=$encodedServerId"
        }
    }

    data object ServerMcp : Screen("server_mcp") {
        fun createRoute(
            serverUrl: String,
            username: String,
            password: String,
            serverName: String,
            serverId: String,
        ): String {
            val encodedUrl = encodeNavigationArgument(serverUrl)
            val encodedUsername = encodeNavigationArgument(username)
            val encodedPassword = encodeNavigationArgument(password)
            val encodedName = encodeNavigationArgument(serverName)
            val encodedServerId = encodeNavigationArgument(serverId)
            return "server_mcp?serverUrl=$encodedUrl&username=$encodedUsername&password=$encodedPassword&serverName=$encodedName&serverId=$encodedServerId"
        }
    }
    
    data object Settings : Screen("settings")
    data object SyncSettings : Screen("sync_settings")
    data object Diagnostics : Screen("diagnostics")
    data object About : Screen("about")
}
