package dev.minios.ocremote.data.repository

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ApplicationInfo
import android.app.PendingIntent
import android.net.Uri
import android.os.Build
import android.util.AtomicFile
import java.io.File
import dev.minios.ocremote.logging.AppLogger as Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.*
import dev.minios.ocremote.domain.model.LocalServerChannel
import dev.minios.ocremote.domain.model.LocalRuntimeInstallation
import dev.minios.ocremote.domain.model.LocalRuntimeMaintenance
import dev.minios.ocremote.domain.model.LocalRuntimeIssue
import dev.minios.ocremote.domain.model.LocalRuntimeIssueStage
import dev.minios.ocremote.domain.model.LocalRuntimeIssueReason
import dev.minios.ocremote.domain.model.LocalRuntimeIssuePhase
import dev.minios.ocremote.domain.model.LocalRuntimeIssueType
import java.util.UUID
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "LocalServerManager"

@Singleton
class LocalServerManager internal constructor(
    private val context: Context,
    private val json: Json,
    private val termuxPackageInfo: () -> PackageInfo,
) {
    @Inject
    constructor(@ApplicationContext context: Context, json: Json) : this(context, json, {
        val packageManager = context.packageManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.getPackageInfo(TERMUX_PACKAGE, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(TERMUX_PACKAGE, 0)
        }
    })

    private val installationHint = AtomicFile(File(context.filesDir, "local-runtime-installation.json"))
    internal val observations = LocalRuntimeObservationCache(readInstallationHint())
    private val legacyOperationMutex = Mutex()

    private suspend fun executeTermuxScript(script: String, timeoutMs: Long = 30_000,
        deadline: LocalRuntimeStartDeadline? = null): String =
        executeTermuxCommand(LocalRuntimeCommands.BASH, listOf("--noprofile", "--norc", "-c", script), timeoutMs, deadline)

    private suspend fun executeTermuxCommand(path: String, args: List<String>, timeoutMs: Long,
        deadline: LocalRuntimeStartDeadline?): String {
        val callback = createCommandCallback()
        try {
            val intent = buildRunCommandIntent(path, args.toTypedArray(), true, "0")
            intent.putExtra("com.termux.RUN_COMMAND_PENDING_INTENT", callback.pendingIntent)
            deadline?.dispatching()
            if (deadline != null) currentCoroutineContext().ensureActive()
            startRunCommandService(context, intent)
            callback.markDispatched()
            return if (deadline != null) awaitLocalRuntimeStartCallback(deadline, LocalRuntimeIssuePhase.PROCESS_CHECK) {
                callback.result.await()
            } else awaitLocalRuntimeCommand(timeoutMs) { callback.result.await() }
        } finally { callback.close() }
    }

    internal suspend fun legacyProcessState(deadline: LocalRuntimeStartDeadline? = null): Result<String> = try {
        val state = executeTermuxScript(LocalRuntimeLegacy.process(stop = false), deadline = deadline).trim()
        check(state in setOf("running", "stopped", "ambiguous", "unavailable", "occupied"))
        Result.success(state)
    } catch (e: CancellationException) { throw e }
    catch (e: Exception) {
        Log.e(TAG, "Existing-profile process state unavailable: ${localRuntimeFailureDiagnostic(e)}")
        Result.failure(e)
    }

    internal suspend fun residentMemoryBytes(): Result<Long?> = try {
        val value = executeTermuxScript(LocalRuntimeLegacy.memoryUsage()).trim()
        Result.success(if (value == "null") null else value.toLongOrNull()?.takeIf { it > 0 }
            ?: throw LocalRuntimeProbeException(dev.minios.ocremote.domain.model.LocalRuntimeProbeFailure.INVALID_STATUS))
    } catch (e: CancellationException) { throw e }
    catch (e: Exception) {
        Log.w(TAG, "Local server memory usage unavailable: ${localRuntimeFailureDiagnostic(e)}")
        Result.failure(e)
    }

    internal suspend fun startExistingRuntime(
        callerContext: Context,
        configuration: LocalRuntimeLaunchConfiguration,
        expectedVersion: String,
        deadline: LocalRuntimeStartDeadline? = null,
        isCurrent: () -> Boolean,
    ): Result<String> {
        if (deadline == null) return try {
            withLocalRuntimeStartDeadline(configuration.timeoutSec * 1000L) {
                startExistingRuntime(callerContext, configuration, expectedVersion, it, isCurrent)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: LocalRuntimeIssueException) {
            Result.failure(e)
        }
        if (!legacyOperationMutex.tryLock()) return Result.failure(LocalRuntimeActionException(
            LocalRuntimeActionFailure.START_FAILED, LocalRuntimeIssue(LocalRuntimeIssueStage.READINESS,
                LocalRuntimeIssueReason.PROCESS_BUSY, LocalRuntimeIssuePhase.PROCESS_CHECK)))
        var callback: CommandCallback? = null
        fun checkCurrent() {
            if (!isCurrent()) throw LocalRuntimeActionException(LocalRuntimeActionFailure.INSTALLATION_CHANGED)
        }
        try {
            checkCurrent()
            deadline.awaitingReadiness(expectedVersion)
            val health = healthObservation(configuration.username, configuration.password, deadline)
            deadline.observedHealth(expectedVersion, health)
            checkCurrent()
            // A verified OpenCode endpoint already satisfies Start; process ownership is only needed to Stop.
            if (health.healthy && health.version == expectedVersion) return Result.success(expectedVersion)
            if (health.httpStatus in listOf(401, 403)) throw LocalRuntimeActionException(
                LocalRuntimeActionFailure.AUTHENTICATION, LocalRuntimeIssue(LocalRuntimeIssueStage.READINESS,
                    LocalRuntimeIssueReason.AUTHENTICATION, LocalRuntimeIssuePhase.HTTP,
                    LocalRuntimeIssueType.HTTP, httpStatus = health.httpStatus))
            val process = legacyProcessState(deadline).getOrThrow()
            deadline.awaitingReadiness(expectedVersion, LocalRuntimeIssuePhase.PROCESS_CHECK)
            checkCurrent()
            if (process == "occupied" || health.healthy) throw LocalRuntimeActionException(LocalRuntimeActionFailure.PORT_IN_USE)
            if (process == "ambiguous") throw LocalRuntimeActionException(LocalRuntimeActionFailure.AMBIGUOUS_PROCESS)
            if (process == "running") throw LocalRuntimeActionException(LocalRuntimeActionFailure.NOT_READY)
            if (process != "stopped") throw LocalRuntimeActionException(LocalRuntimeActionFailure.PROCESS_UNAVAILABLE)
            val intent = buildRunCommandIntent(LocalRuntimeCommands.BASH, arrayOf("--noprofile", "--norc", "-c",
                LocalRuntimeLegacy.start(expectedVersion, configuration)), configuration.background, "0")
            val registration = createCommandCallback().also { callback = it }
            intent.putExtra("com.termux.RUN_COMMAND_PENDING_INTENT", registration.pendingIntent)
            deadline.dispatching()
            currentCoroutineContext().ensureActive()
            startRunCommandService(callerContext, intent)
            registration.markDispatched()
            val outcome = whileLocalRuntimeCommandRuns(registration.result) {
                verifyLegacyRuntimeStart(expectedVersion, deadline, isCurrent, commandExited = { false }) {
                    healthObservation(configuration.username, configuration.password, deadline).also {
                        if (it.httpStatus in listOf(401, 403)) throw LocalRuntimeActionException(
                            LocalRuntimeActionFailure.AUTHENTICATION, LocalRuntimeIssue(LocalRuntimeIssueStage.READINESS,
                                LocalRuntimeIssueReason.AUTHENTICATION, LocalRuntimeIssuePhase.HTTP,
                                LocalRuntimeIssueType.HTTP, httpStatus = it.httpStatus))
                    }
                }
            }
            if (outcome != LocalStartOutcome.READY) throw LocalRuntimeActionException(
                if (outcome == LocalStartOutcome.TIMEOUT) LocalRuntimeActionFailure.TIMEOUT else LocalRuntimeActionFailure.START_FAILED,
                if (outcome == LocalStartOutcome.STALE) LocalRuntimeIssue(LocalRuntimeIssueStage.READINESS,
                    LocalRuntimeIssueReason.CONFIGURATION_CHANGED) else deadline.timeoutIssue)
            return Result.success(expectedVersion)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val failure = LocalRuntimeIssueException(localRuntimeIssue(e))
            Log.e(TAG, "Existing-profile launch unconfirmed: ${localRuntimeFailureDiagnostic(failure)}")
            // Preserve existing action/probe reason APIs; other exceptions return only safe metadata.
            return Result.failure(if (e is LocalRuntimeActionException || e is LocalRuntimeProbeException) e else failure)
        } finally {
            callback?.close()
            legacyOperationMutex.unlock()
        }
    }

    internal suspend fun stopLegacyServer(configuration: LocalRuntimeLaunchConfiguration, isCurrent: () -> Boolean): Result<Unit> {
        if (!legacyOperationMutex.tryLock()) return Result.failure(IllegalStateException("A local lifecycle operation is already running"))
        try {
            check(isCurrent())
            // The same Termux command identifies, revalidates, signals and waits for the exact process.
            // HTTP authentication or network errors are never evidence that the process stopped.
            val state = executeTermuxScript(LocalRuntimeLegacy.process(stop = true)).trim()
            check(isCurrent())
            if (state != "stopped") throw LocalRuntimeActionException(when (state) {
                "ambiguous" -> LocalRuntimeActionFailure.AMBIGUOUS_PROCESS
                "timeout" -> LocalRuntimeActionFailure.TIMEOUT
                "occupied" -> LocalRuntimeActionFailure.PORT_IN_USE
                else -> LocalRuntimeActionFailure.PROCESS_UNAVAILABLE
            })
            return Result.success(Unit)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            Log.e(TAG, "Existing-profile stop unconfirmed: ${localRuntimeFailureDiagnostic(e)}")
            return Result.failure(e)
        } finally {
            legacyOperationMutex.unlock()
        }
    }

    internal suspend fun updateLegacyServer(channel: LocalServerChannel, expectedVersion: String,
        upgradeToV2: Boolean = false): Result<String> {
        if (!legacyOperationMutex.tryLock()) return Result.failure(
            LocalRuntimeActionException(LocalRuntimeActionFailure.INSTALLATION_CHANGED))
        try {
            observations.invalidate()
            val target = if (upgradeToV2) LocalServerChannel.V2 else channel
            val response = executeTermuxScript(LocalRuntimeLegacyUpdate.command(channel, expectedVersion,
                upgradeToV2 = upgradeToV2), 360_000)
            val result = json.parseToJsonElement(response).jsonObject
            when (result["result"]?.jsonPrimitive?.content) {
                "updated", "unchanged" -> {
                    val version = checkNotNull(result["version"]?.jsonPrimitive?.content)
                    check(LocalServerChannel.fromVersion(version) == target)
                    if (result["result"]?.jsonPrimitive?.content == "unchanged") check(version == expectedVersion)
                    return Result.success(version)
                }
                "failed" -> throw LocalRuntimeActionException(when (result["reason"]?.jsonPrimitive?.content) {
                    "changed", "busy" -> LocalRuntimeActionFailure.INSTALLATION_CHANGED
                    "port" -> LocalRuntimeActionFailure.PORT_IN_USE
                    "ambiguous" -> LocalRuntimeActionFailure.AMBIGUOUS_PROCESS
                    "process" -> LocalRuntimeActionFailure.PROCESS_UNAVAILABLE
                    "timeout" -> LocalRuntimeActionFailure.TIMEOUT
                    else -> LocalRuntimeActionFailure.UPDATE_FAILED
                })
                else -> error("Unrecognized update result")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Legacy update did not complete: ${localRuntimeFailureDiagnostic(e)}")
            return Result.failure(e)
        } finally {
            legacyOperationMutex.unlock()
        }
    }

    internal suspend fun installationObservation(configurationKey: String, force: Boolean): Result<LocalRuntimeSnapshot> {
        // Package replacement/removal and permission changes are cheap invalidation signals.
        val stamp = try {
            val info = termuxPackageInfo()
            "${info.lastUpdateTime}:${info.applicationInfo?.uid}:${context.checkSelfPermission("com.termux.permission.RUN_COMMAND")}"
        } catch (_: PackageManager.NameNotFoundException) { "missing" }
        var probed = false
        val result = observations.read("$stamp:$configurationKey", force) {
            probed = true
            inspectRuntimeSnapshot()
        }
        // Only persist the snapshot accepted by the cache's cancellation/generation guards.
        result.getOrNull()?.takeIf { probed && it === observations.snapshot }?.let { saveInstallationHint(it.installation) }
        return result
    }

    private fun termuxInstallationIdentity(): String {
        val info = termuxPackageInfo()
        return "${info.applicationInfo?.uid}:${info.firstInstallTime}"
    }

    /** One credential-free installation hint; never persist process ownership or a running state. */
    private fun readInstallationHint(): LocalRuntimeInstallation? = runCatching {
        val encoded = installationHint.openRead().use { stream ->
            check(stream.channel.size() in 1..2048)
            stream.bufferedReader().readText()
        }
        val record = json.parseToJsonElement(encoded).jsonObject
        check(record["termux"]?.jsonPrimitive?.content == termuxInstallationIdentity())
        val version = checkNotNull(record["version"]?.jsonPrimitive?.content)
        val channel = checkNotNull(LocalServerChannel.fromVersion(version))
        val source = checkNotNull(record["source"]?.jsonPrimitive?.content).also { check(it in listOf("legacy", "managed")) }
        LocalRuntimeInstallation(version, channel, source,
            controllerReady = record["controllerReady"]?.jsonPrimitive?.booleanOrNull == true,
            legacyLauncher = record["legacyLauncher"]?.jsonPrimitive?.booleanOrNull == true,
            supportsV2Upgrade = record["supportsV2Upgrade"]?.jsonPrimitive?.booleanOrNull == true)
    }.getOrNull()

    private fun saveInstallationHint(installation: LocalRuntimeInstallation) {
        runCatching {
            if (installation.presence == dev.minios.ocremote.domain.model.LocalRuntimePresence.MISSING) {
                installationHint.delete()
                return
            }
            val version = installation.version ?: return
            val source = installation.source?.takeIf { it in listOf("legacy", "managed") } ?: return
            check(installation.channel != null && LocalServerChannel.fromVersion(version) == installation.channel)
            val record = buildJsonObject {
                put("termux", termuxInstallationIdentity())
                put("version", version)
                put("source", source)
                put("controllerReady", installation.controllerReady)
                put("legacyLauncher", installation.legacyLauncher)
                put("supportsV2Upgrade", installation.supportsV2Upgrade)
            }.toString()
            val stream = installationHint.startWrite()
            try {
                stream.write(record.toByteArray())
                installationHint.finishWrite(stream)
            } catch (failure: Exception) {
                installationHint.failWrite(stream)
            }
        }
    }

    companion object {
        const val LOCAL_SERVER_URL = "http://127.0.0.1:4096"
        const val DEFAULT_LOCAL_HOST = "127.0.0.1"
        const val DEFAULT_NO_PROXY_LIST = dev.minios.ocremote.data.network.DEFAULT_PROXY_EXCLUSIONS

        private const val TERMUX_PACKAGE = "com.termux"
        private const val TERMUX_RUN_COMMAND_SERVICE = "com.termux.app.RunCommandService"
        private const val TERMUX_RUN_COMMAND_ACTION = "com.termux.RUN_COMMAND"

        private const val EXTRA_COMMAND_PATH = "com.termux.RUN_COMMAND_PATH"
        private const val EXTRA_ARGUMENTS = "com.termux.RUN_COMMAND_ARGUMENTS"
        private const val EXTRA_WORKDIR = "com.termux.RUN_COMMAND_WORKDIR"
        private const val EXTRA_BACKGROUND = "com.termux.RUN_COMMAND_BACKGROUND"
        private const val EXTRA_SESSION_ACTION = "com.termux.RUN_COMMAND_SESSION_ACTION"

        private const val TERMUX_HOME = "/data/data/com.termux/files/home"
        private const val START_SCRIPT = "$TERMUX_HOME/opencode-local/runtime-start.sh"

    }

    /** One-liner the user pastes into Termux to install everything. */
    fun getSetupCommand(channel: LocalServerChannel = LocalServerChannel.V1): String = LocalRuntimeCommands.setup(channel)

    suspend fun inspectInstallation(): Result<LocalRuntimeInstallation> = inspectRuntimeSnapshot().map { it.installation }

    internal suspend fun inspectRuntimeSnapshot(deadline: LocalRuntimeStartDeadline? = null): Result<LocalRuntimeSnapshot> = inspectLocalRuntime(json) {
        executeControl(LocalRuntimeCommands.statusArguments, 30_000, discover = true, deadline = deadline)
    }.onFailure { Log.e(TAG, "Local installation status unavailable: ${localRuntimeFailureDiagnostic(it)}") }

    suspend fun maintain(action: LocalRuntimeMaintenance, channel: LocalServerChannel): Boolean {
        observations.invalidate()
        if (action == LocalRuntimeMaintenance.REFRESH_CONTROL) executeControl(emptyList(), 120_000, refreshController = true)
        else executeControl(LocalRuntimeCommands.maintenanceArguments(action, channel), 360_000)
        return true
    }

    private suspend fun executeControl(args: List<String>, timeoutMs: Long, refreshController: Boolean = false,
        discover: Boolean = false, deadline: LocalRuntimeStartDeadline? = null): String {
        val commandArgs = if (discover) listOf("--noprofile", "--norc", "-c", LocalRuntimeCommands.discoveryScript())
            else if (refreshController) listOf("--noprofile", "--norc", "-c", LocalRuntimeCommands.refreshController())
            else listOf(LocalRuntimeCommands.CONTROL) + args
        return executeTermuxCommand(LocalRuntimeCommands.BASH, commandArgs, timeoutMs, deadline)
    }


    private fun createCommandCallback(): CommandCallback {
        val token = UUID.randomUUID().toString()
        val waiter = CompletableDeferred<String?>()
        val callback = PendingIntent.getBroadcast(context, 0,
            Intent(context, TermuxCommandReceiver::class.java).setData(Uri.parse("ocremote-termux://result/$token")),
            PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_MUTABLE)
        TermuxCommandReceiver.pending[token] = waiter
        return CommandCallback(waiter, callback) { cancelPendingIntent ->
            TermuxCommandReceiver.pending.remove(token)
            if (cancelPendingIntent) callback.cancel()
        }
    }

    private class CommandCallback(
        val result: CompletableDeferred<String?>,
        val pendingIntent: PendingIntent,
        private val release: (cancelPendingIntent: Boolean) -> Unit,
    ) : java.io.Closeable {
        private var dispatched = false

        fun markDispatched() { dispatched = true }

        override fun close() {
            // Termux reports a canceled result PendingIntent as a plugin error. Drop only the
            // in-memory waiter once Termux owns the command; late one-shot delivery is a no-op.
            release(!dispatched)
        }
    }

    fun isTermuxInstalled(): Boolean {
        return try {
            termuxPackageInfo().applicationInfo?.let { it.flags and ApplicationInfo.FLAG_INSTALLED != 0 } == true
        } catch (_: Exception) {
            false
        }
    }

    /** Launch Termux main activity so the user can paste the setup command. */
    fun openTermux(callerContext: Context): Boolean {
        return try {
            val intent = callerContext.packageManager
                .getLaunchIntentForPackage(TERMUX_PACKAGE)
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                callerContext.startActivity(intent)
                true
            } else {
                false
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open Termux", e)
            false
        }
    }

    suspend fun isServerHealthy(
        username: String? = null,
        password: String? = null,
    ): Boolean = healthObservation(username, password).healthy

    internal suspend fun healthObservation(username: String?, password: String?,
        deadline: LocalRuntimeStartDeadline? = null): LocalHealthObservation = withContext(Dispatchers.IO) {
        // V2 exposes /api/info; V1 can return HTML there, so validate its version before accepting it.
        val info = if (deadline == null) readHealth("/api/info", username, password, v2 = true)
            else readStartupHealth("/api/info", username, password, v2 = true)
        deadline?.observedHealth(info)
        if (info.healthy) info else {
            currentCoroutineContext().ensureActive()
            val legacy = if (deadline == null) readHealth("/global/health", username, password, v2 = false)
                else readStartupHealth("/global/health", username, password, v2 = false)
            val selected = if (legacy.healthy || legacy.httpStatus in listOf(401, 403)) legacy
            else if (info.httpStatus in listOf(401, 403)) info else legacy
            deadline?.observedHealth(selected)
            selected
        }
    }

    /** Startup cancellation closes the active HTTP request instead of waiting out its socket timeout. */
    private suspend fun readStartupHealth(path: String, username: String?, password: String?,
        v2: Boolean): LocalHealthObservation = suspendCancellableCoroutine { continuation ->
        try {
            val health = readHealth(path, username, password, v2) { connection ->
                continuation.invokeOnCancellation {
                    runCatching { connection.disconnect() }.onFailure {
                        Log.w(TAG, "Startup HTTP cancellation cleanup failed: ${localRuntimeFailureDiagnostic(it)}")
                    }
                }
                continuation.context.ensureActive()
            }
            continuation.resume(health)
        } catch (e: Exception) {
            continuation.resumeWithException(e)
        }
    }

    private fun readHealth(path: String, username: String?, password: String?, v2: Boolean,
        onConnection: (HttpURLConnection) -> Unit = {}): LocalHealthObservation {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("$LOCAL_SERVER_URL$path").openConnection(java.net.Proxy.NO_PROXY) as HttpURLConnection).apply {
                instanceFollowRedirects = false
                requestMethod = "GET"
                connectTimeout = 2000
                readTimeout = 2000
                val authHeader = basicAuthHeader(username, password)
                if (authHeader != null) {
                    setRequestProperty("Authorization", authHeader)
                }
            }
            onConnection(conn)
            val status = conn.responseCode
            if (status !in 200..299) return LocalHealthObservation(false, httpStatus = status)
            conn.inputStream.bufferedReader().use { reader ->
                val text = reader.readTextBounded(16_384)
                (if (v2) parseLocalV2Info(json, text) else parseLocalHealth(json, text)).copy(httpStatus = status)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            LocalHealthObservation(false)
        } finally {
            conn?.disconnect()
        }
    }

    private fun basicAuthHeader(username: String?, password: String?): String? {
        val normalizedPassword = password?.takeIf { it.isNotBlank() } ?: return null
        val normalizedUsername = username?.takeIf { it.isNotBlank() } ?: "opencode"
        val raw = "$normalizedUsername:$normalizedPassword"
        val encoded = Base64.getEncoder().encodeToString(raw.toByteArray())
        return "Basic $encoded"
    }

    private fun java.io.Reader.readTextBounded(limit: Int): String {
        val text = StringBuilder()
        val buffer = CharArray(1024)
        while (true) {
            val count = read(buffer)
            if (count < 0) return text.toString()
            require(text.length + count <= limit)
            text.append(buffer, 0, count)
        }
    }

    internal suspend fun startServer(
        callerContext: Context,
        attemptId: String,
        proxyUrl: String? = null,
        noProxyList: String? = null,
        hostName: String = DEFAULT_LOCAL_HOST,
        serverUsername: String? = null,
        serverPassword: String? = null,
        runInBackground: Boolean = true,
        channel: LocalServerChannel = LocalServerChannel.V1,
        deadline: LocalRuntimeStartDeadline? = null,
        isCurrent: () -> Boolean = { true },
    ): Result<LocalRuntimeOwnedProcess> {
        var callback: CommandCallback? = null
        var dispatched = false
        suspend fun launch(startDeadline: LocalRuntimeStartDeadline): LocalRuntimeOwnedProcess {
            if (!isCurrent()) throw LocalRuntimeActionException(LocalRuntimeActionFailure.INSTALLATION_CHANGED)
            check(isTermuxInstalled()) { "Termux is not installed" }
            val acknowledgementPath = LocalRuntimeCommands.startAcknowledgementPath(attemptId)
            val args = LocalRuntimeCommands.startArguments(channel, hostName, serverUsername, serverPassword, proxyUrl, noProxyList) +
                LocalRuntimeCommands.startAcknowledgementArguments(attemptId)
            val intent = buildRunCommandIntent(START_SCRIPT, args.toTypedArray(), runInBackground, "0")
            val registration = createCommandCallback().also { callback = it }
            intent.putExtra("com.termux.RUN_COMMAND_PENDING_INTENT", registration.pendingIntent)
            startDeadline.dispatching()
            currentCoroutineContext().ensureActive()
            if (!isCurrent()) throw LocalRuntimeActionException(LocalRuntimeActionFailure.INSTALLATION_CHANGED)
            startRunCommandService(callerContext, intent)
            registration.markDispatched()
            dispatched = true
            Log.i(TAG, "Local start dispatched: attempt=$attemptId, channel=${channel.argument}, background=$runInBackground")
            val verification = whileLocalRuntimeCommandRuns(registration.result) {
                var acknowledged = false
                verifyDispatchedLocalRuntimeStart(attemptId, channel, startDeadline, isCurrent,
                    observeAcknowledgedOwner = {
                        if (!acknowledged) {
                            // Registration can precede this immutable marker for the exact request.
                            acknowledged = readLocalRuntimeStartAcknowledgement {
                                executeTermuxCommand(LocalRuntimeCommands.CAT, listOf("--", acknowledgementPath),
                                    30_000, startDeadline)
                            }
                        }
                        if (!acknowledged) null
                        else inspectLocalRuntime(json) {
                            executeTermuxCommand(LocalRuntimeCommands.CONTROL, LocalRuntimeCommands.statusArguments,
                                30_000, startDeadline)
                        }.getOrThrow().let { status ->
                            status.ownedProcess?.takeUnless { status.installation.lifecycleBusy }
                        }
                    },
                    observeHealth = { healthObservation(serverUsername, serverPassword, startDeadline) })
            }
            verification.issue?.let { throw LocalRuntimeIssueException(it) }
            return checkNotNull(verification.process).also {
                Log.i(TAG, "Local start ready: attempt=$attemptId, channel=${channel.argument}, ownerPid=${it.pid}")
            }
        }
        return try {
            Result.success(if (deadline != null) launch(deadline) else withLocalRuntimeStartDeadline(30_000, ::launch))
        } catch (e: CancellationException) {
            if (dispatched) Log.i(TAG, "Local start observation ended: attempt=$attemptId, channel=${channel.argument}")
            throw e
        } catch (e: Exception) {
            val failure = if (e is LocalRuntimeProbeException || e is LocalRuntimeIssueException) e
                else LocalRuntimeIssueException(localRuntimeIssue(e))
            val scope = if (dispatched) "attempt=$attemptId, channel=${channel.argument}, " else ""
            Log.e(TAG, "Local start unconfirmed: $scope${localRuntimeFailureDiagnostic(failure)}")
            Result.failure(failure)
        } finally {
            // Removing the result token is not a Termux Stop. The launched command owns its lifetime.
            callback?.close()
        }
    }

    suspend fun stopServer(callerContext: Context, expectedAttemptId: String): Result<Unit> {
        return try {
            check(isTermuxInstalled()) { "Termux is not installed" }
            executeControl(LocalRuntimeCommands.stopArguments(expectedAttemptId), 30_000)
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Local stop was not acknowledged: ${localRuntimeFailureDiagnostic(e)}")
            Result.failure(e)
        }
    }

    private fun startRunCommandService(callerContext: Context, intent: Intent) {
        dispatchLocalRuntimeCommand {
            val accepted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                callerContext.startForegroundService(intent)
            } else {
                callerContext.startService(intent)
            }
            accepted != null
        }
    }

    private fun buildRunCommandIntent(
        commandPath: String,
        args: Array<String>,
        background: Boolean,
        sessionAction: String,
    ): Intent {
        return Intent().apply {
            setClassName(TERMUX_PACKAGE, TERMUX_RUN_COMMAND_SERVICE)
            action = TERMUX_RUN_COMMAND_ACTION
            putExtra(EXTRA_COMMAND_PATH, commandPath)
            putExtra(EXTRA_ARGUMENTS, args)
            putExtra(EXTRA_WORKDIR, TERMUX_HOME)
            putExtra(EXTRA_BACKGROUND, background)
            putExtra(EXTRA_SESSION_ACTION, sessionAction)
        }
    }
}
