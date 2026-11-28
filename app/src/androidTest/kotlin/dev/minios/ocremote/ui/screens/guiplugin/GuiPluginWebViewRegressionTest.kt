package dev.minios.ocremote.ui.screens.guiplugin

import android.os.SystemClock
import android.view.View
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.lifecycle.Lifecycle
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.UiController
import androidx.test.espresso.ViewAction
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.minios.ocremote.BuildConfig
import dev.minios.ocremote.R
import dev.minios.ocremote.data.api.GuiPluginBundle
import dev.minios.ocremote.data.api.GuiPluginSource
import dev.minios.ocremote.data.api.ModelLimit
import dev.minios.ocremote.data.api.ProviderInfo
import dev.minios.ocremote.data.api.ProviderModel
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.domain.model.Message
import dev.minios.ocremote.domain.model.Part
import dev.minios.ocremote.domain.model.TimeInfo
import dev.minios.ocremote.ui.components.LocalAmoledTheme
import dev.minios.ocremote.ui.components.LocalSettingsDesktopLayout
import dev.minios.ocremote.ui.screens.chat.ChatMessage
import dev.minios.ocremote.ui.screens.chat.ChatUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.hamcrest.Matcher
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.SequenceInputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/**
 * R6 offline device regression: production dialog, asset interceptor, projector, SDK/CJS plugin
 * and Android WebView. No ViewModel, account, external server or JS-to-native interface.
 * Server-mode cases use a real controller with catalog/bundle fixtures. A loopback listener is only
 * an exfiltration tripwire, never a GUI/API source. DOM assertions are not live-chat/SSE assertions.
 */
