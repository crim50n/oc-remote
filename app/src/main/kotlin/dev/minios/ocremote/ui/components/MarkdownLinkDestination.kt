package dev.minios.ocremote.ui.components

import android.annotation.SuppressLint
import androidx.core.util.PatternsCompat
import dev.minios.ocremote.data.api.parseServerFileLink
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal sealed interface MarkdownLinkDestination {
    val value: String

    data class External(override val value: String) : MarkdownLinkDestination
    data class Workspace(override val value: String) : MarkdownLinkDestination
}

private val explicitScheme = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")
private val ipv4Shape = Regex("""\d+\.\d+\.\d+\.\d+""")
private val ipv4Octet = Regex("""0|[1-9]\d{0,2}""")
private val ipv6Shape = Regex("""[0-9a-fA-F:.]+""")
private val networkDiagnostic = Regex(
    """(?i)(?:(?:\[[0-9a-f:.]+]|[a-z0-9_.:-]+):)?\d+(?:-\d+)?/(?:tcp|udp|sctp|dccp|icmpv6?|quic)""",
)
// Some public suffixes are also common code/document/archive extensions.
// Keep ambiguous two-label filenames local; a scheme forces web, ./ forces local.
private val filenameSuffixes = setOf("cc", "gs", "md", "pl", "pm", "py", "rs", "sh", "so", "zip")
private val specialDomainSuffixes = setOf("example", "localhost", "test", "local")
private val safeExternalSchemes = setOf("ftp", "mailto", "tel", "sms", "smsto", "geo")

internal fun isMarkdownNetworkDiagnostic(value: String): Boolean = networkDiagnostic.matches(value)

/** HTTP(S) and bare web hosts are validated lexically; AndroidX bundles its domain pattern. */
internal fun bareMarkdownWebUrl(value: String): String? {
    if (value.none { it == '.' || it == ':' } || value.any { it.isWhitespace() || it in "\\<>\"`" } ||
        isMarkdownNetworkDiagnostic(value)
    ) return null
    val authority = value.takeWhile { it !in "/?#" }
    if (authority.isEmpty() || authority.startsWith('.') || '@' in authority || '%' in authority) return null
    val unbracketedIpv6 = authority.count { it == ':' } >= 2 && !authority.startsWith('[')
    val url = if (unbracketedIpv6) {
        if (authority != value || !ipv6Shape.matches(authority)) return null
        "https://[$authority]"
    } else "https://$value"
    val parsed = url.toHttpUrlOrNull() ?: return null
    val host = parsed.host
    if (':' in host) return url
    if (ipv4Shape.matches(host)) {
        return url.takeIf { host.split('.').all { ipv4Octet.matches(it) && it.toInt() <= 255 } }
    }
    if (host == "localhost") return url.takeIf { ':' in authority }
    val labels = host.trimEnd('.').split('.')
    if (labels.size < 2 || labels.any { label ->
            label.isEmpty() || label.length > 63 || label.startsWith('-') || label.endsWith('-') ||
                label.any { it !in 'a'..'z' && it !in '0'..'9' && it != '-' }
        }) return null
    if (labels.size == 2 && labels.last() in filenameSuffixes && value.none { it == '/' || it == '?' }) return null
    // The public WEB_URL accepts unrecognized TLDs such as settings.gradle.kts, routing
    // workspace paths to a browser. Keep AndroidX's strict autolink semantics instead.
    @SuppressLint("RestrictedApi")
    val knownDomain = PatternsCompat.AUTOLINK_WEB_URL.matcher(host.trimEnd('.')).matches()
    return url.takeIf { labels.last() in specialDomainSuffixes || knownDomain }
}

internal fun markdownLinkDestination(href: String): MarkdownLinkDestination? {
    val value = href.trim().removeSurrounding("<", ">")
    if (value.isEmpty() || value.any { it.isISOControl() }) return null
    if (value.startsWith("http://", true) || value.startsWith("https://", true)) {
        val authority = value.substringAfter("://").takeWhile { it !in "/?#" }
        if (authority.isEmpty() || '@' in authority || value.any { it.isWhitespace() || it in "\\<>\"" } ||
            value.toHttpUrlOrNull() == null
        ) return null
        return MarkdownLinkDestination.External(value)
    }
    if (isMarkdownNetworkDiagnostic(value)) return null
    bareMarkdownWebUrl(value)?.let { return MarkdownLinkDestination.External(it) }
    if (value.startsWith("file:", true)) {
        return value.takeIf { parseServerFileLink(it) != null }?.let(MarkdownLinkDestination::Workspace)
    }
    val scheme = explicitScheme.find(value)?.value?.dropLast(1)?.lowercase()
    if (scheme != null && scheme in safeExternalSchemes) {
        return value.takeIf { it.length > scheme.length + 1 && it.none(Char::isWhitespace) }
            ?.let(MarkdownLinkDestination::External)
    }
    val firstSegment = value.takeWhile { it !in "/?#\\" }
    // Malformed numeric hosts and credential-looking authorities must not fall back to Files.
    val hostWithoutPort = firstSegment.substringBefore(':')
    if (ipv4Shape.matches(hostWithoutPort) || firstSegment.startsWith('[') && ':' in firstSegment ||
        ':' in firstSegment && bareMarkdownWebUrl(hostWithoutPort) != null ||
        firstSegment.startsWith(':') || '@' in firstSegment && '.' in firstSegment.substringAfter('@')
    ) return null
    return value.takeIf { parseServerFileLink(it) != null }?.let(MarkdownLinkDestination::Workspace)
}

internal fun openMarkdownLink(href: String, openWorkspace: (String) -> Unit, openExternal: (String) -> Unit) {
    when (val destination = markdownLinkDestination(href)) {
        is MarkdownLinkDestination.Workspace -> openWorkspace(destination.value)
        is MarkdownLinkDestination.External -> openExternal(destination.value)
        null -> Unit
    }
}
