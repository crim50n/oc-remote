package dev.minios.ocremote.scrollbenchmark

import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.benchmark.macro.BaselineProfileMode
import androidx.benchmark.macro.CompilationMode
import androidx.benchmark.macro.FrameTimingMetric
import androidx.benchmark.macro.MacrobenchmarkScope
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Configurator
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Black-box production rendering, real REST/SSE and no target-side fixture hooks.
 * The ONLY permitted data clear is an explicitly opted-in, separate benchmark ID.
 * Setup and initial-content verification are deliberately outside the measured region.
 */
@RunWith(AndroidJUnit4::class)
@LargeTest
class ScrollBenchmark {
    @get:Rule
    val benchmark = MacrobenchmarkRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val arguments = InstrumentationRegistry.getArguments()
    private val device = UiDevice.getInstance(instrumentation)
    private val target = requireNotNull(arguments.getString("scrollTargetPackage")) {
        "An explicit isolated scrollTargetPackage is required"
    }
    private val iterations = (arguments.getString("scrollIterations") ?: "10").toInt().also {
        require(it in 3..30) { "scrollIterations must be 3..30" }
    }
    private val originalIdleTimeout = Configurator.getInstance().waitForIdleTimeout

    @Before
    fun verifyIsolation() {
        require(target in setOf("dev.minios.ocremote.benchmark", "dev.minios.ocremote.play.benchmark")) {
            "Refusing a non-benchmark package"
        }
        require(arguments.getString("scrollAllowSyntheticDataClear") == "true") {
            "Explicit scrollAllowSyntheticDataClear=true is required; only the isolated benchmark ID is cleared"
        }
        check(instrumentation.context.packageName != target) { "The test APK must be self-instrumenting" }
        val application = instrumentation.context.packageManager.getApplicationInfo(target, 0)
        check(application.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) { "Target must be non-debuggable" }
        if (target == "dev.minios.ocremote.benchmark") {
            check(device.executeShellCommand("pm path com.termux").trim().isEmpty()) {
                "Full Home can auto-discover/connect to Termux. Use Play or a clean device/profile without Termux"
            }
        }
        check(device.displayWidth < device.displayHeight) { "This bounded baseline requires portrait phone layout" }
        check(control("status").getString("fixture") == FIXTURE_ID) { "Missing synthetic loopback peer" }
        // Continuous SSE updates need not ever reach accessibility's global idle heuristic.
        // This is UIAutomator configuration, not an application animation/performance change.
        Configurator.getInstance().waitForIdleTimeout = 0
    }

    @After
    fun restoreAutomation() {
        Configurator.getInstance().waitForIdleTimeout = originalIdleTimeout
    }

    @Test fun sessions_short_idle() = run("sessions_short", chat = false)
    @Test fun sessions_long_idle() = run("sessions_long", chat = false)
    @Test fun chat_short_text_idle() = run("chat_short_text", chat = true)
    @Test fun chat_long_text_idle() = run("chat_long_text", chat = true)
    @Test fun chat_short_mixed_idle() = run("chat_short_mixed", chat = true)
    @Test fun chat_long_mixed_idle() = run("chat_long_mixed", chat = true)
    @Test fun chat_long_mixed_streaming_scroll() = run("chat_long_mixed", chat = true, streaming = true)
    @Test fun chat_long_mixed_streaming_follow() =
        run("chat_long_mixed", chat = true, streaming = true, follow = true)

