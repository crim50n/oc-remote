package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.network.DEFAULT_PROXY_EXCLUSIONS
import dev.minios.ocremote.data.network.ProxyExclusions
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.io.IOException
import okhttp3.OkHttpClient
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Credentials

/** Device-only configuration. May contain proxy credentials; never log or put it in SavedState. */
data class VoiceProxyConfiguration(
    val enabled: Boolean = false,
    val url: String = "",
    val noProxy: String = DEFAULT_PROXY_EXCLUSIONS,
) {
    override fun toString() = "VoiceProxyConfiguration(enabled=$enabled, redacted)"
    fun validated(): VoiceProxyConfiguration {
        require(url.length <= 2048 && noProxy.length <= 2048)
        require(url.none(Char::isISOControl))
        if (enabled) route()
        val rules = exclusions()
        return copy(url = url.trim(), noProxy = rules.normalized)
    }
    internal fun route(): VoiceProxyRoute {
        val raw = url.trim()
        val socks = raw.startsWith("socks5://")
        require(socks || raw.startsWith("http://"))
        val parsed = (if (socks) raw.replaceFirst("socks5://", "http://") else raw).toHttpUrl()
        require(parsed.encodedPath == "/" && parsed.query == null && parsed.fragment == null)
        require(!socks || parsed.username.isEmpty() && parsed.password.isEmpty())
        require(':' !in parsed.username)
        require(parsed.username.none(Char::isISOControl) && parsed.password.none(Char::isISOControl))
        require(parsed.password.isEmpty() || parsed.username.isNotEmpty())
        return VoiceProxyRoute(parsed.host, if (socks && URI(raw).port == -1) 1080 else parsed.port, socks, parsed.username, parsed.password)
    }
    internal fun exclusions(): ProxyExclusions = ProxyExclusions.parse(noProxy)
    fun displayEndpoint(): String = if (!enabled || url.isBlank()) "" else route().let {
        "${if (it.socks) "socks5" else "http"}://${if (':' in it.host) "[${it.host}]" else it.host}:${it.port}"
    }
}
internal class VoiceProxyRoute(val host: String, val port: Int, val socks: Boolean,
    private val username: String, private val password: String) {
    val proxy get() = Proxy(if (socks) Proxy.Type.SOCKS else Proxy.Type.HTTP, InetSocketAddress.createUnresolved(host, port))
    val authorization get() = username.takeIf(String::isNotEmpty)?.let { Credentials.basic(it, password) }
    override fun toString() = "VoiceProxyRoute(redacted)"
}

/** No DNS lookup for exclusions. A failed selected proxy never falls back to a direct connection. */
internal class VoiceProxySelector(private val config: VoiceProxyConfiguration) : ProxySelector() {
    private val proxy = config.route().proxy
    private val exclusions = config.exclusions()
    override fun select(uri: URI): List<Proxy> {
        val host = uri.host?.removeSurrounding("[", "]")?.lowercase() ?: throw IOException("Missing destination host")
        return listOf(if (ProxyExclusions.isLoopback(host) || exclusions.matches(host)) Proxy.NO_PROXY else proxy)
    }
    override fun connectFailed(uri: URI?, address: SocketAddress?, failure: IOException?) = Unit
}

internal fun OkHttpClient.Builder.voiceProxy(config: VoiceProxyConfiguration): OkHttpClient.Builder = apply {
    config.validated()
    if (config.enabled) {
        proxy(null) // Explicitly use this selector, not any engine/global fixed proxy.
        proxySelector(VoiceProxySelector(config))
        val route = config.route()
        proxyAuthenticator { actual, response ->
            if (actual?.proxy?.type() != Proxy.Type.HTTP || actual.proxy.address() != route.proxy.address() ||
                response.code != 407 || response.request.header("Proxy-Authorization") != null) null
            else route.authorization?.let { response.request.newBuilder().header("Proxy-Authorization", it).build() }
        }
    }
}
