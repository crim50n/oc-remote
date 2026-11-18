package dev.minios.ocremote.ui.navigation

import dev.minios.ocremote.data.api.ServerProtocol
import java.net.URLDecoder

internal sealed interface NotificationSessionDestination {
    data class Native(val sessionId: String) : NotificationSessionDestination
    data class Web(val link: SessionWebLink) : NotificationSessionDestination
}

internal fun notificationSessionDestination(
    nativeUi: Boolean,
    baseUrl: String,
    protocol: ServerProtocol?,
    rawId: String,
    oldPath: String,
): NotificationSessionDestination? {
    val id = notificationSessionId(rawId, oldPath)
    if (nativeUi) return id?.let(NotificationSessionDestination::Native)
    val link = id?.let { sessionWebLink(baseUrl, protocol, it) }
    // Keep the actual session in-app when a cold/unknown protocol cannot produce a web route.
    if (id != null && link == null) return NotificationSessionDestination.Native(id)
    return (link ?: sessionWebBaseUrl(baseUrl)?.let { SessionWebLink(it, "") })
        ?.let(NotificationSessionDestination::Web)
}

/** Raw IDs are authoritative. Paths only recover notifications posted by older app versions. */
internal fun notificationSessionId(rawId: String, oldPath: String): String? {
    if (rawId.isNotBlank()) return rawId.takeUnless { it.any(Char::isISOControl) || it in setOf(".", "..") }
    val path = oldPath.trimEnd('/')
    val serverRoute = Regex("^/server/[^/?#]+/session/([^/?#]+)$").matchEntire(path)
    val legacyRoute = Regex("^/[^/?#]+/session/([^/?#]+)$").matchEntire(path)
    val id = try {
        serverRoute?.groupValues?.get(1)?.let { URLDecoder.decode(it.replace("+", "%2B"), "UTF-8") }
            ?: legacyRoute?.groupValues?.get(1)
    } catch (_: IllegalArgumentException) {
        null
    }
    return id?.takeUnless { it.isBlank() || it.any(Char::isISOControl) || it in setOf(".", "..") }
}

/** An existing WebView owns its auth header; it must never receive another connection's URL. */
internal fun notificationCanReuseWebView(
    currentBase: String,
    currentUsername: String,
    currentPassword: String,
    targetBase: String,
    targetUsername: String,
    targetPassword: String,
): Boolean {
    val current = sessionWebBaseUrl(currentBase) ?: return false
    val target = sessionWebBaseUrl(targetBase) ?: return false
    return current == target && currentUsername == targetUsername && currentPassword == targetPassword
}
