package dev.minios.ocremote.data.repository

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.minios.ocremote.distribution.DistributionPolicy
import dev.minios.ocremote.domain.model.LocalRuntimeInstallation
import dev.minios.ocremote.domain.model.LocalRuntimeMaintenance
import dev.minios.ocremote.domain.model.LocalServerChannel
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

/** No Termux/package-manager/clipboard/filesystem/network access in this implementation. */
@Singleton
class LocalServerManager @Inject constructor(@ApplicationContext context: Context, json: Json) {
    internal val observations = LocalRuntimeObservationCache()
    internal suspend fun legacyProcessState(deadline: LocalRuntimeStartDeadline? = null): Result<String> = Result.failure(denied())
    internal suspend fun residentMemoryBytes(): Result<Long?> = Result.failure(denied())
    internal suspend fun updateLegacyServer(channel: LocalServerChannel, expectedVersion: String,
        upgradeToV2: Boolean = false): Result<String> = Result.failure(denied())
    internal suspend fun startExistingRuntime(callerContext: Context, configuration: LocalRuntimeLaunchConfiguration,
        expectedVersion: String, deadline: LocalRuntimeStartDeadline? = null,
        isCurrent: () -> Boolean): Result<String> = Result.failure(denied())
    internal suspend fun stopLegacyServer(configuration: LocalRuntimeLaunchConfiguration, isCurrent: () -> Boolean): Result<Unit> = Result.failure(denied())
    internal suspend fun installationObservation(configurationKey: String, force: Boolean): Result<LocalRuntimeSnapshot> = Result.failure(denied())
    companion object {
        const val LOCAL_SERVER_URL = "http://127.0.0.1:4096"
        const val DEFAULT_LOCAL_HOST = "127.0.0.1"
        const val DEFAULT_NO_PROXY_LIST = dev.minios.ocremote.data.network.DEFAULT_PROXY_EXCLUSIONS
    }

    private fun denied() = IllegalStateException("Local runtime management is unavailable in this distribution")
    fun getSetupCommand(channel: LocalServerChannel = LocalServerChannel.V1): String {
        DistributionPolicy.requireLocalRuntime()
        error("Unavailable")
    }
    fun isTermuxInstalled(): Boolean = false
    fun openTermux(callerContext: Context): Boolean = false
    suspend fun inspectInstallation(): Result<LocalRuntimeInstallation> = Result.failure(denied())
    internal suspend fun inspectRuntimeSnapshot(deadline: LocalRuntimeStartDeadline? = null): Result<LocalRuntimeSnapshot> = Result.failure(denied())
    suspend fun maintain(action: LocalRuntimeMaintenance, channel: LocalServerChannel): Boolean = false
    suspend fun isServerHealthy(username: String? = null, password: String? = null): Boolean = false
    internal suspend fun healthObservation(username: String?, password: String?,
        deadline: LocalRuntimeStartDeadline? = null) = LocalHealthObservation(false)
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
    ): Result<LocalRuntimeOwnedProcess> = Result.failure(denied())
    suspend fun stopServer(callerContext: Context, expectedAttemptId: String): Result<Unit> = Result.failure(denied())
}
