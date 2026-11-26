package dev.minios.ocremote.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import dev.minios.ocremote.SessionDeepLink
import dev.minios.ocremote.data.repository.ServerRepository
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.IOException

/** Resolves external delivery against the current registry; only the graph can perform a transition. */
@OptIn(ExperimentalCoroutinesApi::class)
@Composable
internal fun SessionNotificationIngress(
    events: MutableSharedFlow<SessionDeepLink>,
    servers: ServerRepository,
    onHandled: (String) -> Unit,
    onOpen: (NotificationSessionTarget) -> Unit,
) {
    val handle by rememberUpdatedState(onHandled)
    val open by rememberUpdatedState(onOpen)
    LaunchedEffect(events, servers) {
        // NavController and the activity's delivery acknowledgement both require Android's main thread.
        withContext(Dispatchers.Main.immediate) {
            events.collectLatest { event ->
                events.resetReplayCache()
                val target = NotificationSessionTarget(event.serverId, event.sessionId)
                val profiles = try {
                    servers.servers.first()
                } catch (error: IOException) {
                    Log.e("NavigationIngress", "Unable to read saved servers for session navigation", error)
                    return@collectLatest
                }
                if (notificationSessionServer(target, profiles) != null &&
                    target.sessionId.isNotBlank() && target.sessionId.none(Char::isISOControl)
                ) {
                    open(target)
                }
                handle(event.deliveryId)
            }
        }
    }
}
