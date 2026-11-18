package dev.minios.ocremote.ui.screens.guiplugin

import java.net.URI

internal const val GUI_PLUGIN_ORIGIN = "https://gui-prototype.ocremote.invalid"
internal const val GUI_PLUGIN_ENTRY = "$GUI_PLUGIN_ORIGIN/index.html"

internal fun guiPluginServerOrigin(epoch: String): String {
    require(epoch.matches(Regex("[a-f0-9-]{36}")))
    return "https://gui-$epoch.invalid"
}

internal fun guiPluginResponseHeaders(serverMode: Boolean, file: String): Map<String, String> = buildMap {
    put("Cache-Control", "no-store")
    put("X-Content-Type-Options", "nosniff")
    if (serverMode && file == "index.html") put("Content-Security-Policy", "sandbox allow-scripts")
}

/** Exact local-asset allowlist; every other request receives a local denial, never a network fallback. */
internal fun guiPluginAsset(url: String, method: String, origin: String = GUI_PLUGIN_ORIGIN): String? {
    if (method != "GET") return null
    val uri = try { URI(url) } catch (_: Exception) { return null }
    if (uri.scheme != "https" || uri.rawAuthority != URI(origin).rawAuthority ||
        uri.rawQuery != null || uri.rawFragment != null) return null
    return when (uri.rawPath) {
        "/index.html" -> "index.html"
        "/host.js" -> "host.js"
        "/plugin.css" -> "plugin.css"
        "/layout.css" -> "layout.css"
        else -> null
    }
}
