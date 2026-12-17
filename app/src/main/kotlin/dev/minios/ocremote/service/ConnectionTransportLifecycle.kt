package dev.minios.ocremote.service

import android.content.Context
import dev.minios.ocremote.data.repository.isPortableSyncServerUrl
import dev.minios.ocremote.domain.model.ServerConfig

internal const val CONNECTION_LIFECYCLE_PREFERENCES = "connection_lifecycle"
internal const val DISCONNECT_REQUEST_PREFIX = "disconnected:"

internal fun hasUserDisconnected(context: Context, serverId: String): Boolean =
    context.getSharedPreferences(CONNECTION_LIFECYCLE_PREFERENCES, Context.MODE_PRIVATE)
        .getBoolean(DISCONNECT_REQUEST_PREFIX + serverId, false)

internal enum class ConnectionTransport {
    BACKGROUND_SSE,
    FOREGROUND_SSE,
    PUSH,
}

internal fun connectionTransport(
    server: ServerConfig,
    appVisible: Boolean,
    pushReadyIds: Set<String>,
): ConnectionTransport = when {
    !isPortableSyncServerUrl(server.url) || server.id !in pushReadyIds -> ConnectionTransport.BACKGROUND_SSE
    appVisible -> ConnectionTransport.FOREGROUND_SSE
    else -> ConnectionTransport.PUSH
}

/** Do not replay a manual Connect on a different revision or start a managed local runtime. */
internal fun restoresConnectionIntent(
    server: ServerConfig,
    requestedRevision: String?,
    explicitlyDisconnected: Boolean,
): Boolean = !explicitlyDisconnected && (
    server.autoConnect || (
        isPortableSyncServerUrl(server.url) && !requestedRevision.isNullOrBlank() &&
            requestedRevision == server.localConnectionRevision
        )
    )
