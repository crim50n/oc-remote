package dev.minios.ocremote.ui.navigation

import dev.minios.ocremote.data.api.ServerProtocol
import java.net.URI
import java.net.URLEncoder
import java.util.Base64
import java.util.Locale

internal data class SessionWebLink(val baseUrl: String, val path: String) {
    val url: String get() = baseUrl + path
}

private val sessionWebGuiPath = Regex("/server/[A-Za-z0-9_-]+(/session/[^/]+)")
private val sessionWebRelativePath = Regex("/session/[^/]+")

/** Persist only the relative session path, never the reversible URL in the upstream GUI key. */
internal fun sessionWebNavigationPath(guiPath: String): String? =
    sessionWebGuiPath.matchEntire(guiPath)?.groupValues?.get(1)?.let(::validatedWebViewRoutePath)

internal fun validatedWebViewRoutePath(path: String): String? =
    validatedWebViewPath(path)?.takeIf { it.isEmpty() || it == "/" || sessionWebRelativePath.matches(it) }

/** Rebuild the upstream GUI key from the currently saved server, including its proxy path. */
internal fun webViewPathForServer(cleanBaseUrl: String, initialPath: String): String? {
    val path = validatedWebViewRoutePath(initialPath) ?: return null
    return if (sessionWebRelativePath.matches(path)) "/server/${webServerKey(cleanBaseUrl)}$path" else path
}

private fun webServerKey(cleanBaseUrl: String): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(cleanBaseUrl.toByteArray(Charsets.UTF_8))

/**
 * V1 1.19.5 utils/session-route.ts and V2 2.2.5 shell/routes/session.ts use the
 * HTTP server key, not the project/directory/workspace or the root tab's ID.
 * The GUI resolves location from the selected session. Authentication stays separate.
 */
internal fun sessionWebLink(baseUrl: String, protocol: ServerProtocol?, sessionId: String): SessionWebLink? {
    if (protocol == null || sessionId.isBlank() || sessionId.any { it.isISOControl() }) return null
    val cleanBase = sessionWebBaseUrl(baseUrl) ?: return null
    val key = webServerKey(cleanBase)
    val id = URLEncoder.encode(sessionId, "UTF-8").replace("+", "%20")
    // Dot-only IDs must not become navigation segments.
    if (sessionId == "." || sessionId == "..") return null
    return SessionWebLink(cleanBase, "/server/$key/session/$id")
}

internal fun sessionWebBaseUrl(baseUrl: String): String? {
    return try {
        val uri = URI(baseUrl)
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme !in setOf("http", "https") || uri.host.isNullOrBlank() || uri.port !in -1..65535) return null
        // Preserve already-escaped proxy paths; never copy query/fragment credentials or userinfo,
        // including inside the base64 server key (encoding is not redaction).
        // The served web GUI registers location.origin: host case and default ports are canonical.
        val port = uri.port.takeUnless { it == -1 || (scheme == "https" && it == 443) || (scheme == "http" && it == 80) }
        val authority = uri.host.lowercase(Locale.ROOT) + (port?.let { ":$it" } ?: "")
        val path = URI(uri.toASCIIString()).rawPath.orEmpty().trimEnd('/')
        "$scheme://$authority$path"
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: java.net.URISyntaxException) {
        null
    }
}
