package dev.minios.ocremote.ui.navigation

import androidx.lifecycle.Lifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController

/** Different sessions MUST get different entries/ViewModelStores, even with another Chat underneath. */
internal fun NavHostController.openForkSession(source: NavBackStackEntry, forkId: String): Boolean {
    if (currentBackStackEntry?.id != source.id || !source.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return false
    val arguments = source.arguments ?: return false
    val serverId = arguments.getString("serverId").orEmpty()
    if (arguments.getString("sessionId") == forkId) return true
    navigate(Screen.Chat.createRoute(
        serverUrl = arguments.getString("serverUrl").orEmpty(), username = arguments.getString("username").orEmpty(),
        password = arguments.getString("password").orEmpty(), serverName = arguments.getString("serverName").orEmpty(),
        serverId = serverId, sessionId = forkId,
    )) {
        popUpTo(source.destination.id) { inclusive = true }
        // launchSingleTop after this pop can reuse the PARENT Chat's immutable ViewModel.
        launchSingleTop = false
    }
    val destination = currentBackStackEntry ?: return false
    return destination.id != source.id && destination.arguments?.getString("serverId") == serverId &&
        destination.arguments?.getString("sessionId") == forkId
}
