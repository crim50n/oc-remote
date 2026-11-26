package dev.minios.ocremote.ui.navigation

import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.service.OpenCodeConnectionService

internal data class NotificationSessionTarget(val serverId: String, val sessionId: String)

/** The only input fields accepted from a session notification, including ones posted by older builds. */
internal fun notificationSessionTarget(stringExtra: (String) -> String?): NotificationSessionTarget? {
    val serverId = notificationId(stringExtra(OpenCodeConnectionService.EXTRA_SERVER_ID)) ?: return null
    val sessionId = notificationId(stringExtra(OpenCodeConnectionService.EXTRA_SESSION_ID)) ?: return null
    return NotificationSessionTarget(serverId, sessionId)
}

internal fun notificationSessionServer(
    target: NotificationSessionTarget,
    servers: List<ServerConfig>,
): ServerConfig? = servers.singleOrNull { it.id == target.serverId }

private fun notificationId(value: String?): String? =
    value?.takeUnless { it.isBlank() || it.any(Char::isISOControl) || it == "." || it == ".." }
