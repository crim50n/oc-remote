package dev.minios.ocremote.ui.screens.sessions

import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

/** Checks real native configuration and interception. Does not claim browser CSP execution coverage. */
class ArtifactPreviewBoundaryTest {
    private fun request(url: String, method: String = "GET") = object : WebResourceRequest {
        override fun getUrl(): Uri = Uri.parse(url)
        override fun isForMainFrame() = true
        override fun isRedirect() = false
        override fun hasGesture() = false
        override fun getMethod() = method
        override fun getRequestHeaders(): Map<String, String> = emptyMap()
    }

    @Test fun productionWebViewDisablesNativeFilesNetworkStorageAndPopupAndServesOnlySnapshot() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val policy = ArtifactPreviewPolicy(mapOf("index.html" to "<h1>Offline</h1>"), "index.html")
            val view = artifactPreviewWebView(instrumentation.targetContext, policy)
            try {
                assertTrue(view.settings.javaScriptEnabled)
                assertFalse(view.settings.allowFileAccess)
                assertFalse(view.settings.allowContentAccess)
                assertTrue(view.settings.blockNetworkLoads)
                assertFalse(view.settings.domStorageEnabled)
                assertFalse(view.settings.databaseEnabled)
                assertFalse(view.settings.javaScriptCanOpenWindowsAutomatically)
                assertFalse(view.settings.supportMultipleWindows())
                assertEquals(WebSettings.MIXED_CONTENT_NEVER_ALLOW, view.settings.mixedContentMode)
                val client = view.webViewClient
                val local = client.shouldInterceptRequest(view, request(policy.entryUrl!!))!!
                assertEquals(200, local.statusCode)
                assertEquals(ArtifactPreviewPolicy.CSP, local.responseHeaders["Content-Security-Policy"])
                assertEquals("<h1>Offline</h1>", local.data.bufferedReader().use { it.readText() })
                listOf("https://external.example/", "file:///data/data/app/private", "content://media/private",
                    "javascript:alert(1)", "data:text/html,test", "intent://open", "${policy.origin}/missing.html").forEach { url ->
                    assertTrue(url, client.shouldOverrideUrlLoading(view, request(url)))
                    assertEquals(url, 404, client.shouldInterceptRequest(view, request(url))!!.statusCode)
                }
                assertEquals(404, client.shouldInterceptRequest(view, request(policy.entryUrl!!, "POST"))!!.statusCode)
            } finally { view.stopLoading(); view.destroy() }
        }
    }
}