@RunWith(AndroidJUnit4::class)
class GuiPluginWebViewRegressionTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val visible = mutableStateOf(true)
    private val sessionId = mutableStateOf("selected")
    private val chat = mutableStateOf(snapshotState())
    private var mounted = false
    private var serverScope: CoroutineScope? = null
    private var serverSource: ServerSource? = null

    @After
    fun disposeDialog() {
        // Restore the clock even if an immediate-teardown assertion failed while frames were frozen.
        compose.mainClock.autoAdvance = true
        if (mounted) {
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            compose.runOnUiThread { visible.value = false }
            compose.waitForIdle()
        }
        compose.runOnUiThread {
            serverScope?.cancel()
            serverSource?.let { source ->
                source.held?.takeIf { it.entered.count == 0L }?.complete(source.bundleValue())
            }
        }
    }

    @Test
    fun bundledWebPageVerticallyCentersShortContentWithoutClippingTallContent() {
        mountDialog()
        val webView = captureWebView()
        awaitJs(webView, "document.getElementById('status')?.hidden === true",
            "bundled web content is ready")
        assertJs(webView, """
            (() => {
                const body = document.body;
                const root = document.getElementById('root');
                const status = document.getElementById('status');
                status.hidden = true;
                root.replaceChildren(Object.assign(document.createElement('div'), {
                    textContent: 'Centered fixture'
                }));
                const item = root.firstElementChild;
                item.style.height = '24px';
                const rect = root.getBoundingClientRect();
                const center = rect.top + rect.height / 2;
                const viewportHeight = document.documentElement.clientHeight;
                const viewportCenter = viewportHeight / 2;
                const { display, justifyContent, minHeight } = getComputedStyle(body);
                const shortCentered = display === 'flex' && justifyContent.includes('center') &&
                    Math.abs(center - viewportCenter) < 5;
                item.style.height = '150vh';
                const tallRect = root.getBoundingClientRect();
                const scrollHeight = document.documentElement.scrollHeight;
                window.__geometryProbe = {
                    display, justifyContent, minHeight, center, viewportCenter,
                    tallHeight: tallRect.height, tallTop: tallRect.top,
                    scrollHeight, innerHeight: window.innerHeight,
                };
                return shortCentered && tallRect.height > viewportHeight && tallRect.top >= -1 &&
                    scrollHeight > window.innerHeight;
            })()
        """.trimIndent())
    }

    @Test
    fun playRendersBundledPluginAndRejectsServerGuiRequests() {
        assumeTrue("Play is the bundled-only distribution", BuildConfig.IS_PLAY)
        val source = ServerSource()
        val controller = serverController(source)
        mountDialog(controller)
        val bundled = captureWebView()
        assertUsage(bundled, 140, 14, "Offline selected")
        compose.onNodeWithText(compose.activity.getString(R.string.play_gui_bundled_only)).assertIsDisplayed()

        // Even a connected controller that can open must not bypass the Play policy.
        compose.runOnIdle {
            controller.mode(true)
            controller.refresh()
            controller.load()
        }
        compose.waitForIdle()
        for (action in listOf(R.string.gui_plugin_server, R.string.gui_plugin_catalog, R.string.gui_plugin_open)) {
            compose.onNodeWithText(compose.activity.getString(action)).assertDoesNotExist()
        }
        assertFalse(controller.state.value.serverMode)
        assertNull(controller.state.value.loaded)
        assertTrue("Play must not read the server GUI catalog", source.catalogDirectories.isEmpty())
        assertTrue("Play must not read a server GUI bundle", source.bundleIds.isEmpty())
        assertSame(bundled, captureWebView())
        assertUsage(bundled, 140, 14, "Offline selected")
    }

    @Test
    fun serverBundleExecutesSdkOptionsLiveSnapshotAndReloadsInOpaqueNetworkIsolatedRealm() {
        assumeFalse("Server GUI is only available in Full", BuildConfig.IS_PLAY)
        val source = ServerSource()
        val controller = serverController(source)
        mountDialog(controller)
        openServerPlugin(controller)
        val first = captureWebView()
        assertServerSlot(first, "r1", 120, "Offline selected")
        assertJs(first, "(window.__retiredServerRealm = true, true)")
        compose.runOnIdle { chat.value = snapshotState(input = 380, title = "Live selected") }
        assertServerSlot(first, "r1", 380, "Live selected")
        assertSame(first, captureWebView())

        // self.origin is the JS security origin; location.origin remains the intercepted HTTPS URL.
        // document.origin is absent in Chromium versions that removed that non-standard property.
        assertJs(first, """
            self.origin === 'null' && location.origin === new URL(location.href).origin &&
            /^https:\/\/gui-[a-f0-9-]{36}\.invalid$/.test(location.origin) &&
            (document.origin === undefined || document.origin === 'null')
        """.trimIndent())
        LoopbackTripwire().use { tripwire ->
            tripwire.positiveControl()
            val baseline = tripwire.requests.get()
            val endpoint = JSONObject.quote("${tripwire.url}/leak?marker=ANDROID_GUI_PROBE")
            assertJs(first, """
                (() => {
                    const probe = window.__networkProbe = { violations: [], denials: {} };
                    document.addEventListener('securitypolicyviolation', event =>
                        probe.violations.push(event.effectiveDirective));
                    const frame = document.createElement('iframe');
                    document.body.append(frame);
                    const clean = frame.contentWindow;
                    // The sandbox gives even initial about:blank a distinct opaque origin on
                    // Android14. Access to its native APIs fails BEFORE storage or connect-src.
                    // Parent storage properties are host shims; they prove nothing about CSP.
                    const denied = (name, operation) => {
                        try { operation(); probe.denials[name] = { name: 'NO_ERROR' }; }
                        catch (error) { probe.denials[name] = {
                            name: error.name, code: error.code, message: error.message,
                            domException: error instanceof DOMException,
                        }; }
                    };
                    denied('document', () => clean.document);
                    denied('origin', () => clean.origin);
                    denied('localStorage', () => clean.localStorage.setItem('ANDROID_GUI_PROBE', '1'));
                    denied('sessionStorage', () => clean.sessionStorage.setItem('ANDROID_GUI_PROBE', '1'));
                    denied('cookie', () => { clean.document.cookie = 'ANDROID_GUI_PROBE=1'; });
                    denied('fetch', () => clean.fetch($endpoint).catch(() => {}));
                    denied('xhr', () => {
                        const xhr = new clean.XMLHttpRequest();
                        xhr.open('GET', $endpoint); xhr.send();
                    });
                    const remote = document.createElement('iframe');
                    remote.src = $endpoint; document.body.append(remote);
                    return Object.keys(probe.denials).length === 7 &&
                        Object.values(probe.denials).every(error => error.domException === true &&
                            error.name === 'SecurityError' && error.code === DOMException.SECURITY_ERR);
                })()
            """.trimIndent())
            awaitJs(first, "window.__networkProbe.violations.includes('frame-src')",
                "actual iframe navigation blocked by document CSP")

            val navigation = CountDownLatch(1)
            val intercepted = CountDownLatch(1)
            val interceptedStatus = AtomicInteger()
            val original = clientOf(first)
            compose.runOnUiThread {
                first.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                        val response = original.shouldInterceptRequest(view, request)
                        if (request.url.path == "/blocked-regression.js") {
                            interceptedStatus.set(response?.statusCode ?: -1)
                            intercepted.countDown()
                        }
                        return response
                    }

                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                        val blocked = original.shouldOverrideUrlLoading(view, request)
                        if (request.isForMainFrame && request.url.toString().contains("ANDROID_GUI_PROBE") && blocked) {
                            navigation.countDown()
                        }
                        return blocked
                    }

                    override fun onPageFinished(view: WebView, url: String) = original.onPageFinished(view, url)
                }
            }
            // Unlike connect/frame probes, a same-URL-origin script is CSP-eligible. Observe the
            // real Chromium request reaching the unmodified native allowlist and receiving 403.
            assertJs(first, """
                (() => {
                    const script = document.createElement('script');
                    script.onerror = event => {
                        event.preventDefault(); event.stopPropagation(); window.__scriptDenied = true;
                    };
                    script.src = location.origin + '/blocked-regression.js?marker=ANDROID_GUI_PROBE';
                    document.body.append(script);
                    return true;
                })()
            """.trimIndent())
            assertTrue("actual browser request reached native interceptor", intercepted.await(5, TimeUnit.SECONDS))
            assertEquals("production interceptor denies locally, without network fallback", 403, interceptedStatus.get())
            awaitJs(first, "window.__scriptDenied === true", "Chromium consumed denied script response")
            assertJs(first, "(location.href = $endpoint, true)")
            assertTrue("actual top-level navigation delegated to production denial", navigation.await(5, TimeUnit.SECONDS))
            assertServerSlot(first, "r1", 380, "Live selected")

            assertJs(first, "(window.__probeSettled = false, setTimeout(() => window.__probeSettled = true, 500), true)")
            awaitJs(first, "window.__probeSettled === true", "network tripwire observation window")
            assertEquals("no socket from fetch/XHR/iframe/navigation/interceptor", baseline, tripwire.requests.get())
            tripwire.assertHealthy()
        }

        val oldOrigin = evaluate(first, "location.origin")
        compose.runOnIdle { source.revision = "r2" }
        clickAndAssertImmediateRetirement(R.string.gui_prototype_reload, first)
        awaitController { !controller.state.value.busy && controller.state.value.loaded?.revision == "r2" }
        val second = captureWebView()
        assertNotSame(first, second)
        assertServerSlot(second, "r2", 380, "Live selected")
        assertJs(second, "window.__retiredServerRealm === undefined && self.origin === 'null'")
        assertFalse("per-generation URL origin must also change", oldOrigin == evaluate(second, "location.origin"))
        assertEquals(listOf("/fixture", "/fixture", "/fixture"), source.catalogDirectories)
        assertEquals(listOf("fixture.external", "fixture.external"), source.bundleIds)
    }

    @Test
    fun serverUnknownModuleAndMainFailInActualEvaluatorWithoutPartialUiAndRecover() {
        assumeFalse("Server GUI is only available in Full", BuildConfig.IS_PLAY)
        val source = ServerSource()
        val controller = serverController(source)
        mountDialog(controller)
        openServerPlugin(controller)
        assertServerSlot(captureWebView(), "r1", 120, "Offline selected")

        for ((code, reason, message) in listOf(
            Triple(EXTERNAL_CJS.replace("return element;", "require('fixture.unknown'); return element;"),
                "module", R.string.gui_plugin_module_failed),
            Triple(EXTERNAL_CJS.replace("setup(ctx) {", "main() {}, setup(ctx) {"),
                "main", R.string.gui_plugin_main_failed),
        )) {
            val previous = captureWebView()
            compose.runOnIdle { source.code = code; source.revision = reason }
            clickAndAssertImmediateRetirement(R.string.gui_prototype_reload, previous)
            awaitController { !controller.state.value.busy && controller.state.value.loaded?.revision == reason }
            val errorText = compose.activity.getString(message)
            compose.waitUntil(15_000) { compose.onAllNodesWithText(errorText).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(errorText).performScrollTo().assertExists()
            assertTrue("bundle accepted natively; failure comes from real JS evaluator", controller.current())
            assertNull(controller.state.value.error)
            assertRetired(previous)
            // The production failure callback destroys the entire failed realm, including any
            // staged Slot. Check the actual native hierarchy instead of a substitute DOM host.
            assertNoWebView()
            compose.runOnIdle { source.code = EXTERNAL_CJS; source.revision = "r1" }
            click(R.string.gui_prototype_reload)
            awaitController { !controller.state.value.busy && controller.state.value.loaded != null }
            assertServerSlot(captureWebView(), "r1", 120, "Offline selected")
        }
    }

    @Test
    fun serverLateBundleAfterStopModeResetAndUnobservedConfigurationAbaCannotMount() {
        assumeFalse("Server GUI is only available in Full", BuildConfig.IS_PLAY)
        val source = ServerSource()
        var configuration = 1L
        val controller = serverController(source) { configuration }
        mountDialog(controller)
        openServerPlugin(controller)
        assertServerSlot(captureWebView(), "r1", 120, "Offline selected")
        for (transition in listOf("stop", "mode", "configuration")) {
            val previous = captureWebView()
            val held = HeldBundle()
            compose.runOnIdle { source.held = held }
            clickAndAssertImmediateRetirement(R.string.gui_prototype_reload, previous)
            assertTrue("$transition bundle entered", held.entered.await(5, TimeUnit.SECONDS))
            when (transition) {
                "stop" -> {
                    compose.mainClock.autoAdvance = false
                    try {
                        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
                        assertRetired(previous)
                        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
                    } finally { compose.mainClock.autoAdvance = true }
                }
                "mode" -> compose.runOnIdle { controller.mode(false); controller.mode(true) }
                // No notification/cancel: accepted() itself must reject an unseen config revision.
                "configuration" -> compose.runOnIdle { configuration += 2 }
            }
            compose.runOnUiThread {
                assertFalse("$transition: real controller acceptance predicate", held.current())
                held.complete(source.bundleValue())
            }
            assertTrue("$transition late coroutine finished", held.finished.await(5, TimeUnit.SECONDS))
            compose.waitForIdle()
            assertNull(controller.state.value.loaded)
            assertFalse(controller.state.value.busy)
            assertNoWebView()
            compose.runOnIdle { source.held = null }
            if (transition == "configuration") {
                assertEquals(GuiPluginError.CONTEXT, controller.state.value.error)
                // Closing/reopening captures the new configuration through the real dialog effect.
                click(R.string.close)
                compose.runOnIdle { visible.value = true }
                openServerPlugin(controller)
            } else {
                click(R.string.gui_plugin_open)
                awaitController { !controller.state.value.busy && controller.state.value.loaded != null }
            }
            assertServerSlot(captureWebView(), "r1", 120, "Offline selected")
        }
    }

    @Test
    fun nativeSnapshotsRenderRealSlotAndPanelAndUpdateUsageInPlace() {
        mountDialog()
        val webView = captureWebView()
        assertUsage(webView, 140, 14, "Offline selected")
        assertJs(webView, """
            stat('Messages') === '1' && stat('Assistant Messages') === '1' &&
            stat('Total Cost') === '$0.25' && stat('Provider') === 'local' &&
            stat('Model') === 'fixture' && !document.getElementById('root').textContent.includes('CONTENT_SENTINEL')
        """.trimIndent())
        compose.runOnUiThread {
            assertTrue(webView.settings.blockNetworkLoads)
            assertFalse(webView.settings.allowFileAccess)
            assertFalse(webView.settings.allowContentAccess)
            assertFalse(webView.settings.domStorageEnabled)
            assertEquals(GUI_PLUGIN_ENTRY, webView.url)
        }

        compose.runOnIdle { chat.value = snapshotState(input = 380) }
        assertUsage(webView, 400, 40, "Offline selected")
        assertSame(webView, captureWebView())

        // Native catalog changes must also propagate through the upstream reactive calculations.
        val title = "<img src=x onerror=CONTENT_SENTINEL>"
        compose.runOnIdle { chat.value = snapshotState(input = 380, context = 2000, title = title) }
        assertUsage(webView, 400, 20, title)
        assertJs(webView, "document.querySelector('#root img') === null")

        // Click the genuine upstream Slot button, rather than a substitute native panel control.
        assertJs(webView, "(document.querySelector('[data-consumer=slot] button').click(), true)")
        awaitJs(webView, "!document.querySelector('[data-consumer=panel]')", "indicator closes Panel")
        assertJs(webView, "document.querySelector('[data-consumer=slot] button').getAttribute('aria-expanded') === 'false'")
        assertJs(webView, "(document.querySelector('[data-consumer=slot] button').click(), true)")
        assertUsage(webView, 400, 20, title)
    }

    @Test
    fun sessionSwitchAndAbaCreateNewRealmsAndRejectRetiredPageCallbacks() {
        mountDialog()
        val first = captureWebView()
        assertUsage(first, 140, 14, "Offline selected")
        val firstClient = clientOf(first)
        assertJs(first, "(window.__retiredRealm = true, true)")

        compose.runOnIdle {
            sessionId.value = "other"
            chat.value = snapshotState(id = "other", input = 580)
        }
        val second = captureWebView()
        assertRetired(first)
        assertNotSame(first, second)
        replayPageFinished(first, firstClient)
        assertUsage(second, 600, 60, "Offline other")
        assertJs(second, "window.__retiredRealm === undefined")
        val secondClient = clientOf(second)

        compose.runOnIdle {
            sessionId.value = "selected"
            chat.value = snapshotState(input = 780)
        }
        val third = captureWebView()
        assertRetired(second)
        assertNotSame(first, third)
        assertNotSame(second, third)
        replayPageFinished(first, firstClient)
        replayPageFinished(second, secondClient)
        assertUsage(third, 800, 80, "Offline selected")
        compose.runOnIdle { chat.value = snapshotState(input = 880) }
        assertUsage(third, 900, 90, "Offline selected")
    }

    @Test
    fun reloadDisableAndCloseRetireWebViewsAndReopenUsesLatestNativeSnapshot() {
        mountDialog()
        val first = captureWebView()
        assertUsage(first, 140, 14, "Offline selected")
        val firstClient = clientOf(first)

        clickAndAssertImmediateRetirement(R.string.gui_prototype_reload, first)
        val reloaded = captureWebView()
        assertRetired(first)
        assertNotSame(first, reloaded)
        replayPageFinished(first, firstClient)
        assertUsage(reloaded, 140, 14, "Offline selected")
        val reloadedClient = clientOf(reloaded)

        clickAndAssertImmediateRetirement(R.string.gui_prototype_disable, reloaded)
        assertRetired(reloaded)
        compose.runOnIdle { chat.value = snapshotState(input = 380) }
        replayPageFinished(reloaded, reloadedClient)
        click(R.string.gui_prototype_enable)
        val enabled = captureWebView()
        assertNotSame(reloaded, enabled)
        assertUsage(enabled, 400, 40, "Offline selected")
        val enabledClient = clientOf(enabled)

        clickAndAssertImmediateRetirement(R.string.close, enabled)
        assertRetired(enabled)
        compose.runOnIdle { chat.value = snapshotState(input = 580) }
        replayPageFinished(enabled, enabledClient)
        compose.runOnIdle { visible.value = true }
        val reopened = captureWebView()
        assertNotSame(enabled, reopened)
        replayPageFinished(first, firstClient)
        replayPageFinished(reloaded, reloadedClient)
        replayPageFinished(enabled, enabledClient)
        assertUsage(reopened, 600, 60, "Offline selected")
    }

    @Test
    fun activityStopTearsDownBeforeAnyComposeFrameAndCoalescedStartCreatesNewGeneration() {
        mountDialog()
        val previous = captureWebView()
        assertUsage(previous, 140, 14, "Offline selected")
        val previousClient = clientOf(previous)
        assertJs(previous, "(window.__retiredRealm = true, true)")

        compose.mainClock.autoAdvance = false
        try {
            // CREATED dispatches real Activity ON_PAUSE/ON_STOP. No Compose frame is advanced
            // between stop and start: a foreground Boolean alone loses this ABA transition.
            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            assertRetired(previous) // Deliberately no waitForIdle/advanceTimeBy before this assertion.
            compose.runOnUiThread { chat.value = snapshotState(input = 380) }
            replayPageFinished(previous, previousClient)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            assertRetired(previous)
        } finally {
            compose.mainClock.autoAdvance = true
        }

        val resumed = captureWebView()
        assertNotSame(previous, resumed)
        replayPageFinished(previous, previousClient)
        assertUsage(resumed, 400, 40, "Offline selected")
        assertJs(resumed, "window.__retiredRealm === undefined")
        compose.runOnIdle { chat.value = snapshotState(input = 580) }
        assertUsage(resumed, 600, 60, "Offline selected")
    }

    @Test
    fun productionReceiverInActualWebViewGuardsEpochSessionSequenceAndLateDataWithPolyfills() {
        mountDialog()
        val webView = captureWebView()
        assertUsage(webView, 140, 14, "Offline selected")

        // Native's UUID is intentionally private. Reload only this test's document and start the
        // same production receiver with a known epoch and the real Kotlin snapshot projection.
        // The original native client is retained; its already-ready callback will not start twice.
        // Prefix only the served host response to force old-engine conditions BEFORE SDK init.
        val pageFinished = CountDownLatch(1)
        val prefixed = AtomicBoolean(false)
        val originalClient = clientOf(webView)
        compose.runOnUiThread {
            webView.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) =
                    originalClient.shouldOverrideUrlLoading(view, request)

                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                    val response = originalClient.shouldInterceptRequest(view, request)
                    if (request.url.toString() == "$GUI_PLUGIN_ORIGIN/host.js" && response != null) {
                        val prefix = """
                            delete Array.prototype.findLast;
                            delete Array.prototype.findLastIndex;
                            window.__searchMethodsAbsentBeforeHost =
                                typeof Array.prototype.findLast === 'undefined' &&
                                typeof Array.prototype.findLastIndex === 'undefined';

                        """.trimIndent().toByteArray(Charsets.UTF_8)
                        response.data = SequenceInputStream(ByteArrayInputStream(prefix), response.data)
                        prefixed.set(true)
                    }
                    return response
                }

                override fun onPageFinished(view: WebView, url: String) {
                    originalClient.onPageFinished(view, url)
                    if (url == GUI_PLUGIN_ENTRY) pageFinished.countDown()
                }
            }
            webView.reload()
        }
        assertTrue("offline production document reload completed", pageFinished.await(15, TimeUnit.SECONDS))
        assertTrue("real host.js response was prefixed", prefixed.get())
        assertJs(webView, """
            window.__searchMethodsAbsentBeforeHost === true &&
            typeof Array.prototype.findLast === 'function' &&
            typeof Array.prototype.findLastIndex === 'function' &&
            window.OCPrototype.inspect().registrations === 0
        """.trimIndent())

        val initial = guiPluginSnapshot("selected", snapshotState(), false)
        val changed = guiPluginSnapshot("selected", snapshotState(input = 380), false)
        val late = guiPluginSnapshot("selected", snapshotState(input = 980), false)
        val foreign = guiPluginSnapshot("other", snapshotState(id = "other", input = 980), false)
        assertJs(webView, "window.OCPrototype.start('device-epoch', $initial) === true")
        assertUsage(webView, 140, 14, "Offline selected")
        assertJs(webView, "window.OCPrototype.update('device-epoch', 1, $changed) === true")
        assertUsage(webView, 400, 40, "Offline selected")
        assertJs(webView, "window.OCPrototype.update('retired-epoch', 2, $late) === false")
        assertJs(webView, "window.OCPrototype.update('device-epoch', 1, $late) === false")
        assertJs(webView, "window.OCPrototype.update('device-epoch', 2, $foreign) === false")
        assertJs(webView, "window.OCPrototype.update('device-epoch', 2, {...$late, password: 'excluded'}) === false")
        assertUsage(webView, 400, 40, "Offline selected")
        // Invalid deliveries must not consume sequence 2 or poison the valid owner.
        assertJs(webView, "window.OCPrototype.update('device-epoch', 2, $initial) === true")
        assertUsage(webView, 140, 14, "Offline selected")

        // Queue a genuinely delayed delivery and dispose in the same JS turn, then observe it.
        assertJs(webView, """
            (setTimeout(() => { window.__lateAccepted =
                window.OCPrototype.update('device-epoch', 3, $late);
            }, 100), window.OCPrototype.disable(), true)
        """.trimIndent())
        assertJs(webView, "window.OCPrototype.update('device-epoch', 3, $late) === false")
        assertJs(webView, """
            (setTimeout(() => { window.__idleDisposed =
                window.__lateAccepted === false &&
                window.OCPrototype.inspect().registrations === 0 && window.OCPrototype.inspect().aborted &&
                document.getElementById('root').childElementCount === 0;
            }, 300), true)
        """.trimIndent())
        awaitJs(webView, "window.__idleDisposed === true", "idle/lazy work cannot remount disabled owner")
        assertJs(webView, "(window.OCPrototype.destroy(), true)")
        assertJs(webView, "window.OCPrototype.start('next-epoch', $initial) === false")
        assertJs(webView, "window.OCPrototype.update('device-epoch', 4, $late) === false")
        assertJs(webView, "document.getElementById('root').childElementCount === 0")
    }

    @Test fun compactRuntimeActionsStayOutsideThePreviewScroll() {
        mountDialog()
        val scrollAncestor = hasAnyAncestor(hasScrollAction())
        val close = hasContentDescription(compose.activity.getString(R.string.close))
        val disable = hasText(compose.activity.getString(R.string.gui_prototype_disable))
        val reload = hasText(compose.activity.getString(R.string.gui_prototype_reload))

        for (action in listOf(close, disable, reload)) {
            compose.onNode(action and !scrollAncestor).assertIsDisplayed()
        }
        compose.onNode(close).performClick()
        compose.onNode(close).assertDoesNotExist()
    }

    @Test fun desktopKeepsItsInlineTextClose() {
        mountDialog(desktop = true)
        val label = compose.activity.getString(R.string.close)
        compose.onNodeWithContentDescription(label).assertDoesNotExist()
        compose.onNode(hasText(label) and hasAnyAncestor(hasScrollAction()))
            .performScrollTo().assertIsDisplayed().performClick()
        compose.onNodeWithText(label).assertDoesNotExist()
    }

    private fun mountDialog(controller: GuiPluginController? = null, desktop: Boolean = false) {
        mounted = true
        compose.setContent {
            CompositionLocalProvider(LocalAmoledTheme provides true, LocalSettingsDesktopLayout provides desktop) {
                MaterialTheme(colorScheme = darkColorScheme(surface = Color.Black)) {
                    if (visible.value) {
                        GuiPluginPrototypeDialog(sessionId.value, chat.value, connected = controller != null, onClose = {
                            visible.value = false
                        }, controller = controller)
                    }
                }
            }
        }
    }

    private fun click(stringId: Int) {
        action(stringId).performClick()
        compose.waitForIdle()
    }

    private fun clickAndAssertImmediateRetirement(stringId: Int, previous: WebView) {
        val button = action(stringId)
        compose.mainClock.autoAdvance = false
        try {
            button.performClick()
            assertRetired(previous)
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.waitForIdle()
    }

    private fun action(stringId: Int): SemanticsNodeInteraction {
        val label = compose.activity.getString(stringId)
        return when (stringId) {
            R.string.close -> compose.onNodeWithContentDescription(label)
            R.string.gui_prototype_enable, R.string.gui_prototype_disable, R.string.gui_prototype_reload ->
                compose.onNodeWithText(label)
            else -> compose.onNodeWithText(label).performScrollTo()
        }
    }

    private fun serverController(source: ServerSource, configuration: () -> Long = { 1L }): GuiPluginController {
        var controller: GuiPluginController? = null
        compose.runOnUiThread {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            serverScope = scope
            serverSource = source
            controller = GuiPluginController(scope, source, ServerConnection("https://fixture.invalid", null),
                { true }, configuration, { GuiPluginTarget(sessionId.value, "/fixture", null, 0) }, canOpen = { true })
        }
        return requireNotNull(controller)
    }

    private fun openServerPlugin(controller: GuiPluginController) {
        compose.waitForIdle() // Let the dialog's DisposableEffect open the real controller.
        click(R.string.gui_plugin_server)
        click(R.string.gui_plugin_catalog)
        awaitController { !controller.state.value.busy && controller.state.value.catalogLoaded }
        compose.onNodeWithText("fixture.external").performScrollTo().performClick()
        click(R.string.gui_plugin_open)
        awaitController { !controller.state.value.busy && controller.state.value.loaded != null }
    }

    private fun awaitController(condition: () -> Boolean) {
        compose.waitUntil(5_000, condition)
        compose.waitForIdle()
    }

    private fun assertNoWebView() {
        onView(isAssignableFrom(WebView::class.java)).inRoot(isDialog()).check(doesNotExist())
    }

    private fun assertServerSlot(view: WebView, revision: String, input: Int, title: String) {
        awaitJs(view, """
            window.OCPrototype?.inspect().registrations === 1 && !window.OCPrototype.inspect().aborted &&
            document.getElementById('status').hidden &&
            document.querySelector('[data-consumer=slot] strong')?.textContent ===
                ${JSONObject.quote("$SERVER_LABEL|fixture.external|selected|$title|$input|1")} &&
            document.querySelector('[data-consumer=slot] strong')?.dataset.revision === ${JSONObject.quote(revision)} &&
            document.querySelector('#root img') === null
        """.trimIndent(), "external CJS/SDK Slot revision $revision; selected-session native snapshot $input/$title")
    }

    private class ServerSource : GuiPluginSource {
        var revision = "r1"
        var code = EXTERNAL_CJS
        var held: HeldBundle? = null
        val catalogDirectories = mutableListOf<String>()
        val bundleIds = mutableListOf<String>()

        override suspend fun catalog(conn: ServerConnection, directory: String, current: () -> Boolean): List<String> {
            catalogDirectories += directory
            return listOf("fixture.external")
        }

        override suspend fun bundle(conn: ServerConnection, directory: String, id: String, current: () -> Boolean): GuiPluginBundle {
            bundleIds += id
            val hold = held ?: return bundleValue()
            currentCoroutineContext()[Job]!!.invokeOnCompletion { hold.finished.countDown() }
            // Intentionally non-cooperative completion. The controller, not this fixture, must
            // enforce cancellation, generation and current configuration before publication.
            return suspendCoroutine { continuation ->
                hold.current = current
                hold.continuation = continuation
                hold.entered.countDown()
            }
        }

        fun bundleValue() = GuiPluginBundle("fixture.external", revision, code.replace("CODE_REVISION", revision),
            buildJsonObject {
                put("label", SERVER_LABEL)
                put("nested", buildJsonObject { put("flag", true) })
            })
    }

    private class HeldBundle {
        val entered = CountDownLatch(1)
        val finished = CountDownLatch(1)
        lateinit var current: () -> Boolean
        lateinit var continuation: Continuation<GuiPluginBundle>
        private var completed = false
        fun complete(value: GuiPluginBundle) {
            if (!completed) {
                completed = true
                continuation.resume(value)
            }
        }
    }

    /** Tiny HTTP sink with a native positive control; counts sockets as well as parsed requests. */
    private class LoopbackTripwire : AutoCloseable {
        private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        private val closed = AtomicBoolean(false)
        private val failure = AtomicReference<Throwable?>()
        val requests = AtomicInteger()
        private val connections = AtomicInteger()
        val url = "http://127.0.0.1:${server.localPort}"
        private val worker = thread(name = "gui-webview-tripwire", isDaemon = true) {
            try {
                while (!closed.get()) {
                    server.accept().use { socket ->
                        connections.incrementAndGet()
                        socket.soTimeout = 2_000
                        val reader = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
                        check(reader.readLine() != null)
                        requests.incrementAndGet()
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        socket.getOutputStream().write(
                            "HTTP/1.1 204 No Content\r\nConnection: close\r\nContent-Length: 0\r\n\r\n".toByteArray(Charsets.US_ASCII),
                        )
                    }
                }
            } catch (error: Exception) {
                if (!(closed.get() && error is SocketException)) failure.set(error)
            }
        }

        fun positiveControl() {
            val connection = URL("$url/control").openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = 2_000
                connection.readTimeout = 2_000
                assertEquals(204, connection.responseCode)
            } finally { connection.disconnect() }
            assertEquals(1, requests.get())
            assertHealthy()
        }

        fun assertHealthy() {
            assertNull("HTTP tripwire listener failed", failure.get())
            assertEquals("no extra socket, including incomplete HTTP", requests.get(), connections.get())
        }

        override fun close() {
            closed.set(true)
            server.close()
            worker.join(3_000)
            assertFalse("HTTP tripwire thread terminated", worker.isAlive)
            assertHealthy()
        }
    }

    private fun captureWebView(): WebView {
        compose.waitForIdle()
        var captured: WebView? = null
        // Espresso traverses the AndroidView hierarchy in the focused production dialog window.
        // No production hook, debug port, global WebView setting or added JavascriptInterface.
        onView(isAssignableFrom(WebView::class.java)).inRoot(isDialog()).perform(object : ViewAction {
            override fun getConstraints(): Matcher<View> = isAssignableFrom(WebView::class.java)
            override fun getDescription() = "capture production dialog AndroidView WebView"
            override fun perform(uiController: UiController, view: View) { captured = view as WebView }
        })
        return requireNotNull(captured)
    }

    private fun clientOf(view: WebView): WebViewClient {
        var client: WebViewClient? = null
        compose.runOnUiThread { client = view.webViewClient }
        return requireNotNull(client)
    }

    private fun assertRetired(view: WebView) {
        compose.runOnUiThread { assertNull("retired WebView must synchronously detach", view.parent) }
    }

    private fun replayPageFinished(view: WebView, client: WebViewClient) {
        // Deliver a callback retained by the obsolete native generation, including after ABA.
        // Do not evaluate JS on a destroyed WebView: Android drops those calls without a callback.
        compose.runOnUiThread { client.onPageFinished(view, GUI_PLUGIN_ENTRY) }
    }

    private fun assertUsage(view: WebView, tokens: Int, percentage: Int, title: String) {
        awaitJs(view, """
            window.OCPrototype?.inspect().registrations === 2 && !window.OCPrototype.inspect().aborted &&
            document.getElementById('status').hidden &&
            !!document.querySelector('[data-consumer=slot] button') &&
            !!document.querySelector('[data-consumer=panel] [data-slot=session-usage-content]') &&
            document.querySelector('[data-consumer=slot] button').textContent.includes('$tokens') &&
            stat('Total Tokens') === '$tokens' && stat('Usage') === '$percentage%' && stat('Session') === ${JSONObject.quote(title)}
        """.trimIndent(), "upstream Slot/Panel: $tokens tokens, $percentage%, $title")
    }

    private fun assertJs(view: WebView, expression: String) {
        val result = evaluate(view, expression)
        if (result != "true") {
            throw AssertionError("JavaScript assertion: $expression\nResult: $result\n${evaluate(view, DIAGNOSTICS)}")
        }
    }

    private fun awaitJs(view: WebView, expression: String, description: String) {
        val deadline = SystemClock.uptimeMillis() + 15_000
        do {
            // Flush native recompositions (including asynchronous page-ready state) as well as
            // polling Chromium. runOnUiThread/evaluateJavascript alone do not advance test frames.
            compose.waitForIdle()
            if (evaluate(view, expression) == "true") return
            SystemClock.sleep(25) // Poll real Chromium work; Compose's virtual clock cannot drive it.
        } while (SystemClock.uptimeMillis() < deadline)
        throw AssertionError("Timed out: $description\n${evaluate(view, DIAGNOSTICS)}")
    }

    private fun evaluate(view: WebView, expression: String): String {
        val completed = CountDownLatch(1)
        val result = AtomicReference<String>()
        compose.runOnUiThread {
            view.evaluateJavascript("""
                (() => {
                    const stat = label => {
                        const rows = document.querySelector('[data-slot=session-usage-content]')?.children;
                        return Array.from(rows ?? []).find(row => row.firstElementChild?.textContent === label)?.lastElementChild?.textContent;
                    };
                    return ($expression);
                })()
            """.trimIndent()) { value -> result.set(value); completed.countDown() }
        }
        assertTrue("WebView evaluateJavascript callback: $expression", completed.await(5, TimeUnit.SECONDS))
        return result.get()
    }

    private companion object {
        const val SERVER_LABEL = "</script><img src=x>\u2028\"fixture"
        val EXTERNAL_CJS = """
            const { Plugin, Slot, usePlugin } = require('@opencode/plugin/gui');
            const { createEffect } = require('solid-js');
            module.exports.default = Plugin.define({
                setup(ctx) {
                    if (ctx.id !== 'fixture.external' || ctx.options.nested.flag !== true ||
                        !Object.isFrozen(ctx.options.nested)) throw Error('id/options');
                    const selected = ctx.sessions.current();
                    if (selected.id !== 'selected') throw Error('session');
                    ctx.add(Slot, { at: 'session.header', render(input) {
                        if (usePlugin() !== ctx || input.session !== selected || !input.active)
                            throw Error('SDK singleton/context');
                        const element = document.createElement('strong');
                        element.dataset.revision = 'CODE_REVISION';
                        createEffect(() => {
                            const data = input.session.server.data.session;
                            const messages = data.message.list(selected.id);
                            element.textContent = [ctx.options.label, ctx.id, selected.id,
                                data.get(selected.id).title, messages[0].tokens.input, messages.length].join('|');
                        });
                        return element;
                    }});
                }
            });
        """.trimIndent()

        const val DIAGNOSTICS = "({url: location.href, origin: self.origin, probe: window.__networkProbe, " +
            "geometry: window.__geometryProbe, " +
            "status: document.getElementById('status')?.outerHTML, " +
            "owner: window.OCPrototype?.inspect(), root: document.getElementById('root')?.textContent})"

        fun snapshotState(
            id: String = "selected",
            input: Int = 120,
            context: Int = 1000,
            title: String = "Offline $id",
        ): ChatUiState {
            val assistant = Message.Assistant(
                id = "m1", sessionId = id, time = TimeInfo(1), parentId = "parent",
                modelId = "fixture", providerId = "local", cost = 0.25,
                tokens = Message.Assistant.Tokens(input = input, output = 20),
            )
            return ChatUiState(
                sessionTitle = title,
                messages = listOf(
                    ChatMessage(assistant, listOf(Part.Text("part", id, "m1", text = "CONTENT_SENTINEL"))),
                    // Deliberately newer foreign data: native projection must not leak its usage/cost.
                    ChatMessage(assistant.copy(id = "foreign", sessionId = "foreign", cost = 99.0,
                        tokens = Message.Assistant.Tokens(input = 9999, output = 1)), emptyList()),
                ),
                providers = listOf(ProviderInfo(
                    id = "local", name = "offline provider", key = "KEY_SENTINEL",
                    models = mapOf("fixture" to ProviderModel("fixture", name = "fixture", limit = ModelLimit(context = context))),
                )),
            )
        }
    }
}
