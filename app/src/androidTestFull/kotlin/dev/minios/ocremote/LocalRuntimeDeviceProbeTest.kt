package dev.minios.ocremote

import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.data.repository.LocalRuntimeCommands
import dev.minios.ocremote.data.repository.LocalServerManager
import dev.minios.ocremote.data.repository.LocalRuntimeLaunchConfiguration
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.di.NetworkModule
import kotlinx.coroutines.flow.first
import dev.minios.ocremote.data.repository.TermuxCommandReceiver
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.UUID

/** Real Termux probes. Read-only by default; lifecycle requires its own explicit opt-in and action. */
class LocalRuntimeDeviceProbeTest {
    @Test fun inspectExistingRuntimeThroughRealTermuxCallback(): Unit = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("localRuntimeReadOnly") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val token = UUID.randomUUID().toString()
        val waiter = CompletableDeferred<String?>()
        val callback = PendingIntent.getBroadcast(context, 0,
            Intent(context, TermuxCommandReceiver::class.java).setData(Uri.parse("ocremote-termux://result/$token")),
            PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_MUTABLE)
        TermuxCommandReceiver.pending[token] = waiter
        try {
            val intent = Intent("com.termux.RUN_COMMAND").setClassName("com.termux", "com.termux.app.RunCommandService")
                .putExtra("com.termux.RUN_COMMAND_PATH", LocalRuntimeCommands.BASH)
                .putExtra("com.termux.RUN_COMMAND_ARGUMENTS", arrayOf("--noprofile", "--norc", "-c",
                    """
                    printf 'CALLBACK_OK HOME=%s PREFIX=%s TERMUX=%s\n' "${'$'}{HOME+set}" "${'$'}{PREFIX+set}" "${'$'}{TERMUX_VERSION+set}"
                    for entry in /proc/[0-9]*; do
                        [[ "${'$'}(stat -c %u "${'$'}entry" 2>/dev/null)" == "${'$'}UID" ]] || continue
                        args=(); mapfile -d '' -t args 2>/dev/null < "${'$'}entry/cmdline" || continue
                        [[ "${'$'}{args[0]:-}" == *opencode && "${'$'}{args[1]:-}" == serve ]] || continue
                        exe=${'$'}(readlink "${'$'}entry/exe" 2>/dev/null) || exe=unreadable
                        case "${'$'}exe" in */libexec/proot/loader*) kind=proot-loader;; */rootfs/*|*/installed-rootfs/*) kind=guest-executable;; *) kind=other;; esac
                        mapped=no
                        while read -r address permissions offset device inode path; do
                            [[ "${'$'}permissions" == *x* && "${'$'}path" == *opencode-debian/* && "${'$'}path" == */opencode ]] && mapped=yes
                        done 2>/dev/null < "${'$'}entry/maps"
                        printf 'SERVE_PROCESS exeKind=%s guestExecutableMapped=%s\n' "${'$'}kind" "${'$'}mapped"
                    done
                    """.trimIndent()))
                .putExtra("com.termux.RUN_COMMAND_WORKDIR", LocalRuntimeCommands.HOME)
                .putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
                .putExtra("com.termux.RUN_COMMAND_PENDING_INTENT", callback)
            context.startForegroundService(intent)
            val output = withTimeout(35_000) { waiter.await() }
            InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply {
                putString("stream", "Termux callback probe: $output")
            })
            assertTrue("Real Termux callback must be delivered", output?.startsWith("CALLBACK_OK") == true)
        } finally {
            TermuxCommandReceiver.pending.remove(token)
            callback.cancel()
        }
        val manager = LocalServerManager(context, Json { ignoreUnknownKeys = true })
        assertTrue(manager.isTermuxInstalled())
        val result = manager.installationObservation("explicit-device-probe", force = true).map { it.installation }
        val summary = "Runtime discovery: " + (result.getOrNull()?.let {
            "presence=${it.presence}; version=${it.version}; source=${it.source}; controller=${it.controllerReady}"
        } ?: "failure=${result.exceptionOrNull()?.javaClass?.simpleName}")
        InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply { putString("stream", summary) })
        assertTrue("Real legacy discovery should succeed: ${result.exceptionOrNull()?.javaClass?.simpleName}", result.isSuccess)
        assertNotNull(result.getOrThrow().version)
        val process = manager.legacyProcessState()
        val processState = process.getOrNull() ?: "failure:${process.exceptionOrNull()?.javaClass?.simpleName}"
        InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply {
            putString("stream", "Read-only local process: $processState")
        })
        InstrumentationRegistry.getArguments().getString("expectedProcessState")?.let { assertEquals(it, processState) }
    }

    @Test fun verifyPublishedControllerWithoutChangingInstallation(): Unit = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("localRuntimeReadOnly") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manager = LocalServerManager(context, NetworkModule.provideJson())
        val before = manager.inspectInstallation().getOrThrow()
        val filesBefore = legacyFilesFingerprint()
        val binaryBefore = binaryFingerprint()
        val processBefore = manager.legacyProcessState().getOrThrow()
        val command = LocalRuntimeCommands.refreshController()
        assertTrue(command.contains(LocalRuntimeCommands.SETUP_URL))
        assertEquals(2, command.split(" upgrade-control").size)
        // Exercise the real public download and checksum without installing or refreshing anything.
        val help = termuxCommand(command.replace(" upgrade-control", " --help"), 120_000)
        assertTrue("The published controller must support this APK", help.contains("upgrade-control"))
        assertTrue("The published controller must support the one-way upgrade", help.contains("upgrade-v2"))
        val failure = runCatching {
            termuxCommand("printf 'private stdout'; printf 'private stderr' >&2; exit 2")
        }.exceptionOrNull() as dev.minios.ocremote.data.repository.LocalRuntimeProbeException
        assertEquals(dev.minios.ocremote.domain.model.LocalRuntimeProbeFailure.COMMAND_REJECTED, failure.reason)
        assertEquals(2, failure.exitCode)
        assertEquals(-1, failure.resultCode)
        val diagnostic = dev.minios.ocremote.data.repository.localRuntimeFailureDiagnostic(failure)
        assertEquals("COMMAND_REJECTED exitCode=2 err=-1", diagnostic)
        val memory = manager.residentMemoryBytes().getOrThrow()
        if (processBefore == "running") assertTrue("RSS must come from the real verified process", memory != null && memory > 0)
        val after = manager.inspectInstallation().getOrThrow()
        assertEquals(before.version, after.version)
        assertEquals(before.controllerReady, after.controllerReady)
        assertEquals(processBefore, manager.legacyProcessState().getOrThrow())
        assertEquals(filesBefore, legacyFilesFingerprint())
        assertEquals(binaryBefore, binaryFingerprint())
        InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply {
            putString("stream", "PHYSICAL TERMUX published controller: upgrade-control/upgrade-v2 supported; " +
                "callback=$diagnostic; RSS=$memory; installed=${after.version}; process=$processBefore; " +
                "binary/launch files unchanged.\n")
        })
    }

    @Test fun verifyLegacyUpdateWithoutChangingInstallation(): Unit = runBlocking {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("localRuntimeUpdatePreview") == "true")
        val upgradeToV2 = arguments.getString("localRuntimeV2Preview") == "true"
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val json = NetworkModule.provideJson()
        val manager = LocalServerManager(context, json)
        val before = manager.inspectInstallation().getOrThrow()
        assertFalse("This check exercises the legacy path with no controller", before.controllerReady)
        if (upgradeToV2) assertEquals(dev.minios.ocremote.domain.model.LocalServerChannel.V1, before.channel)
        val filesBefore = legacyFilesFingerprint()
        val binaryBefore = binaryFingerprint()
        val processBefore = manager.legacyProcessState().getOrThrow()
        val response = runCatching { termuxCommand(
            dev.minios.ocremote.data.repository.LocalRuntimeLegacyUpdate.command(
                checkNotNull(before.channel), checkNotNull(before.version), verifyOnly = true,
                upgradeToV2 = upgradeToV2), 360_000) }
        val after = manager.inspectInstallation().getOrThrow()
        val processAfter = manager.legacyProcessState().getOrThrow()
        val filesUnchanged = filesBefore == legacyFilesFingerprint()
        val binaryUnchanged = binaryBefore == binaryFingerprint()
        val result = response.getOrNull()?.let { json.parseToJsonElement(it) as kotlinx.serialization.json.JsonObject }
        val outcome = (result?.get("result") as? kotlinx.serialization.json.JsonPrimitive)?.content
        val version = (result?.get("version") as? kotlinx.serialization.json.JsonPrimitive)?.content
        val reason = (result?.get("reason") as? kotlinx.serialization.json.JsonPrimitive)?.content
        InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply {
            putString("stream", "PHYSICAL TERMUX update preview: upgradeToV2=$upgradeToV2; result=$outcome; candidate=$version; reason=$reason; " +
                "installed=${after.version}; process=$processAfter; binaryUnchanged=$binaryUnchanged; launchFilesUnchanged=$filesUnchanged\n")
        })
        assertEquals(before.version, after.version)
        assertFalse(after.controllerReady)
        assertEquals(processBefore, processAfter)
        assertTrue("Verification must not replace the installed executable", binaryUnchanged)
        assertTrue("Verification must not install or replace launch scripts/env", filesUnchanged)
        assertTrue("Real registry download and isolated guest version check must succeed: $outcome/$reason/" +
            response.exceptionOrNull()?.javaClass?.simpleName, outcome in listOf("ready", "unchanged"))
        val expectedChannel = if (upgradeToV2) dev.minios.ocremote.domain.model.LocalServerChannel.V2 else before.channel
        assertEquals(expectedChannel, dev.minios.ocremote.domain.model.LocalServerChannel.fromVersion(version))
    }


    @Test fun explicitHomeStopClosesRealSseBeforeTerminatingServer() = verifySseStop(unexpectedExit = false)

    @Test fun unexpectedProcessExitStillReportsSseFailure() = verifySseStop(unexpectedExit = true)

    private fun verifySseStop(unexpectedExit: Boolean): Unit = runBlocking {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("localRuntimeLifecycle") == "true" &&
            arguments.getString("localRuntimeSse") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val json = NetworkModule.provideJson()
        val manager = LocalServerManager(context, json)
        val installation = manager.inspectInstallation().getOrThrow()
        assertFalse(installation.controllerReady)
        val initial = manager.legacyProcessState().getOrThrow()
        assertTrue(initial in listOf("running", "stopped"))
        manager.observations.autoStartConsumed = true
        val fingerprint = legacyFilesFingerprint()
        val settings = SettingsRepository(NetworkModule.provideDataStore(context), json, context)
        val configuration = LocalRuntimeLaunchConfiguration(
            channel = checkNotNull(installation.channel), proxyEnabled = settings.localProxyEnabled.first(),
            proxyUrl = settings.localProxyUrl.first(), noProxy = settings.localProxyNoProxy.first(),
            allowLan = settings.localServerAllowLan.first(), username = settings.localServerUsername.first(),
            password = settings.localServerPassword.first(), background = settings.localServerRunInBackground.first(),
            timeoutSec = settings.localServerStartupTimeoutSec.first(),
        )
        val ready = CompletableDeferred<dev.minios.ocremote.service.OpenCodeConnectionService>()
        val binding = object : android.content.ServiceConnection {
            override fun onServiceConnected(name: android.content.ComponentName?, binder: android.os.IBinder?) {
                ready.complete((binder as dev.minios.ocremote.service.OpenCodeConnectionService.LocalBinder).getService())
            }
            override fun onServiceDisconnected(name: android.content.ComponentName?) = Unit
        }
        check(context.bindService(Intent(context, dev.minios.ocremote.service.OpenCodeConnectionService::class.java),
            binding, android.content.Context.BIND_AUTO_CREATE))
        val store = androidx.lifecycle.ViewModelStore()
        val client = NetworkModule.provideHttpClient(json)
        try {
            val service = withTimeout(10_000) { ready.await() }
            val preferences = NetworkModule.provideDataStore(context)
            val factory = object : androidx.lifecycle.ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T =
                    dev.minios.ocremote.ui.screens.home.HomeViewModel(
                        context.applicationContext as android.app.Application,
                        service.serverRepository, service.api, manager, service.settingsRepository,
                        dev.minios.ocremote.data.repository.DiagnosticLogRepository(preferences, json, context),
                        dev.minios.ocremote.data.update.UpdateRepository(context, client, json, preferences),
                        service.eventReducer,
                    ) as T
            }
            val vm = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                androidx.lifecycle.ViewModelProvider(store, factory)[dev.minios.ocremote.ui.screens.home.HomeViewModel::class.java]
            }
            withTimeout(60_000) { vm.uiState.first {
                manager.observations.hasObservation && !it.localControl.checking && it.localControl.installed.version != null
            } }
            if (initial == "stopped") kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                vm.startLocalServer(context)
            }
            withTimeout(130_000) { vm.uiState.first {
                it.localRuntimeStatus == dev.minios.ocremote.ui.screens.home.LocalRuntimeStatus.Running && it.localControl.canStop
            } }
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                vm.refreshLocalRuntimeState(includeMemory = true)
            }
            val measured = withTimeout(35_000) { vm.uiState.first { (it.localResidentBytes ?: 0L) > 0L } }.localResidentBytes
            instrumentation.sendStatus(0, android.os.Bundle().apply {
                putString("stream", "PHYSICAL process memory: RSS bytes=$measured; version=" + installation.version + "\n")
            })
            val local = withTimeout(10_000) { vm.uiState.first { state -> state.servers.any {
                dev.minios.ocremote.data.repository.normalizeServerUrl(it.url) == LocalServerManager.LOCAL_SERVER_URL
            } } }.servers.first {
                dev.minios.ocremote.data.repository.normalizeServerUrl(it.url) == LocalServerManager.LOCAL_SERVER_URL
            }
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { vm.connectToServer(local.id) }
            withTimeout(45_000) { service.connectedServerIds.first { local.id in it } }
            withTimeout(10_000) { vm.uiState.first { local.id in it.connectedServerIds } }
            val stoppedAt = System.currentTimeMillis()
            if (unexpectedExit) {
                // Terminate the verified process outside Home, leaving the real SSE client attached.
                manager.stopLegacyServer(configuration) { true }.getOrThrow()
                withTimeout(10_000) { service.connectedServerIds.first { local.id !in it } }
            } else {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { vm.stopLocalServer(context) }
                withTimeout(130_000) { vm.uiState.first {
                    it.localRuntimeStatus == dev.minios.ocremote.ui.screens.home.LocalRuntimeStatus.Stopped &&
                        it.localControl.canStart
                } }
            }
            assertEquals("stopped", manager.legacyProcessState().getOrThrow())
            kotlinx.coroutines.delay(1_000)
            val database = dev.minios.ocremote.data.repository.DiagnosticLogDatabase(context, json)
            val errors = try { database.latest(1000).filter { entry ->
                entry.timestamp >= stoppedAt && entry.level in listOf("ERROR", "FATAL") &&
                    entry.category == "OpenCodeService" && entry.message.startsWith("[" + local.displayName + "]") &&
                    ("SSE" in entry.message || "Authentication" in entry.message)
            } } finally { database.close() }
            instrumentation.sendStatus(0, android.os.Bundle().apply {
                putString("stream", "PHYSICAL SSE: unexpectedExit=$unexpectedExit; process=stopped; errors=" +
                    errors.size + "; initial=$initial\n")
            })
            if (unexpectedExit) {
                assertTrue("An unexpected process exit must remain visible", errors.isNotEmpty())
                assertTrue("The failure must include a cause, without the duplicate stream-error entry",
                    errors.all { it.message != "[" + local.displayName + "] SSE stream error" &&
                        !it.message.endsWith(": null") && !it.details["exception"].isNullOrBlank() })
                assertTrue("A single EOF must not be logged twice",
                    errors.count { it.details["exception"] == "java.io.EOFException" } <= 1)
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { vm.disconnectFromServer(local.id) }
            } else {
                assertEquals("Expected Stop must not create SSE error entries", 0, errors.size)
                withTimeout(10_000) { vm.uiState.first { it.localResidentBytes == null } }
                assertNull(manager.observations.snapshot?.residentBytes)
            }
            assertEquals(fingerprint, legacyFilesFingerprint())
            assertEquals(installation.version, manager.inspectInstallation().getOrThrow().version)
        } finally {
            try {
                val state = manager.legacyProcessState().getOrThrow()
                if (state != initial) {
                    val restored = if (initial == "running" && state == "stopped") {
                        manager.startExistingRuntime(context, configuration, checkNotNull(installation.version)) { true }
                    } else if (initial == "stopped" && state == "running") {
                        manager.stopLegacyServer(configuration) { true }
                    } else Result.failure(IllegalStateException("Unconfirmed process state"))
                    assertTrue("Initial local server state must be restored", restored.isSuccess)
                    assertEquals(initial, manager.legacyProcessState().getOrThrow())
                }
            } finally {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { store.clear() }
                context.unbindService(binding)
                client.close()
            }
        }
    }

    private suspend fun binaryFingerprint(): String {
        val guest = """
            export PATH="/usr/local/bin:/usr/bin:/bin:/root/.opencode/bin:/root/.local/bin:${'$'}PATH"
            for binary in /root/.opencode/bin/opencode /root/.local/bin/opencode /usr/local/bin/opencode; do
                if [[ -x "${'$'}binary" ]]; then sha256sum "${'$'}binary" | cut -d' ' -f1; exit; fi
            done
            binary=${'$'}(command -v opencode) || exit 1
            sha256sum "${'$'}binary" | cut -d' ' -f1
        """.trimIndent()
        return termuxCommand("proot-distro login opencode-debian -- /bin/bash --noprofile --norc -c " +
            LocalRuntimeCommands.quote(guest)).trim().also { check(it.matches(Regex("[0-9a-f]{64}"))) }
    }

    private suspend fun termuxCommand(command: String, timeoutMs: Long = 35_000): String {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val token = UUID.randomUUID().toString()
        val waiter = CompletableDeferred<String?>()
        val callback = PendingIntent.getBroadcast(context, 0,
            Intent(context, TermuxCommandReceiver::class.java).setData(Uri.parse("ocremote-termux://result/$token")),
            PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_MUTABLE)
        TermuxCommandReceiver.pending[token] = waiter
        try {
            context.startForegroundService(Intent("com.termux.RUN_COMMAND")
                .setClassName("com.termux", "com.termux.app.RunCommandService")
                .putExtra("com.termux.RUN_COMMAND_PATH", LocalRuntimeCommands.BASH)
                .putExtra("com.termux.RUN_COMMAND_ARGUMENTS", arrayOf("--noprofile", "--norc", "-c", command))
                .putExtra("com.termux.RUN_COMMAND_WORKDIR", LocalRuntimeCommands.HOME)
                .putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
                .putExtra("com.termux.RUN_COMMAND_PENDING_INTENT", callback))
            return checkNotNull(withTimeout(timeoutMs) { waiter.await() })
        } finally { TermuxCommandReceiver.pending.remove(token); callback.cancel() }
    }

    @Test fun manageExistingLegacyRuntimeWithExplicitConsent(): Unit = runBlocking {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("localRuntimeLifecycle") == "true")
        val action = arguments.getString("localRuntimeAction")
        assumeTrue(action in listOf("start", "stop"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val json = NetworkModule.provideJson()
        val manager = LocalServerManager(context, json)
        val settings = SettingsRepository(NetworkModule.provideDataStore(context), json, context)
        val before = manager.inspectInstallation().getOrThrow()
        assertNotNull(before.version)
        assertFalse("This opt-in check is for an existing legacy environment", before.controllerReady)
        val fingerprint = legacyFilesFingerprint()
        val configuration = LocalRuntimeLaunchConfiguration(
            channel = checkNotNull(before.channel), proxyEnabled = settings.localProxyEnabled.first(),
            proxyUrl = settings.localProxyUrl.first(), noProxy = settings.localProxyNoProxy.first(),
            allowLan = settings.localServerAllowLan.first(), username = settings.localServerUsername.first(),
            password = settings.localServerPassword.first(), background = settings.localServerRunInBackground.first(),
            timeoutSec = settings.localServerStartupTimeoutSec.first(),
        )
        val operation = if (action == "start") manager.startExistingRuntime(context, configuration, checkNotNull(before.version)) { true }
            else manager.stopLegacyServer(configuration) { true }
        val process = manager.legacyProcessState().getOrNull()
        val health = manager.healthObservation(configuration.username, configuration.password)
        val after = manager.inspectInstallation().getOrThrow()
        val unchanged = fingerprint == legacyFilesFingerprint()
        InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply {
            putString("stream", "PHYSICAL TERMUX $action: success=${operation.isSuccess}; process=$process; healthy=${health.healthy}; version=${after.version}; controller=${after.controllerReady}; launchFilesUnchanged=$unchanged")
        })
        assertTrue("Termux lifecycle command must be acknowledged", operation.isSuccess)
        assertEquals(if (action == "start") "running" else "stopped", process)
        if (action == "start") { assertTrue(health.healthy); assertEquals(before.version, health.version) }
        assertEquals(before.version, after.version)
        assertFalse(after.controllerReady)
        assertTrue("Existing launch scripts and env must remain unchanged", unchanged)
    }
}
