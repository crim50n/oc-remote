package dev.minios.ocremote.webview

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.material3.MaterialTheme
import androidx.test.platform.app.InstrumentationRegistry
import androidx.compose.ui.viewinterop.AndroidView
import dev.minios.ocremote.BuildConfig
import dev.minios.ocremote.ui.screens.webview.ScopedWebViewClient
import dev.minios.ocremote.ui.screens.webview.externalWebNavigationIntent
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** Actual Chromium + production client over owned loopback sockets. No browser/account/app server. */
class ScopedWebViewRegressionTest {
    @get:Rule val compose = createComposeRule()
    private val view = AtomicReference<WebView>()
    private val generation = mutableIntStateOf(0)
    private var factory: (() -> ScopedWebViewClient)? = null
    private val auth = "Basic " + Base64.getEncoder().encodeToString("fixture-user:fixture-password".toByteArray())

    private fun mount(create: () -> ScopedWebViewClient) {
        factory = create
        compose.setContent {
            key(generation.intValue) {
                AndroidView(modifier = Modifier.fillMaxSize(), factory = { context ->
                    WebView(context).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.allowFileAccess = false
                        settings.mixedContentMode = if (BuildConfig.IS_PLAY) WebSettings.MIXED_CONTENT_NEVER_ALLOW else WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                        webViewClient = factory!!.invoke()
                        view.set(this)
                    }
                }, onRelease = { it.stopLoading(); it.destroy() })
            }
        }
        compose.waitUntil(10_000) { view.get() != null }
    }

    private fun client(base: String, finished: MutableList<Boolean> = CopyOnWriteArrayList(),
        external: (Intent) -> Unit = { error("No external navigation expected") },
        failedExternal: (String, Exception) -> Unit = { _, _ -> error("No browser failure expected") },
    ) = ScopedWebViewClient(base, "fixture-user", "fixture-password", auth, {}, { finished += it }, external, failedExternal)

    private fun load(client: ScopedWebViewClient, url: String, online: Boolean) = compose.runOnIdle {
        client.load(view.get(), url, online)
    }

    private fun script(code: String): String {
        val result = AtomicReference<String>()
        compose.runOnIdle { view.get().evaluateJavascript(code) { result.set(it) } }
        compose.waitUntil(10_000) { result.get() != null }
        return result.get()
    }

    private fun awaitTitle(expected: String) {
        compose.waitUntil(15_000) {
            var title: String? = null
            compose.runOnUiThread { title = view.get()?.title }
            title == expected
        }
    }

    @Test fun coldOfflineCacheLoadsDocumentAndCssWithoutProbeOrCredentialsThenResumesOnline() {
        Loopback(auth).use { server ->
            val completed = CopyOnWriteArrayList<Boolean>()
            var current = client(server.base, completed)
            mount { current }
            load(current, "${server.base}/page", true)
            awaitTitle("cache-fixture")
            compose.waitUntil(10_000) { completed.contains(true) }
            assertTrue(script("getComputedStyle(document.getElementById('cached')).color").contains("1, 2, 3"))
            assertTrue(server.requests.any { it.path == "/global/health" && it.authorization == auth })
            SystemClock.sleep(500) // Chromium's async HTTP-cache write completes before destroying the warm view.
            val before = server.requests.size
            val old = view.get()
            current = client(server.base, completed)
            compose.runOnIdle { generation.intValue++ }
            compose.waitUntil(10_000) { view.get() !== old }
            completed.clear()
            load(current, "${server.base}/page", false)
            awaitTitle("cache-fixture")
            compose.waitUntil(10_000) { completed.isNotEmpty() }
            assertTrue(script("document.getElementById('cached').textContent").contains("CACHED DOCUMENT"))
            assertTrue(script("getComputedStyle(document.getElementById('cached')).color").contains("1, 2, 3"))
            assertEquals(before, server.requests.size)
            load(current, "${server.base}/redirect", true)
            awaitTitle("next-fixture")
            assertTrue(server.requests.any { it.path == "/next" && it.authorization == auth })
        }
    }

    @Test fun reconnectIsDisabledWithoutAnExactSavedOwner() {
        var connections = 0
        compose.setContent {
            MaterialTheme {
                dev.minios.ocremote.ui.screens.webview.WebViewScreen(
                    serverUrl = "http://127.0.0.1:9", username = "fixture-user", password = "fixture-password",
                    serverName = "Deleted fixture", isServerConnected = false, canConnectServer = false,
                    onConnectServer = { connections++ }, onNavigateBack = {},
                )
            }
        }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        compose.onNodeWithText(context.getString(dev.minios.ocremote.R.string.connect)).assertIsNotEnabled()
        compose.runOnIdle { assertEquals(0, connections) }
    }

    @Test fun offlineMissAndFailedOnlineProbeCanRetryWithoutBypassingAuth() {
        Loopback(auth).use { server ->
            val completed = CopyOnWriteArrayList<Boolean>()
            val current = client(server.base, completed)
            mount { current }
            load(current, "${server.base}/page", false)
            compose.waitUntil(10_000) { completed.isNotEmpty() }
            assertTrue(server.requests.isEmpty())
            server.failProbe = true
            completed.clear()
            load(current, "${server.base}/page", true)
            compose.waitUntil(10_000) { completed.contains(false) }
            assertFalse(server.requests.any { it.path == "/page" })
            server.failProbe = false
            load(current, "${server.base}/page", true)
            awaitTitle("cache-fixture")
            assertTrue(server.requests.any { it.path == "/global/health" && it.authorization == auth })
            assertTrue(server.requests.any { it.path == "/page" && it.authorization == auth })
            compose.runOnIdle {
                assertFalse("Neither the offline miss nor the auth attempts may be in browser history",
                    view.get().canGoBack())
                assertFalse(current.goBack(view.get()))
            }

            load(current, "${server.base}/redirect", true)
            awaitTitle("next-fixture")
            assertEquals("${server.base}/next", script("document.URL").trim('"'))
            compose.runOnIdle {
                assertTrue("A genuine same-origin navigation must remain in browser history", current.goBack(view.get()))
            }
            awaitTitle("cache-fixture")
            assertEquals("${server.base}/page", script("document.URL").trim('"'))
            compose.runOnIdle { assertFalse("Back at the session root belongs to the app", current.goBack(view.get())) }
            assertTrue(server.requests.any { it.path == "/next" && it.authorization == auth })
        }
    }

    @Test fun userForeignNavigationHasNoCredentialsAndMissingBrowserKeepsPageForRetry() {
        Loopback(auth, challengeOnly = true).use { foreign ->
            Loopback(auth).use { server ->
                server.foreign = foreign.base
                val pageUrl = "${server.base}/page"
                val foreignUrl = "${foreign.base}/docs?state=x%2Fy"
                val instrumentation = InstrumentationRegistry.getInstrumentation()
                val intents = CopyOnWriteArrayList<Intent>()
                val failures = CopyOnWriteArrayList<String>()
                var missingBrowser = true
                val current = client(server.base, external = { intent ->
                    intents += intent
                    if (missingBrowser) throw ActivityNotFoundException("Fixture has no browser")
                }, failedExternal = { url, _ -> failures += url })
                mount { current }
                load(current, pageUrl, true)
                awaitTitle("cache-fixture")
                compose.waitUntil(10_000) { foreign.requests.any { it.path == "/challenge" } }
                fun tapLink(): Long {
                    val point = JSONArray(script("""
                        (() => {
                            const r = document.getElementById('foreign').getBoundingClientRect();
                            return [r.x + r.width / 2, r.y + r.height / 2, innerWidth];
                        })()
                    """.trimIndent()))
                    val (x, y) = compose.runOnIdle {
                        val wv = view.get()
                        val location = IntArray(2).also { wv.getLocationOnScreen(it) }
                        val scale = wv.width.toFloat() / point.getDouble(2).toFloat()
                        (location[0] + point.getDouble(0).toFloat() * scale) to
                            (location[1] + point.getDouble(1).toFloat() * scale)
                    }
                    val downTime = SystemClock.uptimeMillis()
                    fun inject(action: Int, eventTime: Long) {
                        val event = MotionEvent.obtain(downTime, eventTime, action, x, y, 0)
                            .apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                        try {
                            assertTrue("Failed to inject link touch action $action",
                                instrumentation.uiAutomation.injectInputEvent(event, true))
                        } finally {
                            event.recycle()
                        }
                    }
                    inject(MotionEvent.ACTION_DOWN, downTime)
                    val upTime = SystemClock.uptimeMillis()
                    inject(MotionEvent.ACTION_UP, upTime)
                    return upTime
                }
                val firstRelease = tapLink()
                compose.waitUntil(10_000) { failures.isNotEmpty() }
                assertEquals(listOf(foreignUrl), failures.toList())
                assertEquals(listOf(foreignUrl), intents.map { it.data.toString() })
                assertEquals("cache-fixture", script("document.title").trim('"'))
                assertEquals(pageUrl, script("document.URL").trim('"'))
                compose.runOnIdle { missingBrowser = false }
                // A retry is a fresh gesture, not the second half of Chromium's double tap.
                val retryAfter = firstRelease + ViewConfiguration.getDoubleTapTimeout() + 1L
                SystemClock.sleep((retryAfter - SystemClock.uptimeMillis()).coerceAtLeast(0L))
                tapLink()
                compose.waitUntil(10_000) { intents.size >= 2 }
                assertEquals(listOf(foreignUrl, foreignUrl), intents.map { it.data.toString() })
                assertEquals(listOf(foreignUrl), failures.toList())
                assertEquals(pageUrl, script("document.URL").trim('"'))
                assertTrue("Foreign subresource auth challenge must never receive app credentials",
                    foreign.requests.all { it.authorization == null })
                assertFalse("External navigation must not fetch the link in WebView",
                    foreign.requests.any { it.path.substringBefore('?') == "/docs" })
                intents.forEach {
                    assertEquals(Intent.ACTION_VIEW, it.action)
                    assertTrue(it.categories.contains(Intent.CATEGORY_BROWSABLE))
                    assertNull(it.extras)
                    assertNull(java.net.URI(it.data.toString()).rawUserInfo)
                    assertFalse(it.data.toString().contains("fixture-password"))
                }
                val sanitized = externalWebNavigationIntent("http://user:password@127.0.0.1:1234/docs?state=a%2Fb#section")!!
                assertEquals("http://127.0.0.1:1234/docs?state=a%2Fb#section", sanitized.data.toString())
                assertNull(sanitized.extras)
                assertNull(externalWebNavigationIntent("javascript:alert(1)"))
            }
        }
    }

    private data class Request(val path: String, val authorization: String?)
    private class Loopback(private val auth: String, private val challengeOnly: Boolean = false) : AutoCloseable {
        private val listener = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val base = "http://127.0.0.1:${listener.localPort}"
        val requests = CopyOnWriteArrayList<Request>()
        @Volatile var failProbe = false
        @Volatile var foreign: String? = null
        private val worker = thread(isDaemon = true, name = "webview-loopback") {
            while (!listener.isClosed) {
                val socket = try { listener.accept() } catch (_: Exception) { break }
                thread(isDaemon = true) { socket.use(::respond) }
            }
        }
        private fun respond(socket: Socket) {
            socket.soTimeout = 5_000
            try {
                val reader = socket.getInputStream().bufferedReader()
                val path = reader.readLine()?.split(' ')?.getOrNull(1) ?: return
                val headers = mutableMapOf<String, String>()
                while (true) {
                    val line = reader.readLine() ?: return
                    if (line.isEmpty()) break
                    headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim()
                }
                requests += Request(path, headers["authorization"])
                val status: String
                val extra: String
                val body: String
                when {
                    path == "/global/health" && failProbe -> { status = "503 Unavailable"; extra = ""; body = "unavailable" }
                    challengeOnly || headers["authorization"] != auth -> {
                        status = "401 Unauthorized"; extra = "WWW-Authenticate: Basic realm=\"fixture-${listener.localPort}\"\r\n"; body = "auth required"
                    }
                    path == "/redirect" -> { status = "302 Found"; extra = "Location: /next\r\n"; body = "" }
                    path == "/style.css" -> { status = "200 OK"; extra = "Content-Type: text/css\r\nCache-Control: public, max-age=86400\r\n"; body = "#cached{color:rgb(1,2,3)}" }
                    path == "/global/health" -> { status = "200 OK"; extra = "Content-Type: application/json\r\nCache-Control: no-store\r\n"; body = "{\"healthy\":true}" }
                    else -> {
                        status = "200 OK"; extra = "Content-Type: text/html\r\nCache-Control: public, max-age=86400\r\n"
                        body = if (path == "/next") "<html><title>next-fixture</title><body>NEXT</body></html>"
                        else "<html><head><meta name='viewport' content='width=device-width,initial-scale=1'><title>cache-fixture</title><link rel='stylesheet' href='/style.css'></head><body><div id='cached'>CACHED DOCUMENT</div>" +
                            (foreign?.let { "<a id='foreign' style='display:block;padding:30px' href='$it/docs?state=x%2Fy'>External docs</a><img src='$it/challenge'>" } ?: "") + "</body></html>"
                    }
                }
                val bytes = body.toByteArray()
                socket.getOutputStream().apply {
                    write("HTTP/1.1 $status\r\n${extra}Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                    write(bytes); flush()
                }
            } catch (_: Exception) { /* Teardown can close an in-flight fixture socket. */ }
        }
        override fun close() { listener.close(); worker.join(2_000) }
    }
}
