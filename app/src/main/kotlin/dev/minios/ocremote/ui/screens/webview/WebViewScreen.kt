package dev.minios.ocremote.ui.screens.webview

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.Uri
import android.util.Base64
import dev.minios.ocremote.logging.AppLogger as Log
import android.view.ViewGroup
import android.webkit.*
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import com.google.accompanist.swiperefresh.SwipeRefresh
import com.google.accompanist.swiperefresh.SwipeRefreshIndicator
import com.google.accompanist.swiperefresh.rememberSwipeRefreshState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import kotlinx.coroutines.flow.SharedFlow
import dev.minios.ocremote.ui.components.ServerConnectionBanner
import dev.minios.ocremote.distribution.WebOriginPolicy
import dev.minios.ocremote.BuildConfig
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import kotlinx.coroutines.launch
import dev.minios.ocremote.R

/**
 * WebView Screen - loads the remote OpenCode Web UI
 *
 * This replaces all native Chat/Session screens with the full-featured
 * web UI served by the OpenCode server, while the Android foreground
 * service keeps the SSE connection alive in the background.
 *
 * Features:
 * - Pull-to-refresh gesture for page reload
 * - System back button navigates WebView history
 * - Full-screen (no top bar)
 * - Reacts to deep-link navigation events (navigateUrlFlow) even when
 *   the WebView is already open, by calling loadUrl() on the existing instance.
 */
