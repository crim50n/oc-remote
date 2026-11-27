package dev.minios.ocremote.ui.screens.webview

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.webkit.*
import dev.minios.ocremote.distribution.DistributionPolicy
import dev.minios.ocremote.distribution.WebOriginPolicy
import java.io.ByteArrayInputStream
import java.net.URI

internal fun externalWebNavigationIntent(value: String): Intent? {
    val uri = runCatching { URI(value) }.getOrNull() ?: return null
    if (uri.scheme?.lowercase() !in setOf("http", "https") || uri.host.isNullOrBlank() ||
        uri.port != -1 && uri.port !in 1..65535) return null
    // Preserve OAuth state/path/query encoding, but never forward userinfo, app headers or extras.
    val target = buildString {
        append(uri.scheme.lowercase()).append("://").append(uri.rawAuthority.substringAfterLast('@'))
        append(uri.rawPath.orEmpty())
        uri.rawQuery?.let { append('?').append(it) }
        uri.rawFragment?.let { append('#').append(it) }
    }
    return Intent(Intent.ACTION_VIEW, Uri.parse(target)).addCategory(Intent.CATEGORY_BROWSABLE)
}

/** State belongs to one WebView/auth context. Offline cache reads never enter online auth bootstrap. */
internal class ScopedWebViewClient(
    private val base: String,
    private val username: String,
    private val password: String,
    private val authHeader: String?,
    private val onStarted: (String) -> Unit,
    private val onFinished: (Boolean) -> Unit,
    private val openExternal: (Intent) -> Unit,
    private val onExternalFailure: (String, Exception) -> Unit,
) : WebViewClient() {
    private enum class Mode { OFFLINE_CACHE, AUTH_PROBE, ONLINE }
    @Volatile private var mode = Mode.OFFLINE_CACHE
    private val probe = base.trimEnd('/') + "/global/health"
    private var needsAuthentication = authHeader != null
    private var authAnswered = false
    private var bootstrapHistoryPending = false
    private var target = base
    private var failed = false
    private var userNavigation = false

    fun load(view: WebView, url: String, online: Boolean) {
        if (!WebOriginPolicy.allows(base, url)) return
        view.stopLoading()
        target = url
        failed = false
        userNavigation = false
        mode = when {
            !online -> Mode.OFFLINE_CACHE
            needsAuthentication -> Mode.AUTH_PROBE
            else -> Mode.ONLINE
        }
        view.settings.cacheMode = if (online) WebSettings.LOAD_DEFAULT else WebSettings.LOAD_CACHE_ONLY
        view.settings.blockNetworkLoads = !online
        when (mode) {
            Mode.AUTH_PROBE -> {
                authAnswered = false
                bootstrapHistoryPending = true
                view.loadUrl(probe)
            }
            Mode.OFFLINE_CACHE -> view.loadUrl(url) // No Authorization header or auth challenge response offline.
            Mode.ONLINE -> view.loadUrl(url, authHeader?.let { mapOf("Authorization" to it) }.orEmpty())
        }
    }

    fun offline(view: WebView) {
        mode = Mode.OFFLINE_CACHE
        userNavigation = false
        view.stopLoading()
        view.settings.cacheMode = WebSettings.LOAD_CACHE_ONLY
        view.settings.blockNetworkLoads = true
    }

    fun goBack(view: WebView): Boolean {
        if (mode == Mode.AUTH_PROBE || !view.canGoBack()) return false
        // The browser may have committed the real page before its history callback reaches us.
        if (bootstrapHistoryPending) {
            val history = view.copyBackForwardList()
            if (history.currentItem.isBootstrap() ||
                history.getItemAtIndex(history.currentIndex - 1).isBootstrap()
            ) return false
        }
        view.goBack()
        return true
    }

    override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
        if (!bootstrapHistoryPending || mode != Mode.ONLINE || url == null || url == probe ||
            !WebOriginPolicy.allows(base, url)
        ) return
        val history = view.copyBackForwardList()
        if (history.currentItem?.url != url || history.currentItem.isBootstrap()) return
        if (history.currentIndex == 0) {
            bootstrapHistoryPending = false
        } else if (history.getItemAtIndex(history.currentIndex - 1).isBootstrap()) {
            // Only at the first real document, not on later browser navigation or reconnect.
            // Prune the internal probe (including retries) and any pre-bootstrap cache miss.
            view.clearHistory()
            bootstrapHistoryPending = view.copyBackForwardList().currentIndex > 0
        }
    }

    private fun WebHistoryItem?.isBootstrap() = this != null && (url == probe || originalUrl == probe)

    override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
        if (url == null || !WebOriginPolicy.allows(base, url) || mode == Mode.AUTH_PROBE && url != probe) {
            view.stopLoading()
            return
        }
        if (mode != Mode.AUTH_PROBE) onStarted(url)
    }

    override fun onPageFinished(view: WebView, url: String?) {
        if (mode == Mode.AUTH_PROBE) {
            if (!failed && url == probe && WebOriginPolicy.allows(base, url)) {
                needsAuthentication = false
                load(view, target, online = true)
            }
            return
        }
        userNavigation = false
        onFinished(!failed && mode == Mode.ONLINE)
    }

    override fun onReceivedHttpAuthRequest(view: WebView, handler: HttpAuthHandler, host: String?, realm: String?) {
        if (mode == Mode.AUTH_PROBE && !authAnswered && view.url == probe &&
            WebOriginPolicy.allows(base, probe) && username.isNotBlank() &&
            URI(base).host.removeSurrounding("[", "]").equals(host?.removeSurrounding("[", "]"), true)) {
            authAnswered = true
            handler.proceed(username, password)
        } else handler.cancel()
    }

    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
        val url = request.url.toString()
        val blocked = !DistributionPolicy.allowsTransport(url) || when (mode) {
            Mode.AUTH_PROBE -> url != probe
            Mode.OFFLINE_CACHE -> !WebOriginPolicy.allows(base, url)
            Mode.ONLINE -> false
        }
        return if (blocked) WebResourceResponse("text/plain", "utf-8", 403, "Blocked", emptyMap(),
            ByteArrayInputStream(ByteArray(0))) else null
    }

    override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
        if (request.isForMainFrame) { failed = true; onFinished(false) }
    }

    override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
        if (request.isForMainFrame && response.statusCode >= 400) { failed = true; onFinished(false) }
    }

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
        val url = request.url.toString()
        if (request.isForMainFrame && request.hasGesture()) userNavigation = true
        if (WebOriginPolicy.allows(base, url)) return mode == Mode.AUTH_PROBE && url != probe
        if (mode == Mode.ONLINE && request.isForMainFrame &&
            (request.hasGesture() || request.isRedirect && userNavigation)) {
            externalWebNavigationIntent(url)?.let { intent ->
                try { openExternal(intent) }
                catch (e: Exception) { onExternalFailure(intent.data.toString(), e) }
            }
        }
        return true
    }
}
