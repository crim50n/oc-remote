package dev.minios.ocremote.ui.screens.sessions

import dev.minios.ocremote.domain.model.ServerArtifact
import java.net.URI
import java.util.UUID

data class ArtifactTarget(
    val sessionId: String,
    val directory: String,
    val workspaceId: String?,
    val configurationRevision: Long,
    val locationRevision: Long,
)

data class ArtifactDraftText(
    val title: String = "",
    val entry: String = "index.html",
    val files: Map<String, String> = mapOf("index.html" to ""),
    val provider: String? = null,
)

/** All keystrokes are retained; checkpoint is an explicit in-memory save, never a remote write. */
data class ArtifactDraft(
    val key: String = UUID.randomUUID().toString(),
    val target: ArtifactTarget,
    val text: ArtifactDraftText = ArtifactDraftText(),
    val checkpoint: ArtifactDraftText? = null,
    val base: ServerArtifact.Content? = null,
    val selectedFile: String = text.entry,
    val newFilePath: String = "",
    val uncertain: Boolean = false,
    val conflict: Boolean = false,
    val acknowledgement: ServerArtifact? = null,
) {
    val dirty: Boolean get() = text != checkpoint
    val unpublished: Boolean get() = base == null || text.title != base.info.title ||
        text.entry != base.info.entry || text.files != base.files
}

internal fun validArtifactPath(path: String): Boolean = path.isNotBlank() && !path.startsWith('/') &&
    '\\' !in path && path.split('/').none { it in setOf("", ".", "..") } &&
    path.none { it.code < 32 || it.code == 127 }

internal fun validArtifactDraft(text: ArtifactDraftText): Boolean = text.title.isNotBlank() &&
    text.files.isNotEmpty() && text.entry in text.files && text.files.keys.all(::validArtifactPath) &&
    artifactDraftWithinLimit(text)

/** Same UTF-16 character budget as the existing API adapter, checked before reserving a mutation. */
internal fun artifactDraftWithinLimit(text: ArtifactDraftText): Boolean =
    text.files.entries.sumOf { it.key.length.toLong() + it.value.length } <= 2L * 1024 * 1024

/** Browser links are never given auth headers or credentials. Relative provider URLs use server origin. */
internal fun artifactPublishedUrl(raw: String, serverUrl: String): String? = runCatching {
    if (raw.isBlank() || raw.any { it.isWhitespace() || it.code < 32 } || '\\' in raw) return@runCatching null
    val reference = URI(raw)
    val url = if (reference.isAbsolute) reference else {
        if (!raw.startsWith('/') || raw.startsWith("//")) return@runCatching null
        val base = URI(serverUrl)
        URI(base.scheme, null, base.host, base.port, "/", null, null).resolve(reference)
    }
    if (url.scheme?.lowercase() !in setOf("https", "http") || url.host.isNullOrBlank() ||
        url.rawUserInfo != null || url.port !in -1..65535) return@runCatching null
    url.toASCIIString()
}.getOrNull()
