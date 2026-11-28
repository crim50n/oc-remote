package dev.minios.ocremote.ui.screens.guiplugin

import android.annotation.SuppressLint
import android.util.Log
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebChromeClient
import android.webkit.ConsoleMessage
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.minios.ocremote.R
import dev.minios.ocremote.ui.components.AppDialog
import dev.minios.ocremote.ui.components.LocalSettingsDesktopLayout
import dev.minios.ocremote.ui.components.SettingsModalClose
import dev.minios.ocremote.ui.screens.chat.ChatUiState
import kotlinx.serialization.json.JsonPrimitive
import java.util.UUID

/** Read-only renderer sandbox. Server reads remain entirely native and explicit. */
@OptIn(ExperimentalLayoutApi::class)
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun GuiPluginPrototypeDialog(
    sessionId: String,
    state: ChatUiState,
    connected: Boolean,
    onClose: () -> Unit,
    controller: GuiPluginController? = null,
) {
    var enabled by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    var failureReason by remember { mutableStateOf("runtime") }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifetime = remember(lifecycle, sessionId) {
        GuiPluginLifetime(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
    }
    var foreground by remember(lifetime) { mutableStateOf(lifetime.foreground) }
    var generation by remember(lifetime) { mutableLongStateOf(lifetime.generation) }
    val serverState = controller?.state?.collectAsState()?.value ?: GuiPluginUiState()
    fun invalidateRuntime() {
        lifetime.invalidate()
        generation = lifetime.generation
    }
    fun closeDialog() {
        controller?.close()
        lifetime.destroy()
        onClose()
    }
    DisposableEffect(lifecycle, lifetime) {
        controller?.open(::invalidateRuntime)
        controller?.foreground(lifetime.foreground)
        val observer = LifecycleEventObserver { _, event ->
            // ON_STOP must invalidate and destroy synchronously: the frame clock may already be paused.
            when (event) {
                Lifecycle.Event.ON_START -> { lifetime.start(); controller?.foreground(true) }
                Lifecycle.Event.ON_STOP -> { lifetime.stop(); controller?.foreground(false) }
                Lifecycle.Event.ON_DESTROY -> { lifetime.destroy(); controller?.close() }
                else -> Unit
            }
            generation = lifetime.generation
            foreground = lifetime.foreground
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            controller?.close()
            lifetime.destroy()
        }
    }
    val snapshot = guiPluginSnapshot(sessionId, state, connected).toString()
    val latestSnapshot = rememberUpdatedState(snapshot)
    val surface = MaterialTheme.colorScheme.onSurface.toArgb()
    val colorScheme = if (MaterialTheme.colorScheme.surface.luminance() < 0.5f) "dark" else "light"
    val runtimeFailure = stringResource(R.string.gui_plugin_runtime_failed)
    val desktop = LocalSettingsDesktopLayout.current
    val runtimeActions: @Composable () -> Unit = {
        TextButton(onClick = { invalidateRuntime(); controller?.disable(); enabled = !enabled; failed = false }) {
            Text(stringResource(if (enabled) R.string.gui_prototype_disable else R.string.gui_prototype_enable))
        }
        TextButton(onClick = {
            invalidateRuntime(); failed = false
            if (serverState.serverMode) controller?.load()
        }, enabled = enabled && (!serverState.serverMode || connected && !serverState.busy && serverState.selected != null)) {
            Text(stringResource(R.string.gui_prototype_reload))
        }
    }
    AppDialog(onDismissRequest = ::closeDialog) {
        Column(
            Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(stringResource(R.string.gui_prototype_title), style = MaterialTheme.typography.titleLarge)
            Text(stringResource(if (dev.minios.ocremote.distribution.DistributionPolicy.SERVER_GUI)
                R.string.gui_plugin_scope else R.string.play_gui_bundled_only), style = MaterialTheme.typography.bodySmall)
            if (controller != null && dev.minios.ocremote.distribution.DistributionPolicy.SERVER_GUI) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = !serverState.serverMode, onClick = {
                        controller.mode(false); enabled = true; failed = false
                    }, label = { Text(stringResource(R.string.gui_plugin_bundled)) })
                    FilterChip(selected = serverState.serverMode, onClick = {
                        controller.mode(true); enabled = true; failed = false
                    }, label = { Text(stringResource(R.string.gui_plugin_server)) })
                }
                if (serverState.serverMode) {
                    Text(stringResource(R.string.gui_plugin_server_scope), style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = controller::refresh, enabled = connected && foreground && !serverState.busy) {
                        Text(stringResource(R.string.gui_plugin_catalog))
                    }
                    if (serverState.busy) dev.minios.ocremote.ui.components.LoadingLine(Modifier.fillMaxWidth())
                    if (serverState.catalogLoaded && serverState.catalog.isEmpty()) Text(stringResource(R.string.gui_plugin_empty))
                    Column(Modifier.heightIn(max = 120.dp).verticalScroll(rememberScrollState())) {
                        serverState.catalog.forEach { id ->
                            FilterChip(selected = serverState.selected == id, onClick = { controller.select(id); failed = false },
                                label = { Text(id) })
                        }
                    }
                    TextButton(onClick = { enabled = true; failed = false; controller.load() },
                        enabled = connected && foreground && !serverState.busy && serverState.selected != null) {
                        Text(stringResource(R.string.gui_plugin_open))
                    }
                    serverState.error?.let { error ->
                        Text(stringResource(when (error) {
                            GuiPluginError.CONTEXT -> R.string.gui_plugin_context_changed
                            GuiPluginError.UNSUPPORTED -> R.string.gui_plugin_v2_required
                            GuiPluginError.AUTH -> R.string.gui_plugin_auth_failed
                            GuiPluginError.MISSING -> R.string.gui_plugin_missing
                            GuiPluginError.RESPONSE -> R.string.gui_plugin_read_failed
                        }), color = MaterialTheme.colorScheme.error)
                    }
                }
            }
            if (!connected && !serverState.serverMode) Text(stringResource(R.string.gui_prototype_offline), style = MaterialTheme.typography.bodySmall)
            if (failed) Text(stringResource(when (failureReason) {
                "module" -> R.string.gui_plugin_module_failed
                "registry" -> R.string.gui_plugin_registry_failed
                "main" -> R.string.gui_plugin_main_failed
                "capability" -> R.string.gui_plugin_capability_failed
                else -> R.string.gui_plugin_runtime_failed
            }), color = MaterialTheme.colorScheme.error)
            if (desktop) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    runtimeActions()
                    TextButton(onClick = ::closeDialog) { Text(stringResource(R.string.close)) }
                }
            }
            if (enabled && foreground && !failed && (!serverState.serverMode || serverState.loaded != null && controller?.current() == true)) key(lifetime, generation) {
                // New WebView, realm and generation on enable/reload/foreground restoration.
                val instance = remember { lifetime.createInstance(generation) }
                val epoch = remember { UUID.randomUUID().toString() }
                val origin = remember { if (serverState.serverMode) guiPluginServerOrigin(epoch) else GUI_PLUGIN_ORIGIN }
                val entry = "$origin/index.html"
                var ready by remember { mutableStateOf(false) }
                var sequence by remember { mutableLongStateOf(0L) }
                var delivered by remember { mutableStateOf("") }
                AndroidView(
                    modifier = Modifier.fillMaxWidth().height(360.dp),
                    factory = { context -> WebView(context).apply {
                        // AndroidView's default WRAP_CONTENT makes Chromium use a zero CSS
                        // layout height, even with the fixed Compose height above.
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                        setBackgroundColor(android.graphics.Color.TRANSPARENT)
                        settings.javaScriptEnabled = true
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        settings.blockNetworkLoads = true
                        settings.domStorageEnabled = false
                        settings.databaseEnabled = false
                        settings.setGeolocationEnabled(false)
                        settings.cacheMode = WebSettings.LOAD_NO_CACHE
                        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                        settings.javaScriptCanOpenWindowsAutomatically = false
                        settings.setSupportMultipleWindows(false)
                        isSaveEnabled = false
                        // Plugin console/error strings may contain secret options. Never forward them to logcat.
                        webChromeClient = object : WebChromeClient() {
                            override fun onConsoleMessage(consoleMessage: ConsoleMessage?) = true
                        }
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true

                            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                                val file = guiPluginAsset(request.url.toString(), request.method, origin)
                                val mime = when (file?.substringAfterLast('.')) {
                                    "html" -> "text/html"
                                    "js" -> "application/javascript"
                                    "css" -> "text/css"
                                    else -> "text/plain"
                                }
                                if (file != null) try {
                                    // Response-header sandbox (not a meta directive) assigns an opaque
                                    // server-document origin, including child realms.
                                    val headers = guiPluginResponseHeaders(serverState.serverMode, file)
                                    return WebResourceResponse(mime, "UTF-8", 200, "OK", headers,
                                        context.assets.open("gui-prototype/$file"))
                                } catch (e: Exception) {
                                    Log.e("GuiPluginPrototype", "Bundled asset unavailable", e)
                                }
                                return WebResourceResponse("text/plain", "UTF-8", 403, "Blocked", emptyMap(), byteArrayOf().inputStream())
                            }

                            override fun onPageFinished(view: WebView, url: String) {
                                if (!instance.isAlive || ready || url != entry ||
                                    serverState.serverMode && controller?.current() != true) return
                                delivered = latestSnapshot.value
                                val color = "#%06X".format(surface and 0xFFFFFF)
                                val bundle = serverState.loaded?.injection()?.let(::guiPluginJavascriptValue) ?: "undefined"
                                view.evaluateJavascript("document.body.style.color=${JsonPrimitive(color)};document.documentElement.style.colorScheme=${JsonPrimitive(colorScheme)};document.getElementById('status').textContent=${JsonPrimitive(runtimeFailure)};window.OCPrototype?.start(${JsonPrimitive(epoch)},${guiPluginJavascriptJson(delivered)},$bundle) === true ? 'ok' : (window.OCPrototype?.failure() ?? 'runtime')") { result ->
                                    if (serverState.serverMode && controller?.current() != true) {
                                        controller?.contextChanged()
                                        instance.release()
                                        return@evaluateJavascript
                                    }
                                    if (instance.isAlive) {
                                        ready = result == "\"ok\""
                                        failed = !ready
                                        if (failed) failureReason = result.trim('"').takeIf {
                                            it in setOf("module", "registry", "main", "capability")
                                        } ?: "runtime"
                                        if (failed) instance.release()
                                        // Publish latest state if native changed during page/setup delivery.
                                        if (ready && delivered != latestSnapshot.value) {
                                            delivered = latestSnapshot.value
                                            view.evaluateJavascript("window.OCPrototype.update(${JsonPrimitive(epoch)},${++sequence},${guiPluginJavascriptJson(delivered)})", null)
                                        }
                                    }
                                }
                            }
                        }
                        val view = this
                        instance.bind {
                            try {
                                view.evaluateJavascript("window.OCPrototype?.destroy()", null)
                                view.stopLoading()
                            } catch (e: Exception) {
                                Log.e("GuiPluginPrototype", "Prototype teardown failed", e)
                            } finally {
                                // ON_STOP can precede AndroidView.onRelease; detach before destroying the realm.
                                (view.parent as? ViewGroup)?.removeView(view)
                                view.removeAllViews()
                                view.destroy()
                            }
                        }
                        if (instance.isAlive) loadUrl(entry)
                    } },
                    update = { view ->
                        if (instance.isAlive && ready && delivered != snapshot && (!serverState.serverMode || controller?.current() == true)) {
                            delivered = snapshot
                            view.evaluateJavascript("window.OCPrototype.update(${JsonPrimitive(epoch)},${++sequence},${guiPluginJavascriptJson(snapshot)})") { result ->
                                if (instance.isAlive && result != "true") {
                                    failed = true
                                    failureReason = "runtime"
                                    instance.release()
                                }
                            }
                        }
                    },
                    onReset = null,
                    onRelease = { instance.release() },
                )
            }
        }
        if (!desktop) {
            FlowRow(
                Modifier.fillMaxWidth().padding(start = 12.dp, end = 8.dp, bottom = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                runtimeActions()
                SettingsModalClose(onClose = ::closeDialog)
            }
        }
    }
}
