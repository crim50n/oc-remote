package dev.minios.ocremote.ui.screens.sessions

import android.content.Context
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.minios.ocremote.R

/** Local rendering is never evidence of publication. No native bridge, server credentials or network. */
@Composable
internal fun ArtifactPreview(files: Map<String, String>, entry: String, onClose: () -> Unit) {
    val policy = remember { ArtifactPreviewPolicy(files, entry) }
    ArtifactWorkSurface(stringResource(R.string.artifact_local_preview), onClose) {
        Text(stringResource(R.string.artifact_preview_offline), Modifier.fillMaxWidth().padding(12.dp))
        key(policy.origin) {
            AndroidView(modifier = Modifier.weight(1f).fillMaxWidth().testTag("artifact-web-preview"), factory = { context ->
                artifactPreviewWebView(context, policy)
            }, onReset = null, onRelease = { view -> view.stopLoading(); view.destroy() })
        }
    }
}

/** Internal factory also allows native fixtures to inspect the actual production WebView boundary. */
internal fun artifactPreviewWebView(context: Context, policy: ArtifactPreviewPolicy): WebView =
    WebView(context).apply {
        setBackgroundColor(android.graphics.Color.TRANSPARENT)
        settings.javaScriptEnabled = true
        settings.javaScriptCanOpenWindowsAutomatically = false
        settings.setSupportMultipleWindows(false)
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.blockNetworkLoads = true
        settings.domStorageEnabled = false
        settings.databaseEnabled = false
        settings.cacheMode = WebSettings.LOAD_NO_CACHE
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                policy.path(request.url.toString(), request.method) == null

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                val path = policy.path(request.url.toString(), request.method)
                val text = policy.text(request.url.toString(), request.method)
                val headers = mapOf("Content-Security-Policy" to ArtifactPreviewPolicy.CSP,
                    "X-Content-Type-Options" to "nosniff", "Cache-Control" to "no-store",
                    "Access-Control-Allow-Origin" to "*")
                return WebResourceResponse(path?.let(::artifactMime) ?: "text/plain", "UTF-8",
                    if (text == null) 404 else 200, if (text == null) "Not found" else "OK", headers,
                    text.orEmpty().toByteArray(Charsets.UTF_8).inputStream())
            }
        }
        policy.entryUrl?.let(::loadUrl)
    }
