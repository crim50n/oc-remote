package dev.minios.ocremote.ui.screens.sessions

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.UUID

internal fun artifactMime(path: String): String = when (path.substringAfterLast('.').lowercase()) {
    "html", "htm" -> "text/html"
    "css" -> "text/css"
    "js", "mjs" -> "application/javascript"
    "json", "map" -> "application/json"
    "svg" -> "image/svg+xml"
    "txt", "md" -> "text/plain"
    else -> "application/octet-stream"
}

/** A fresh origin per preview; the only readable resources are this immutable string-file snapshot. */
internal class ArtifactPreviewPolicy(files: Map<String, String>, val entry: String) {
    private val files = files.toMap()
    val origin = "https://artifact-${UUID.randomUUID()}.ocremote.invalid"
    val entryUrl: String? = entry.takeIf { validArtifactPath(it) && it in files }?.let { path ->
        "$origin/" + path.split('/').joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
    }

    fun path(url: String, method: String = "GET"): String? = runCatching {
        if (method != "GET") return@runCatching null
        val uri = URI(url)
        if (uri.scheme != "https" || uri.rawAuthority != URI(origin).rawAuthority || uri.rawUserInfo != null) return@runCatching null
        val raw = uri.rawPath?.removePrefix("/") ?: return@runCatching null
        val parts = raw.split('/').map { part -> URLDecoder.decode(part.replace("+", "%2B"), "UTF-8") }
        if (parts.any { '/' in it || '\\' in it }) return@runCatching null
        parts.joinToString("/").takeIf { validArtifactPath(it) && it in files }
    }.getOrNull()

    fun text(url: String, method: String = "GET"): String? = path(url, method)?.let(files::get)

    companion object {
        const val CSP = "sandbox allow-scripts; default-src 'none'; script-src 'self' 'unsafe-inline'; " +
            "style-src 'self' 'unsafe-inline'; img-src 'self' data:; font-src 'self'; connect-src 'none'; " +
            "frame-src 'none'; worker-src 'none'; object-src 'none'; form-action 'none'; base-uri 'none'"
    }
}
