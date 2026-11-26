package dev.minios.ocremote

import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.data.repository.*
import dev.minios.ocremote.di.NetworkModule
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement
import java.io.File
import java.util.UUID

/** Real UI and Termux. Run only with explicit localRuntimeLifecycle=true after the user authorizes a cycle. */
class LocalRuntimePhysicalLifecycleTest {
    private val compose = createAndroidComposeRule<MainActivity>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private var boundServiceConnection: android.content.ServiceConnection? = null
    private val authorized = object : TestRule {
        override fun apply(base: Statement, description: Description) = object : Statement() {
            override fun evaluate() {
                assumeTrue(InstrumentationRegistry.getArguments().getString("localRuntimeLifecycle") == "true")
                assumeTrue(!android.os.Build.FINGERPRINT.contains("generic") && !android.os.Build.MODEL.contains("sdk"))
                val keyguard = instrumentation.targetContext.getSystemService(android.content.Context.KEYGUARD_SERVICE) as android.app.KeyguardManager
                assumeTrue("Unlock the phone before the authorized local lifecycle check", !keyguard.isKeyguardLocked)
                step("activity") { base.evaluate() }
            }
        }
    }
    @get:Rule val rules: RuleChain = RuleChain.outerRule(authorized).around(compose)

    @Test fun existingLegacyServerStopsAndStartsFromItsActualHomeButtons() {
        val context = instrumentation.targetContext
        instrumentation.runOnMainSync {
            compose.activity.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        val json = NetworkModule.provideJson()
        val manager = LocalServerManager(context, json)
        val settings = SettingsRepository(NetworkModule.provideDataStore(context), json, context)
        val installation = runBlocking { manager.inspectInstallation().getOrThrow() }
        assertNotNull(installation.version)
        assertFalse("This check must use the unchanged legacy environment", installation.controllerReady)
        val configuration = runBlocking { LocalRuntimeLaunchConfiguration(
            channel = checkNotNull(installation.channel),
            proxyEnabled = settings.localProxyEnabled.first(),
            proxyUrl = settings.localProxyUrl.first(),
            noProxy = settings.localProxyNoProxy.first(),
            allowLan = settings.localServerAllowLan.first(),
            username = settings.localServerUsername.first(),
            password = settings.localServerPassword.first(),
            background = settings.localServerRunInBackground.first(),
            timeoutSec = settings.localServerStartupTimeoutSec.first(),
        ) }
        val before = runBlocking { legacyFilesFingerprint() }
        val initialProcess = runBlocking { manager.legacyProcessState().getOrThrow() }
        assertTrue(initialProcess in listOf("running", "stopped"))
        var cycleBegun = false
        try {
            val service = bindConnectionService()
            var localServer: dev.minios.ocremote.domain.model.ServerConfig? = null
            // Scroll semantics animate; keep the physical UI clock advancing during interaction.
            compose.mainClock.autoAdvance = true
            if (initialProcess == "stopped") step("start-initially-stopped-server") {
                awaitText(R.string.home_local_start)
                capture("phone-local-server-initial-stopped.png")
                cycleBegun = true
                compose.onNodeWithText(label(R.string.home_local_start)).assertIsEnabled().performClick()
                awaitText(R.string.home_local_stop, 130_000)
            }
            step("existing-process-and-home") {
                awaitText(R.string.home_local_stop)
                assertEquals("running", runBlocking { manager.legacyProcessState().getOrThrow() })
                val health = runBlocking { manager.healthObservation(configuration.username, configuration.password) }
                assertTrue(health.healthy)
                assertEquals(installation.version, health.version)
                localServer = runBlocking { service.serverRepository.servers.first { servers ->
                    servers.any { normalizeServerUrl(it.url) == normalizeServerUrl(LocalServerManager.LOCAL_SERVER_URL) }
                }.first { normalizeServerUrl(it.url) == normalizeServerUrl(LocalServerManager.LOCAL_SERVER_URL) } }
                dev.minios.ocremote.service.AndroidServerConnectionCommands(context).connect(checkNotNull(localServer).id)
                compose.waitUntil(45_000) { localServer!!.id in service.connectedServerIds.value }
                capture("phone-local-server-before.png")
            }
            step("stop-button-and-process-exit") {
                cycleBegun = true
                val stoppedAt = System.currentTimeMillis()
                compose.onNodeWithText(label(R.string.home_local_stop)).assertIsEnabled().performClick()
                awaitText(R.string.home_local_start)
                assertEquals("stopped", runBlocking { manager.legacyProcessState().getOrThrow() })
                runBlocking { kotlinx.coroutines.delay(1_000) }
                val database = DiagnosticLogDatabase(context, json)
                val errors = try { database.latest(1000).count { entry ->
                    entry.timestamp >= stoppedAt && entry.level in listOf("ERROR", "FATAL") &&
                        entry.category == "OpenCodeService" &&
                        entry.message.startsWith("[${checkNotNull(localServer).displayName}]") &&
                        ("SSE" in entry.message || "Authentication" in entry.message)
                } } finally { database.close() }
                instrumentation.sendStatus(0, Bundle().apply {
                    putString("stream", "PHYSICAL expected Stop: active SSE confirmed before Stop; unexpected SSE errors=$errors\n")
                })
                assertEquals("An explicit Stop must close SSE before terminating the server", 0, errors)
                capture("phone-local-server-stopped.png")
            }
            step("five-home-returns-after-manual-stop") {
                repeat(5) {
                    compose.onAllNodesWithContentDescription(label(R.string.settings_title)).onFirst().performClick()
                    settle()
                    compose.onAllNodesWithContentDescription(label(R.string.back)).onFirst().performClick()
                    awaitText(R.string.home_local_start)
                    compose.onNodeWithText(label(R.string.home_local_stop)).assertDoesNotExist()
                }
                assertEquals("stopped", runBlocking { manager.legacyProcessState().getOrThrow() })
            }
            step("launch-options-one-tap") {
                compose.onNodeWithContentDescription(label(R.string.home_local_launch_options)).performClick()
                settle()
                compose.onNodeWithText(label(R.string.home_local_server_username_label)).assertIsDisplayed()
                capture("phone-local-server-launch-options.png")
                compose.onNodeWithText(label(R.string.home_local_startup_timeout_label)).performScrollTo()
                capture("phone-local-server-launch-options-more.png")
                compose.onNodeWithText(label(R.string.cancel)).performClick()
            }
            step("start-button-and-real-readiness") {
                compose.onNodeWithText(label(R.string.home_local_start)).assertIsEnabled().performClick()
                awaitText(R.string.home_local_stop, 130_000)
                val health = runBlocking { manager.healthObservation(configuration.username, configuration.password) }
                assertTrue(health.healthy)
                assertEquals(installation.version, health.version)
                assertEquals("running", runBlocking { manager.legacyProcessState().getOrThrow() })
                capture("phone-local-server-running.png")
            }
            step("compact-advanced-actions") {
                compose.onAllNodesWithContentDescription(label(R.string.more_options)).onFirst().performClick()
                settle()
                capture("phone-local-server-menu.png")
                compose.onNodeWithText(label(R.string.local_runtime_more_actions)).performClick()
                settle()
                compose.onNodeWithText(label(R.string.local_runtime_copy_check)).assertDoesNotExist()
                capture("phone-local-server-more-actions.png")
                compose.onNodeWithText(label(R.string.local_runtime_technical_details)).performClick()
                settle()
                compose.onNodeWithText(label(R.string.local_runtime_info_termux)).assertIsDisplayed()
                compose.onNodeWithText(label(R.string.local_runtime_info_storage)).assertIsDisplayed()
                compose.onNodeWithText(label(R.string.local_runtime_info_checked)).assertIsDisplayed()
                compose.onNodeWithText(label(R.string.local_runtime_copy_check)).assertDoesNotExist()
                capture("phone-local-server-information.png")
                compose.onNodeWithContentDescription(label(R.string.close)).performClick()
            }
            step("one-way-upgrade-confirmation") {
                compose.onAllNodesWithContentDescription(label(R.string.more_options)).onFirst().performClick()
                settle()
                compose.onNodeWithText(label(R.string.local_runtime_switch)).performClick()
                settle()
                compose.onNodeWithText(label(R.string.local_runtime_upgrade_one_way)).assertIsDisplayed()
                compose.onNodeWithText(label(R.string.local_runtime_upgrade_warning)).assertIsDisplayed()
                compose.onNodeWithText(label(R.string.local_runtime_optional_launch_scripts)).assertDoesNotExist()
                capture("phone-local-server-v2-upgrade-confirm.png")
                compose.onNodeWithText(label(R.string.cancel)).performClick()
            }
            step("server-settings-menu-matches-window") {
                compose.onAllNodesWithContentDescription(label(R.string.more_options)).onFirst().performClick()
                settle()
                compose.onNodeWithText(label(R.string.server_settings_title)).performClick()
                awaitText(R.string.server_settings_title)
                compose.onAllNodesWithContentDescription(label(R.string.back)).onFirst().performClick()
                awaitText(R.string.home_local_stop)
            }
            if (initialProcess == "stopped") step("restore-initial-stopped-state") {
                compose.onNodeWithText(label(R.string.home_local_stop)).assertIsEnabled().performClick()
                awaitText(R.string.home_local_start)
                assertEquals("stopped", runBlocking { manager.legacyProcessState().getOrThrow() })
                capture("phone-local-server-final-stopped.png")
            }
            step("legacy-files-and-version-preserved") {
                assertEquals(before, runBlocking { legacyFilesFingerprint() })
                val after = runBlocking { manager.inspectInstallation().getOrThrow() }
                assertEquals(installation.version, after.version)
                assertFalse(after.controllerReady)
            }
            instrumentation.sendStatus(0, Bundle().apply {
                putString("stream", "PHYSICAL TERMUX: initial=$initialProcess; Home Stop confirmed process exit; five Home returns retained Stop; launch options opened in one tap; Home Start confirmed health/version/process; information and one-way confirmation inspected; settings menu matches window; initial process state restored; legacy script and env hashes unchanged; controller absent.\n")
            })
        } finally {
            try {
                // Restore the observed initial state if an assertion interrupted the authorized cycle.
                if (cycleBegun) {
                    val current = runBlocking { manager.legacyProcessState().getOrThrow() }
                    val restored = when {
                        initialProcess == "running" && current == "stopped" -> runBlocking {
                            manager.startExistingRuntime(context, configuration, checkNotNull(installation.version)) { true }
                        }
                        initialProcess == "stopped" && current == "running" -> runBlocking {
                            manager.stopLegacyServer(configuration) { true }
                        }
                        current == initialProcess -> Result.success(Unit)
                        else -> Result.failure(IllegalStateException("Unconfirmed process state"))
                    }
                    if (restored.isFailure) throw AssertionError("Physical check could not restore the initial local server state")
                }
            } finally {
                boundServiceConnection?.let { context.unbindService(it) }
            }
        }
    }

    private fun bindConnectionService(): dev.minios.ocremote.service.OpenCodeConnectionService = runBlocking {
        val result = CompletableDeferred<dev.minios.ocremote.service.OpenCodeConnectionService>()
        val connection = object : android.content.ServiceConnection {
            override fun onServiceConnected(name: android.content.ComponentName?, binder: android.os.IBinder?) {
                result.complete((binder as dev.minios.ocremote.service.OpenCodeConnectionService.LocalBinder).getService())
            }
            override fun onServiceDisconnected(name: android.content.ComponentName?) = Unit
        }
        check(instrumentation.targetContext.bindService(
            Intent(instrumentation.targetContext, dev.minios.ocremote.service.OpenCodeConnectionService::class.java),
            connection, android.content.Context.BIND_AUTO_CREATE))
        boundServiceConnection = connection
        withTimeout(10_000) { result.await() }
    }

    private fun label(id: Int) = instrumentation.targetContext.getString(id)
    private fun settle() { compose.mainClock.advanceTimeBy(1_000); compose.waitForIdle() }
    private fun awaitText(id: Int, timeoutMs: Long = 45_000) {
        compose.waitUntil(timeoutMs) {
            compose.mainClock.advanceTimeBy(200)
            compose.onAllNodesWithText(label(id)).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
        settle()
    }
    private fun capture(name: String) {
        settle()
        instrumentation.waitForIdleSync()
        android.os.SystemClock.sleep(200)
        instrumentation.uiAutomation.takeScreenshot().let { bitmap ->
            File(instrumentation.targetContext.cacheDir, name).outputStream().use {
                bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
            bitmap.recycle()
        }
    }
    private fun step(name: String, block: () -> Unit) {
        try { block() } catch (e: PhysicalFailure) { throw e }
        catch (_: AssertionError) { throw PhysicalFailure(name) }
        catch (_: Exception) { throw PhysicalFailure(name) }
    }
    private class PhysicalFailure(stage: String) : AssertionError("Physical local server check failed at: $stage")

}

/** Hash only the known launch scripts/env. Do not copy credentials, project files or their contents. */
internal suspend fun legacyFilesFingerprint(): String {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val token = UUID.randomUUID().toString()
    val waiter = CompletableDeferred<String?>()
    val callback = PendingIntent.getBroadcast(context, 0,
        Intent(context, TermuxCommandReceiver::class.java).setData(Uri.parse("ocremote-termux://result/$token")),
        PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_MUTABLE)
    TermuxCommandReceiver.pending[token] = waiter
    try {
        val command = """
            for name in setup.sh start.sh stop.sh status.sh env runtime.sh runtime-start.sh runtime-stop.sh; do
                file="${'$'}HOME/opencode-local/${'$'}name"
                if [[ -f "${'$'}file" ]]; then sha256sum "${'$'}file" || exit 1; else printf 'absent %s\n' "${'$'}name"; fi
            done
        """.trimIndent()
        context.startForegroundService(Intent("com.termux.RUN_COMMAND")
            .setClassName("com.termux", "com.termux.app.RunCommandService")
            .putExtra("com.termux.RUN_COMMAND_PATH", LocalRuntimeCommands.BASH)
            .putExtra("com.termux.RUN_COMMAND_ARGUMENTS", arrayOf("--noprofile", "--norc", "-c", command))
            .putExtra("com.termux.RUN_COMMAND_WORKDIR", LocalRuntimeCommands.HOME)
            .putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
            .putExtra("com.termux.RUN_COMMAND_PENDING_INTENT", callback))
        val fingerprint = withTimeout(35_000) { waiter.await() }
        check(!fingerprint.isNullOrBlank())
        return fingerprint
    } finally { TermuxCommandReceiver.pending.remove(token); callback.cancel() }
}