@Composable
fun WebViewScreen(
    serverUrl: String,
    username: String,
    password: String,
    serverName: String,
    initialPath: String = "",
    navigateUrlFlow: kotlinx.coroutines.flow.Flow<String>? = null,
    isServerConnected: Boolean = true,
    isServerConnecting: Boolean = false,
    onConnectServer: () -> Unit = {},
    canConnectServer: Boolean = true,
    onNavigateBack: () -> Unit
) {
    // Build the full URL: serverUrl + initialPath (for session deep-links)
    val fullUrl = remember(serverUrl, initialPath) {
        if (initialPath.isNotBlank()) {
            serverUrl.trimEnd('/') + initialPath
        } else {
            serverUrl
        }
    }
    
    var webView by remember(serverUrl, username, password) { mutableStateOf<WebView?>(null) }
    var isLoading by remember { mutableStateOf(true) }
    var isRefreshing by remember { mutableStateOf(false) }
    var hasLoadedAnyUrl by remember(fullUrl, username, password) { mutableStateOf(false) }
    var needsOnlineReload by remember(fullUrl, username, password) { mutableStateOf(true) }
    var reconnectUrl by remember(fullUrl, username, password) { mutableStateOf(fullUrl) }
    val currentServerConnected by rememberUpdatedState(isServerConnected)
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }

    // File chooser support for <input type="file"> in WebView
    var fileChooserCallback by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }

    val fileChooserLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        Log.d("WebViewScreen", "File chooser result: ${uris.size} files selected")
        fileChooserCallback?.onReceiveValue(uris.toTypedArray())
        fileChooserCallback = null
    }

    // Build Basic Auth header
    val authHeader = remember(username, password) {
        if (username.isNotBlank()) {
            val credentials = "$username:$password"
            "Basic " + Base64.encodeToString(credentials.toByteArray(), Base64.NO_WRAP)
        } else {
            null
        }
    }

    val client = remember(serverUrl, username, password) {
        ScopedWebViewClient(serverUrl, username, password, authHeader,
            onStarted = { url ->
                if (currentServerConnected) {
                    reconnectUrl = url
                    needsOnlineReload = true
                }
                isLoading = true
            },
            onFinished = { onlineSuccess ->
                if (onlineSuccess && currentServerConnected) needsOnlineReload = false
                isLoading = false
                isRefreshing = false
            },
            openExternal = { context.startActivity(it) },
            onExternalFailure = { url, error ->
                Log.e("WebViewScreen", "Browser navigation failed (${error.javaClass.simpleName})")
                scope.launch {
                    if (snackbar.showSnackbar(context.getString(R.string.web_opening_failed),
                            context.getString(R.string.artifact_copy_url)) == SnackbarResult.ActionPerformed) {
                        clipboard.setText(AnnotatedString(url))
                    }
                }
            },
        )
    }
    
    // Listen for navigation events from deep-links (notification taps while WebView is open)
    LaunchedEffect(navigateUrlFlow, isServerConnected) {
        navigateUrlFlow?.collect { newUrl ->
            if (!WebOriginPolicy.allows(serverUrl, newUrl)) return@collect
            reconnectUrl = newUrl
            needsOnlineReload = true
            if (!isServerConnected) return@collect
            Log.i("WebViewScreen", "Session deep-link navigation received")
            webView?.let { wv ->
                client.load(wv, newUrl, online = true)
                hasLoadedAnyUrl = true
            }
        }
    }

    // Refresh handler
    fun refresh() {
        if (!isServerConnected) return
        webView?.let { wv ->
            isRefreshing = true
            reconnectUrl = serverUrl
            needsOnlineReload = true
            client.load(wv, serverUrl, online = true)
            hasLoadedAnyUrl = true
        }
    }

    LaunchedEffect(isServerConnected, webView, fullUrl, client) {
        val currentWebView = webView ?: return@LaunchedEffect
        if (isServerConnected) {
            currentWebView.settings.cacheMode = WebSettings.LOAD_DEFAULT
            currentWebView.resumeTimers()
            currentWebView.onResume()
            if (needsOnlineReload) {
                client.load(currentWebView, reconnectUrl, online = true)
                hasLoadedAnyUrl = true
            }
        } else {
            if (!hasLoadedAnyUrl) {
                client.load(currentWebView, fullUrl, online = false)
                hasLoadedAnyUrl = true
            } else {
                client.offline(currentWebView)
            }
            currentWebView.onPause()
            currentWebView.pauseTimers()
            isLoading = false
            isRefreshing = false
        }
    }

    // Handle system back button: go back in WebView history, or exit if at root
    BackHandler {
        if (webView?.canGoBack() == true) {
            webView?.goBack()
        } else {
            onNavigateBack()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
    ) {
        if (!isServerConnected) {
            ServerConnectionBanner(connecting = isServerConnecting, onConnect = onConnectServer, canConnect = canConnectServer)
        }
        Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
        SwipeRefresh(
            state = rememberSwipeRefreshState(isRefreshing),
            onRefresh = { refresh() },
            swipeEnabled = isServerConnected,
            indicator = { state, trigger ->
                SwipeRefreshIndicator(
                    state = state,
                    refreshTriggerDistance = trigger,
                    backgroundColor = MaterialTheme.colorScheme.surface,
                    contentColor = MaterialTheme.colorScheme.primary,
                )
            },
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .navigationBarsPadding()  // Add padding for navigation bar
                    .imePadding()  // Shrink when keyboard appears
            ) {
            // WebView
            key(client) { AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { context ->
                    @SuppressLint("SetJavaScriptEnabled")
                    val wv = WebView(context).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )

                        settings.apply {
                            javaScriptEnabled = true
                            domStorageEnabled = true
                            databaseEnabled = true
                            allowContentAccess = true
                            allowFileAccess = false
                            mixedContentMode = if (BuildConfig.IS_PLAY) WebSettings.MIXED_CONTENT_NEVER_ALLOW
                                else WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                            useWideViewPort = true
                            loadWithOverviewMode = true
                            setSupportZoom(true)
                            builtInZoomControls = true
                            displayZoomControls = false
                            // Allow WebSocket connections
                            javaScriptCanOpenWindowsAutomatically = true
                            // Cache settings for better offline experience
                            cacheMode = WebSettings.LOAD_DEFAULT
                            // User agent
                            userAgentString = "$userAgentString OpenCodeAndroid/1.0"
                        }

                        webViewClient = client

                        webChromeClient = object : WebChromeClient() {
                            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                isLoading = newProgress < 100
                            }

                            override fun onShowFileChooser(
                                webView: WebView?,
                                callback: ValueCallback<Array<Uri>>?,
                                params: FileChooserParams?
                            ): Boolean {
                                Log.d("WebViewScreen", "onShowFileChooser: mode=${params?.mode}, acceptTypes=${params?.acceptTypes?.toList()}")
                                // Cancel any previous pending callback
                                fileChooserCallback?.onReceiveValue(null)
                                fileChooserCallback = callback

                                val mimeTypes = params?.acceptTypes
                                    ?.filter { it.isNotBlank() }
                                    ?.toTypedArray()
                                    ?: arrayOf("*/*")
                                if (mimeTypes.isEmpty()) {
                                    fileChooserLauncher.launch(arrayOf("*/*"))
                                } else {
                                    fileChooserLauncher.launch(mimeTypes)
                                }
                                return true
                            }
                        }
                    }

                    webView = wv
                    wv
                },
                update = { /* WebView state is managed internally */ },
                onRelease = { it.stopLoading(); it.destroy() },
            ) }

            if (!isServerConnected) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {},
                        ),
                )
            }

            // Loading indicator overlay
            if (isLoading) {
                dev.minios.ocremote.ui.components.LoadingLine(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f)
                )
            }
            dev.minios.ocremote.ui.components.AppSnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
        }
    }
    }
    }
}