    private fun run(scenario: String, chat: Boolean, streaming: Boolean = false, follow: Boolean = false) {
        var setupCount = 0
        var before = JSONObject()
        var activeList: UiObject2? = null
        val observations = mutableListOf<JSONObject>()
        var completed = false
        try {
            // Clear ONCE before Macrobenchmark establishes ART compilation state.
            // Clearing data in setupBlock could invalidate the warmed compilation/profile state.
            device.executeShellCommand("am force-stop $target")
            check(device.executeShellCommand("pm clear $target").trim() == "Success") {
                "Failed to clear the isolated synthetic target"
            }
            benchmark.measureRepeated(
                packageName = target,
                metrics = listOf(FrameTimingMetric()),
                compilationMode = CompilationMode.Partial(
                    baselineProfileMode = BaselineProfileMode.Disable,
                    warmupIterations = 3,
                ),
                iterations = iterations,
                setupBlock = {
                    setupCount++
                    killProcess()
                    control("reset?scenario=$scenario", post = true)
                    if (Build.VERSION.SDK_INT >= 33) {
                        device.executeShellCommand("pm grant $target android.permission.POST_NOTIFICATIONS")
                    }
                    device.pressHome()
                    startActivityAndWait()
                    if (chat) configureHistoryCount()
                    addAndConnectFixture()
                    waitFor(By.textContains("Bench session 0000"))
                    awaitStatus { it.getInt("sessionsDelivered") == it.getInt("sessions") }
                    if (chat) {
                        waitFor(By.textContains("Bench session 0000")).click()
                        waitFor(By.textContains(TAIL))
                        awaitStatus { it.getInt("historyDelivered") == it.getInt("messages") }
                    }
                    activeList = waitFor(By.pkg(target).scrollable(true))
                    preflightMovement(checkNotNull(activeList), chat)
                    // Bound settling after production navigation/history/cache work, not a timed startup test.
                    SystemClock.sleep(1000)
                    before = control("status")
                    check(before.getInt("subscribers") == 1) { "Expected exactly one production SSE connection" }
                    check(before.getJSONObject("unknown").length() == 0) { "Unexpected fixture requests: $before" }
                },
            ) {
                val list = checkNotNull(activeList)
                if (streaming) {
                    control("start", post = true)
                    // Visible marker proves SSE -> reducer -> actual chat rendering, not just socket writes.
                    waitFor(By.textContains("stream-000"))
                }
                if (follow) {
                    SystemClock.sleep(8000) // Production bottom-follow during the fixed-rate replay.
                } else {
                    scrollRoundTrip(list, chat, if (scenario.contains("short")) 2 else 4)
                }
                // Keep the final gesture's animation/tail frames inside the trace.
                SystemClock.sleep(500)
                val after = control("status")
                observations += JSONObject().apply {
                    put("setupOrdinalIncludingCompilationWarmups", setupCount)
                    put("before", before)
                    put("after", after)
                }
                check(after.getJSONObject("unknown").length() == 0) { "Unexpected fixture requests: $after" }
                if (streaming) {
                    check(after.getBoolean("streaming") && after.getInt("deltaCount") > 0) {
                        "Replay did not remain active for the entire measured workload; reject this run"
                    }
                }
                check(after.getJSONObject("requests").optInt("/api/session") ==
                    before.getJSONObject("requests").optInt("/api/session")) {
                    "Unexpected session reload during scrolling; reject a pull-to-refresh workload"
                }
            }
            completed = true
        } finally {
            try {
                val after = control("stop", post = true)
                saveEvidence(scenario, streaming, follow, setupCount, observations, after, completed)
            } finally {
                device.executeShellCommand("am force-stop $target")
            }
        }
    }

    private fun MacrobenchmarkScope.configureHistoryCount() {
        waitFor(By.desc("Settings")).click()
        scrollToText("Messages to load initially")
        waitFor(By.text("Messages to load initially")).click()
        waitFor(By.text("200")).click()
        device.pressBack()
        waitFor(By.desc("Add Server"))
    }

    private fun addAndConnectFixture() {
        waitFor(By.desc("Add Server"))
        if (!device.hasObject(By.textContains("127.0.0.1:18765"))) {
            waitFor(By.desc("Add Server")).click()
            // The URL starts as "http://"; leave name blank (derived from URL).
            waitFor(By.clazz("android.widget.EditText").textContains("http://")).text = FIXTURE_URL
            device.pressBack() // Close IME, not the dialog.
            waitFor(By.text("Save")).click()
        }
        scrollToText("Connect")
        waitFor(By.text("Connect")).click()
        awaitStatus { it.getInt("subscribers") == 1 }
        scrollToText("Sessions")
        waitFor(By.text("Sessions")).click()
    }

    private fun scrollToText(text: String) {
        repeat(20) {
            if (device.hasObject(By.text(text))) return
            waitFor(By.pkg(target).scrollable(true)).scroll(Direction.DOWN, 0.65f, 1500)
        }
        error("Public UI entry not found: $text (English locale and phone layout required)")
    }

