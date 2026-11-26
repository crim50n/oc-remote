package dev.minios.ocremote.ui.navigation

import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.service.OpenCodeConnectionService

internal data class NotificationSessionTarget(val serverId: String, val sessionId: String)

/** The only input fields accepted from a session notification, including ones posted by older builds. */
internal fun notificationSessionTarget(stringExtra: (String) -> String?): NotificationSessionTarget? {
    val serverId = stringExtra(OpenCodeConnectionService.EXTRA_SERVER_ID)?.takeIf(::isNotificationId) ?: return null
    val sessionId = stringExtra(OpenCodeConnectionService.EXTRA_SESSION_ID)?.takeIf(::isNotificationId) ?: return null
    return NotificationSessionTarget(serverId, sessionId)
}

internal fun notificationSessionServer(
    target: NotificationSessionTarget,
    servers: List<ServerConfig>,
): ServerConfig? = servers.singleOrNull { it.id == target.serverId }

internal fun isNotificationId(value: String): Boolean =
    value.isNotBlank() && value.none(Char::isISOControl) && value != "." && value != ".."
