package dev.minios.ocremote.distribution

import java.net.URI

/** Compare actual origins, never URL prefixes (which admit sibling hosts and ports). */
object WebOriginPolicy {
    fun sameOrigin(base: String, candidate: String): Boolean = runCatching {
        val expected = URI(base)
        val actual = URI(candidate)
        fun port(uri: URI): Int = if (uri.port != -1) uri.port else when (uri.scheme?.lowercase()) {
            "https" -> 443
            "http" -> 80
            else -> -1
        }
        expected.host != null && actual.host != null && actual.rawUserInfo == null &&
            expected.scheme.equals(actual.scheme, true) && expected.host.equals(actual.host, true) &&
            port(expected) == port(actual)
    }.getOrDefault(false)

    fun allows(base: String, candidate: String): Boolean =
        sameOrigin(base, candidate) && DistributionPolicy.allowsTransport(candidate)
}
