package dev.minios.ocremote.ui.navigation

import android.content.Context
import android.content.Intent
import android.net.Uri
import dev.minios.ocremote.MainActivity
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.service.OpenCodeConnectionService

internal const val ACTION_OPEN_PUSH_SESSION = "dev.minios.ocremote.OPEN_PUSH_SESSION"

internal data class NotificationSessionTarget(
    val serverId: String,
    val sessionId: String,
    val profileRevision: String? = null,
) {
    fun stillSelected(isPushTarget: (String, String) -> Boolean): Boolean =
        profileRevision?.let { isNotificationId(it) && isPushTarget(serverId, it) } ?: true
}

internal fun pushSessionNotificationIntent(
    context: Context,
    serverId: String,
    sessionId: String?,
    profileRevision: String,
): Intent = Intent(context, MainActivity::class.java).apply {
    action = ACTION_OPEN_PUSH_SESSION
    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
    data = pushSessionNotificationUri(serverId, sessionId, profileRevision)
}

/** Separate from legacy ID-only intents: an invalid or missing push revision cannot bypass validation. */
internal fun pushNotificationSessionTarget(uri: Uri?): NotificationSessionTarget? {
    val parts = uri?.pathSegments ?: return null
    if (parts.size != 3 || parts.any { !isNotificationId(it) }) return null
    val (serverId, sessionId, revision) = parts
    if (uri != pushSessionNotificationUri(serverId, sessionId, revision)) return null
    return NotificationSessionTarget(serverId, sessionId, revision)
}

private fun pushSessionNotificationUri(serverId: String, sessionId: String?, revision: String): Uri =
    Uri.Builder().scheme("ocremote-notification").authority("push-session")
        .appendPath(serverId)
        .apply { if (sessionId != null) appendPath(sessionId) }
        .appendPath(revision)
        .build()

/** The only input fields accepted from a session notification, including ones posted by older builds. */
internal fun notificationSessionTarget(stringExtra: (String) -> String?): NotificationSessionTarget? {
    val serverId = stringExtra(OpenCodeConnectionService.EXTRA_SERVER_ID)?.takeIf(::isNotificationId) ?: return null
    val sessionId = stringExtra(OpenCodeConnectionService.EXTRA_SESSION_ID)?.takeIf(::isNotificationId) ?: return null
    return NotificationSessionTarget(serverId, sessionId)
}

internal fun notificationSessionServer(
    target: NotificationSessionTarget,
    servers: List<ServerConfig>,
): ServerConfig? = servers.singleOrNull { it.id == target.serverId }?.takeIf {
    target.profileRevision == null || it.localConnectionRevision == target.profileRevision
}

internal fun isNotificationId(value: String): Boolean =
    value.isNotBlank() && value.none(Char::isISOControl) && value != "." && value != ".."
