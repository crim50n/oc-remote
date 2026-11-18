package dev.minios.ocremote.data.voice

import dev.minios.ocremote.BuildConfig
import dev.minios.ocremote.distribution.DistributionPolicy
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Applies only to the explicitly selected OpenCode server, never a provider/media endpoint.
 * HTTP(S) URL validation is not another IP/hostname trust policy: the existing distribution
 * policy is authoritative, just as for ordinary server requests. Full honors configured HTTP
 * (including LAN hostnames); Play retains HTTPS/exact-loopback. No DNS trust inference.
 * HTTP exposes server credentials/traffic; users should use a trusted network or HTTPS.
 */
internal object VoiceServerTransport {
    fun allows(baseUrl: String, play: Boolean = BuildConfig.IS_PLAY): Boolean {
        // Match the HTTP engine's hostname syntax (LAN underscores and Unicode IDNs included).
        val url = baseUrl.toHttpUrlOrNull() ?: return false
        if (url.encodedUsername.isNotEmpty() || url.encodedPassword.isNotEmpty() ||
            url.encodedQuery != null || url.encodedFragment != null) return false
        return DistributionPolicy.allowsTransport(baseUrl, play)
    }
}
