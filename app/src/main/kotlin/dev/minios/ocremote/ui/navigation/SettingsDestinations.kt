package dev.minios.ocremote.ui.navigation

import androidx.compose.runtime.remember
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import dev.minios.ocremote.R
import dev.minios.ocremote.data.repository.SavedServerRegistry
import dev.minios.ocremote.data.repository.ServerEventStore
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.ui.screens.about.AboutScreen
import dev.minios.ocremote.ui.screens.server.ChatMcpScope
import dev.minios.ocremote.ui.screens.server.ServerExtensionsScreen
import dev.minios.ocremote.ui.screens.server.ServerMcpScreen
import dev.minios.ocremote.ui.screens.server.ServerModelFilterScreen
import dev.minios.ocremote.ui.screens.server.ServerProvidersScreen
import dev.minios.ocremote.ui.screens.server.ServerSettingsScreen
import dev.minios.ocremote.ui.screens.server.VoiceSettingsScreen
import dev.minios.ocremote.ui.screens.settings.DiagnosticsScreen
import dev.minios.ocremote.ui.screens.settings.SettingsScreen
import dev.minios.ocremote.ui.screens.settings.SyncSettingsScreen
import dev.minios.ocremote.ui.screens.update.UpdateDetailsScreen
import kotlinx.coroutines.flow.Flow

/** Application settings do not depend on a saved server or a workspace. */
internal fun NavGraphBuilder.globalSettingsDestinations(
    nav: NavHostController,
    showTopBar: () -> Boolean,
) {
    val back: () -> Unit = { nav.popBackStack() }
    composable(Screen.Settings.route) {
        SettingsScreen(
            showTopBar = showTopBar(),
            onNavigateBack = back,
            onNavigateToDiagnostics = { nav.navigate(Screen.Diagnostics.route) },
            onNavigateToSync = { nav.navigate(Screen.SyncSettings.route) },
            onNavigateToVoice = { nav.navigate(Screen.VoiceSettings.route) { launchSingleTop = true } },
        )
    }
    composable(Screen.VoiceSettings.route) { entry ->
        VoiceSettingsScreen(
            showTopBar = showTopBar(),
            onNavigateBack = { if (nav.currentBackStackEntry == entry) nav.popBackStack() },
        )
    }
    composable(Screen.SyncSettings.route) { SyncSettingsScreen(onNavigateBack = back, showTopBar = showTopBar()) }
    composable(Screen.Diagnostics.route) { DiagnosticsScreen(onNavigateBack = back) }
    composable(Screen.About.route) {
        AboutScreen(
            showTopBar = showTopBar(),
            onOpenUpdateDetails = { nav.navigate(Screen.UpdateDetails.route) { launchSingleTop = true } },
            onNavigateBack = back,
        )
    }
    composable(Screen.UpdateDetails.route) {
        UpdateDetailsScreen(onNavigateBack = back, showTopBar = showTopBar())
    }
}

internal fun NavGraphBuilder.serverSettingsDestinations(
    nav: NavHostController,
    servers: Flow<SavedServerRegistry>,
    recovery: SavedServerRecovery,
    events: ServerEventStore,
    isConnected: (String) -> Boolean,
    isConnecting: (String) -> Boolean,
    connect: (NavBackStackEntry, ServerConfig) -> Unit,
    showTopBar: () -> Boolean,
) {
    val back: () -> Unit = { nav.popBackStack() }
    serverDestination(Screen.ServerSettings, servers, back, recovery) { entry, server ->
        val id = server.id
        ServerSettingsScreen(
            isServerConnected = isConnected(id),
            isServerConnecting = isConnecting(id),
            onConnectServer = { connect(entry, server) },
            onNavigateBack = back,
            onOpenProviders = { nav.navigate(Screen.ServerProviders.createRoute(id)) },
            onOpenModels = { nav.navigate(Screen.ServerModelFilter.createRoute(id)) },
            onOpenMcp = { nav.navigate(Screen.ServerMcp.createRoute(id)) },
            onOpenExtensions = { nav.navigate(Screen.ServerExtensions.createRoute(id)) { launchSingleTop = true } },
        )
    }
    serverDestination(Screen.ServerExtensions, servers, back, recovery) { entry, server ->
        ServerExtensionsScreen(
            isServerConnected = isConnected(server.id),
            isServerConnecting = isConnecting(server.id),
            onConnectServer = { connect(entry, server) },
            onNavigateBack = back,
            showTopBar = showTopBar(),
        )
    }
    serverDestination(Screen.ServerProviders, servers, back, recovery) { entry, server ->
        ServerProvidersScreen(
            isServerConnected = isConnected(server.id),
            isServerConnecting = isConnecting(server.id),
            onConnectServer = { connect(entry, server) },
            onNavigateBack = back,
        )
    }
    serverDestination(Screen.ServerModelFilter, servers, back, recovery) { entry, server ->
        ServerModelFilterScreen(
            isServerConnected = isConnected(server.id),
            isServerConnecting = isConnecting(server.id),
            onConnectServer = { connect(entry, server) },
            onNavigateBack = back,
        )
    }
    serverDestination(Screen.ServerMcp, servers, back, recovery) { entry, server ->
        ServerMcpScreen(
            isServerConnected = isConnected(server.id),
            isServerConnecting = isConnecting(server.id),
            onConnectServer = { connect(entry, server) },
            onNavigateBack = back,
        )
    }
    serverDestination(Screen.ChatMcp, servers, back, recovery) { entry, server ->
        val sessionId = entry.arguments?.getString(ServerRouteArgument.SESSION_ID.key)
        val directory = entry.arguments?.getString(ServerRouteArgument.DIRECTORY.key)?.takeIf(::validChatMcpDirectory)
        val profileRevision = entry.arguments?.getString(ServerRouteArgument.PROFILE_REVISION.key)
        val locationRevision = entry.arguments?.getString(ServerRouteArgument.LOCATION_REVISION.key)?.toLongOrNull()
        val backToChat: () -> Unit = {
            if (nav.currentBackStackEntry?.id == entry.id) nav.popBackStack()
        }
        if (sessionId.isNullOrBlank() || directory == null || locationRevision == null || locationRevision < 0L ||
            profileRevision.isNullOrBlank() || profileRevision != server.localConnectionRevision
        ) {
            NavigationUnavailable(R.string.workspace_context_unavailable, backToChat)
        } else {
            val scope = remember(server.id, sessionId, directory, locationRevision, events) {
                ChatMcpScope(sessionId, directory, locationRevision, events.forServer(server.id))
            }
            ServerMcpScreen(
                sessionScope = scope,
                isServerConnected = isConnected(server.id),
                isServerConnecting = isConnecting(server.id),
                onConnectServer = { if (scope.isCurrent()) connect(entry, server) },
                onNavigateBack = backToChat,
            )
        }
    }
}
