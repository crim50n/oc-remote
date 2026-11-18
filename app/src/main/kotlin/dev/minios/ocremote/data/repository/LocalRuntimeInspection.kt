package dev.minios.ocremote.data.repository

import dev.minios.ocremote.domain.model.LocalRuntimeProbeFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import dev.minios.ocremote.domain.model.LocalServerChannel

/** Captured for dispatch; never log or retain credentials in the observation cache. */
internal data class LocalRuntimeLaunchConfiguration(
    val channel: LocalServerChannel,
    val proxyEnabled: Boolean,
    val proxyUrl: String,
    val noProxy: String,
    val allowLan: Boolean,
    val username: String,
    val password: String,
    val background: Boolean,
    val timeoutSec: Int,
) {
    fun observationKey(): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        listOf(channel.argument, proxyEnabled.toString(), proxyUrl, noProxy, allowLan.toString(),
            username, password, background.toString(), timeoutSec.toString()).forEach { value ->
            val bytes = value.toByteArray(Charsets.UTF_8)
            digest.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.size).array())
            digest.update(bytes)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

/** Callback failures and unavailable commands must never become an absent-installation snapshot. */
internal suspend fun inspectLocalRuntime(
    json: Json,
    output: suspend () -> String,
): Result<LocalRuntimeSnapshot> = try {
    val text = output()
    Result.success(try {
        parseLocalRuntimeSnapshot(json, text)
    } catch (_: Exception) {
        throw LocalRuntimeProbeException(LocalRuntimeProbeFailure.INVALID_STATUS)
    })
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    val issue = localRuntimeIssue(e)
    Result.failure(if (e is LocalRuntimeProbeException) e else LocalRuntimeProbeException(
        if (issue.reason == dev.minios.ocremote.domain.model.LocalRuntimeIssueReason.PERMISSION_DENIED)
            LocalRuntimeProbeFailure.PERMISSION_DENIED else LocalRuntimeProbeFailure.UNAVAILABLE,
        issue = issue,
    ))
}

/** Only allowlisted failure types and numeric callback metadata reach persistent diagnostics. */
internal fun localRuntimeFailureDiagnostic(error: Throwable): String = localRuntimeIssue(error).diagnostic()

internal suspend fun awaitLocalRuntimeCommand(timeoutMs: Long, result: suspend () -> String?): String =
    withTimeoutOrNull(timeoutMs) {
        result() ?: throw LocalRuntimeProbeException(LocalRuntimeProbeFailure.COMMAND_REJECTED)
    } ?: throw LocalRuntimeProbeException(LocalRuntimeProbeFailure.TIMEOUT)
