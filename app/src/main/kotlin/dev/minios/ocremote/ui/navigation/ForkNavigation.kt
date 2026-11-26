package dev.minios.ocremote.ui.navigation

import androidx.lifecycle.Lifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController

/** Different sessions MUST get different entries/ViewModelStores, even with another Chat underneath. */
internal fun NavHostController.openForkSession(source: NavBackStackEntry, forkId: String): Boolean {
    if (currentBackStackEntry?.id != source.id || !source.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return false
    val arguments = source.arguments ?: return false
    val serverId = arguments.getString(ServerRouteArgument.SERVER_ID.key)?.takeIf { it.isNotBlank() } ?: return false
    if (forkId.isBlank()) return false
    if (arguments.getString(ServerRouteArgument.SESSION_ID.key) == forkId) return true
    navigate(Screen.Chat.createRoute(serverId, forkId)) {
        popUpTo(source.destination.id) { inclusive = true }
        // launchSingleTop after this pop can reuse the PARENT Chat's immutable ViewModel.
        launchSingleTop = false
    }
    val destination = currentBackStackEntry ?: return false
    return destination.id != source.id && destination.arguments?.getString(ServerRouteArgument.SERVER_ID.key) == serverId &&
        destination.arguments?.getString(ServerRouteArgument.SESSION_ID.key) == forkId
}
