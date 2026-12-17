package dev.minios.ocremote.ui.navigation

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import dev.minios.ocremote.R
import dev.minios.ocremote.SessionDeepLink
import dev.minios.ocremote.distribution.DistributionPolicy
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.logging.AppLogger as Log
import dev.minios.ocremote.ui.screens.home.usesManagedLocalConnect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException

/** There is at most one pending tap. Retries keep its identity; late results cannot consume a newer tap. */
internal class SessionNotificationDelivery {
    data class Attempt(val link: SessionDeepLink, val retry: Int = 0)

    private val _pending = MutableStateFlow<Attempt?>(null)
    val pending = _pending.asStateFlow()

    fun submit(link: SessionDeepLink) {
        _pending.value = Attempt(link)
    }

    fun retry(attempt: Attempt): Boolean = _pending.compareAndSet(attempt, attempt.copy(retry = attempt.retry + 1))

    fun consume(attempt: Attempt): Boolean = _pending.compareAndSet(attempt, null)
}

internal sealed interface SessionNotificationResolution {
    data class Found(
        val target: NotificationSessionTarget,
        val requiresExplicitLocalConnect: Boolean = false,
    ) : SessionNotificationResolution
    data object Missing : SessionNotificationResolution
    data object ReadUnavailable : SessionNotificationResolution
}

internal suspend fun resolveSessionNotification(
    event: SessionDeepLink,
    isPushTarget: (String, String) -> Boolean = { _, _ -> false },
    read: suspend () -> List<ServerConfig>,
): SessionNotificationResolution {
    val target = NotificationSessionTarget(event.serverId, event.sessionId, event.profileRevision)
    if (!isNotificationId(target.serverId) || !isNotificationId(target.sessionId) || !target.stillSelected(isPushTarget)) {
        return SessionNotificationResolution.Missing
    }
    return try {
        val server = notificationSessionServer(target, read())
        if (server == null || !target.stillSelected(isPushTarget)) SessionNotificationResolution.Missing
        else SessionNotificationResolution.Found(target, usesManagedLocalConnect(server, DistributionPolicy.LOCAL_RUNTIME))
    } catch (error: IOException) {
        Log.e("NavigationIngress", "Unable to read saved servers for session notification",
            IOException(error.javaClass.simpleName))
        SessionNotificationResolution.ReadUnavailable
    }
}

/** The graph performs the transition only after the exact ID is resolved and the delivery is claimed. */
@Composable
internal fun SessionNotificationIngress(
    deliveries: SessionNotificationDelivery,
    foreground: Boolean,
    isForegroundNow: () -> Boolean,
    read: suspend () -> List<ServerConfig>,
    retrySavedServerRead: () -> Unit,
    isPushTarget: (String, String) -> Boolean = { _, _ -> false },
    onOpen: (NotificationSessionTarget, Boolean) -> Unit,
) {
    val pending by deliveries.pending.collectAsState()
    val readRegistry by rememberUpdatedState(read)
    val currentPushTarget by rememberUpdatedState(isPushTarget)
    val open by rememberUpdatedState(onOpen)
    var failed by remember(deliveries) { mutableStateOf<SessionNotificationDelivery.Attempt?>(null) }
    LaunchedEffect(deliveries, pending, foreground) {
        val attempt = pending?.takeIf { foreground && it != failed } ?: return@LaunchedEffect
        val result = resolveSessionNotification(attempt.link, currentPushTarget, readRegistry)
        withContext(Dispatchers.Main.immediate) {
            ensureActive()
            if (!isForegroundNow()) return@withContext
            when (result) {
                is SessionNotificationResolution.Found -> {
                    if (deliveries.consume(attempt) && result.target.stillSelected(currentPushTarget)) {
                        open(result.target, result.requiresExplicitLocalConnect)
                    }
                }
                SessionNotificationResolution.Missing -> deliveries.consume(attempt)
                SessionNotificationResolution.ReadUnavailable -> failed = attempt
            }
        }
    }
    failed?.takeIf { it == pending }?.let { attempt ->
        val dismiss: () -> Unit = { if (deliveries.consume(attempt)) failed = null }
        AlertDialog(
            onDismissRequest = dismiss,
            text = { Text(stringResource(R.string.saved_servers_read_unavailable)) },
            confirmButton = {
                TextButton(onClick = {
                    if (deliveries.retry(attempt)) {
                        failed = null
                        retrySavedServerRead()
                    }
                }) { Text(stringResource(R.string.retry)) }
            },
            dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) } },
        )
    }
}