    private fun preflightMovement(list: UiObject2, chat: Boolean) {
        val marker = if (chat) "Turn " else "Bench session "
        fun visibleText(): Set<String> = device.findObjects(By.pkg(target).textContains(marker))
            .map { it.text }.toSet()
        val initial = visibleText()
        check(initial.isNotEmpty()) { "No production content is exposed to UIAutomator" }
        list.scroll(if (chat) Direction.UP else Direction.DOWN, 0.65f, 1500)
        check(visibleText() != initial) { "Preflight did not move the production list" }
        // Move fully back to the original edge; no approximate pixel-based reset.
        var atEdge = false
        repeat(8) {
            if (!atEdge) atEdge = !list.scroll(if (chat) Direction.DOWN else Direction.UP, 1f, 1500)
        }
        check(atEdge) { "Could not restore starting list edge" }
        waitFor(if (chat) By.textContains(TAIL) else By.textContains("Bench session 0000"))
    }

    private fun scrollRoundTrip(list: UiObject2, chat: Boolean, count: Int) {
        val outbound = if (chat) Direction.UP else Direction.DOWN
        val inbound = if (chat) Direction.DOWN else Direction.UP
        var canContinue = true
        repeat(count) {
            if (canContinue) canContinue = list.scroll(outbound, 0.6f, 1500)
        }
        canContinue = true
        repeat(count) {
            if (canContinue) canContinue = list.scroll(inbound, 0.6f, 1500)
        }
    }

    private fun waitFor(selector: BySelector): UiObject2 =
        checkNotNull(device.wait(Until.findObject(selector), TIMEOUT_MS)) {
            "Missing public UI node $selector; do not record this run as a baseline"
        }

    private fun awaitStatus(predicate: (JSONObject) -> Boolean) {
        val end = SystemClock.elapsedRealtime() + TIMEOUT_MS
        while (SystemClock.elapsedRealtime() < end) {
            if (predicate(control("status"))) return
            SystemClock.sleep(100)
        }
        error("Fixture readiness timed out: ${control("status")}")
    }

    private fun control(path: String, post: Boolean = false): JSONObject {
        val connection = URL("$FIXTURE_URL/__benchmark/$path").openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 3000
            connection.readTimeout = 3000
            connection.requestMethod = if (post) "POST" else "GET"
            check(connection.responseCode == 200) { "Synthetic fixture control failed: $path" }
            val value = connection.inputStream.bufferedReader().use { JSONObject(it.readText()) }
            check(value.getString("fixture") == FIXTURE_ID) { "Refusing an unrecognized fixture" }
            return value
        } finally {
            connection.disconnect()
        }
    }

    private fun saveEvidence(
        scenario: String,
        streaming: Boolean,
        follow: Boolean,
        setupCount: Int,
        observations: List<JSONObject>,
        after: JSONObject,
        completed: Boolean,
    ) {
        val directory = File(checkNotNull(instrumentation.context.getExternalFilesDir(null)), "scroll-evidence")
        check(directory.mkdirs() || directory.isDirectory)
        val file = File(directory, "$scenario-$streaming-$follow-${SystemClock.elapsedRealtimeNanos()}.json")
        file.writeText(JSONObject().apply {
            put("target", target)
            put("scenario", scenario)
            put("streaming", streaming)
            put("follow", follow)
            put("measureRepeatedCompleted", completed)
            put("setupCountIncludingCompilationWarmups", setupCount)
            put("iterations", iterations)
            put("historyPreference", if (scenario.startsWith("chat")) 200 else 50)
            put("compilation", "Partial: baseline disabled, three warmup iterations")
            put("device", Build.FINGERPRINT)
            put("displayWidthPx", device.displayWidth)
            put("displayHeightPx", device.displayHeight)
            put("iterationsIncludingCompilationWarmups", org.json.JSONArray(observations))
            put("afterStop", after)
        }.toString(2))
        instrumentation.sendStatus(2, Bundle().apply { putString("scrollEvidence", file.absolutePath) })
    }

    private companion object {
        const val FIXTURE_ID = "oc-remote-scroll-fixture-v1"
        const val FIXTURE_URL = "http://127.0.0.1:18765"
        const val TAIL = "Benchmark tail ready"
        const val TIMEOUT_MS = 20_000L
    }
}
