package dev.minios.ocremote.ui.navigation

import androidx.navigation.NamedNavArgument
import androidx.navigation.NavType
import androidx.navigation.navArgument
import java.net.URI
import java.net.URISyntaxException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

internal fun encodeNavigationArgument(value: String): String =
    URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20")

internal enum class ServerRouteArgument(val key: String, val default: Any? = null) {
    SERVER_ID("serverId"),
    SESSION_ID("sessionId"),
    OPEN_TERMINAL("openTerminal", false),
    OWNER_TAB_KEY("ownerTabKey", ""),
    DIRECTORY("directory"),
    FILE_PATH("filePath", ""),
    WORKSPACE_ID("workspaceId", ""),
    INITIAL_PATH("initialPath", ""),
    PROFILE_REVISION("profileRevision"),
    LOCATION_REVISION("locationRevision"),
}

/** A server-relative URL path, never a URL, authority, query, fragment, or traversal. */
internal fun validatedWebViewPath(path: String): String? {
    if (path.isEmpty()) return path // The server's web root.
    if (!path.startsWith('/') || path.startsWith("//") || path.any { it == '\\' || it.isISOControl() }) return null
    val uri = try {
        URI(path)
    } catch (_: URISyntaxException) {
        return null
    }
    if (uri.isAbsolute || uri.rawAuthority != null || uri.rawQuery != null || uri.rawFragment != null) return null
    val decoded = uri.path ?: return null
    if (decoded.startsWith("//") || decoded.any { it == '\\' || it.isISOControl() }) return null
    if (decoded.split('/').any { it == "." || it == ".." }) return null
    return path // Preserve encoded characters; Navigation encodes the whole argument separately.
}

/** Navigation routes for the app. Server-scoped destinations carry references, not connections. */
internal sealed class Screen(val route: String) {
    sealed class ServerScoped(
        route: String,
        vararg extraParameters: ServerRouteArgument,
    ) : Screen(route) {
        private val parameters = listOf(ServerRouteArgument.SERVER_ID, *extraParameters)
        val routePattern = parameters.joinToString("&", prefix = "$route?") { "${it.key}={${it.key}}" }
        val arguments: List<NamedNavArgument> by lazy {
            parameters.map { parameter ->
                navArgument(parameter.key) {
                    type = if (parameter.default is Boolean) NavType.BoolType else NavType.StringType
                    parameter.default?.let { defaultValue = it }
                }
            }
        }

        protected fun serverRoute(serverId: String, vararg extras: Pair<ServerRouteArgument, Any?>): String {
            val values = mapOf(ServerRouteArgument.SERVER_ID to serverId, *extras)
            return parameters.mapNotNull { parameter ->
                values[parameter]?.let { "${parameter.key}=${encodeNavigationArgument(it.toString())}" }
            }.joinToString("&", prefix = "$route?")
        }
    }

    data object Home : Screen("home")
    data object UpdateDetails : Screen("update_details")
    data object CrossServerSessions : Screen("cross_server_sessions")
    data object Voice : Screen("voice") {
        // Keep the old destination ID for restored navigation state. The legacy settings
        // argument is not emitted by any new request and cannot open call controls.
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
    }

    data object WebView : ServerScoped("webview", ServerRouteArgument.INITIAL_PATH) {
        fun createRoute(serverId: String, initialPath: String = ""): String? {
            val path = validatedWebViewRoutePath(initialPath) ?: return null
            return serverRoute(serverId, ServerRouteArgument.INITIAL_PATH to path.takeIf { it.isNotEmpty() })
        }
    }

    data object SessionList : ServerScoped("sessions") {
        fun createRoute(serverId: String) = serverRoute(serverId)
    }

    data object Worktrees : ServerScoped("worktrees") {
        fun createRoute(serverId: String) = serverRoute(serverId)
    }

    data object Chat : ServerScoped(
        "chat", ServerRouteArgument.SESSION_ID, ServerRouteArgument.OPEN_TERMINAL, ServerRouteArgument.OWNER_TAB_KEY,
    ) {
        fun createRoute(
            serverId: String,
            sessionId: String,
            openTerminal: Boolean = false,
            ownerTabKey: String? = null,
        ): String = serverRoute(
            serverId,
            ServerRouteArgument.SESSION_ID to sessionId,
            ServerRouteArgument.OPEN_TERMINAL to openTerminal,
            ServerRouteArgument.OWNER_TAB_KEY to ownerTabKey?.takeIf { it.isNotBlank() },
        )
    }

    data object WorkspaceFiles : ServerScoped(
        "workspace_files", ServerRouteArgument.DIRECTORY, ServerRouteArgument.FILE_PATH, ServerRouteArgument.WORKSPACE_ID,
    ) {
        fun createRoute(
            serverId: String,
            directory: String,
            filePath: String = "",
            workspaceId: String? = null,
        ): String = serverRoute(
            serverId,
            ServerRouteArgument.DIRECTORY to directory,
            ServerRouteArgument.FILE_PATH to filePath,
            ServerRouteArgument.WORKSPACE_ID to workspaceId?.takeIf { it.isNotBlank() },
        )
    }

    data object ServerSettings : ServerScoped("server_settings") {
        fun createRoute(serverId: String) = serverRoute(serverId)
    }

    data object ServerProviders : ServerScoped("server_providers") {
        fun createRoute(serverId: String) = serverRoute(serverId)
    }

    data object ServerModelFilter : ServerScoped("server_model_filter") {
        fun createRoute(serverId: String) = serverRoute(serverId)
    }

    data object ServerMcp : ServerScoped("server_mcp") {
        fun createRoute(serverId: String) = serverRoute(serverId)
    }

    /** A chat excursion, not a restorable server-wide desktop tab. */
    data object ChatMcp : ServerScoped(
        "chat_mcp", ServerRouteArgument.SESSION_ID, ServerRouteArgument.DIRECTORY,
        ServerRouteArgument.PROFILE_REVISION, ServerRouteArgument.LOCATION_REVISION,
    ) {
        fun createRoute(
            serverId: String,
            sessionId: String,
            directory: String,
            profileRevision: String?,
            locationRevision: Long,
        ): String? {
            if (sessionId.isBlank() || sessionId.any(Char::isISOControl) || locationRevision < 0L) return null
            if (!validChatMcpDirectory(directory) || profileRevision.isNullOrBlank()) return null
            return serverRoute(
                serverId,
                ServerRouteArgument.SESSION_ID to sessionId,
                ServerRouteArgument.DIRECTORY to directory,
                ServerRouteArgument.PROFILE_REVISION to profileRevision,
                ServerRouteArgument.LOCATION_REVISION to locationRevision,
            )
        }
    }

    data object ServerExtensions : ServerScoped("server_extensions") {
        fun createRoute(serverId: String) = serverRoute(serverId)
    }
    
    data object Settings : Screen("settings")
    data object VoiceSettings : Screen("voice_settings")
    data object SyncSettings : Screen("sync_settings")
    data object Diagnostics : Screen("diagnostics")
    data object About : Screen("about")
}

internal fun validChatMcpDirectory(directory: String?): Boolean =
    !directory.isNullOrBlank() && directory.none(Char::isISOControl)
