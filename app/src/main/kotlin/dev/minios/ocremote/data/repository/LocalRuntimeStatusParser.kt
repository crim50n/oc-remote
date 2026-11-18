package dev.minios.ocremote.data.repository

import dev.minios.ocremote.domain.model.LocalRuntimeInstallation
import dev.minios.ocremote.domain.model.LocalRuntimeIssue
import dev.minios.ocremote.domain.model.LocalRuntimeIssueStage
import dev.minios.ocremote.domain.model.LocalRuntimeIssueReason
import dev.minios.ocremote.domain.model.LocalRuntimeIssuePhase
import dev.minios.ocremote.domain.model.LocalRuntimeIssueType
import dev.minios.ocremote.domain.model.LocalRuntimePresence
import dev.minios.ocremote.domain.model.LocalRuntimeProbeFailure
import dev.minios.ocremote.domain.model.LocalServerChannel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

internal data class LocalRuntimeSnapshot(
    val installation: LocalRuntimeInstallation,
    val ownedProcess: LocalRuntimeOwnedProcess?,
    val runningState: String,
    val availableBytes: Long? = null,
    val residentBytes: Long? = null,
)

/** Numeric callback metadata is safe to retain; command output and arbitrary stderr are not. */
internal class LocalRuntimeProbeException(
    val reason: LocalRuntimeProbeFailure,
    val exitCode: Int? = null,
    val resultCode: Int? = null,
    val issue: LocalRuntimeIssue = localRuntimeProbeIssue(reason, exitCode, resultCode),
) : Exception(issue.diagnostic())

internal fun parseLocalRuntimeSnapshot(json: Json, text: String): LocalRuntimeSnapshot {
    require(text.length <= 65_536)
    val obj = json.parseToJsonElement(text) as? JsonObject ?: error("Invalid runtime status")
    require((obj["schemaVersion"] as? JsonPrimitive)?.takeUnless { it.isString }?.contentOrNull == "1")
    // Disk uncertainty must not erase a separately verified live owner observation.
    val installed = runCatching { parseLocalInstallation(json, text) }.getOrDefault(LocalRuntimeInstallation())
    val owned = if (obj.string("running") == "owned") parseLocalOwner(obj["owner"] as? JsonObject) else null
    val available = (obj["availableBytes"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it >= 0 }
    return LocalRuntimeSnapshot(installed, owned,
        obj.string("running")?.takeIf { it in listOf("owned", "running", "stopped", "unknown") } ?: "unknown", available)
}

internal fun parseLocalStartAcknowledgement(
    json: Json, text: String, attemptId: String, channel: LocalServerChannel,
): LocalRuntimeOwnedProcess = try {
    readLocalStartAcknowledgement(json, text, attemptId, channel)
} catch (e: LocalRuntimeIssueException) {
    throw e
} catch (_: Exception) {
    throw LocalRuntimeIssueException(LocalRuntimeIssue(LocalRuntimeIssueStage.CALLBACK,
        LocalRuntimeIssueReason.INVALID_RECEIPT, LocalRuntimeIssuePhase.RECEIPT, LocalRuntimeIssueType.TERMUX))
}

private fun readLocalStartAcknowledgement(
    json: Json, text: String, attemptId: String, channel: LocalServerChannel,
): LocalRuntimeOwnedProcess {
    require(text.length <= 65_536)
    val obj = json.parseToJsonElement(text) as? JsonObject ?: error("Invalid start acknowledgement")
    require((obj["schemaVersion"] as? JsonPrimitive)?.takeUnless { it.isString }?.contentOrNull == "1")
    if (obj.string("operation") == "start" && obj.string("requestId") == attemptId &&
        obj.string("result") in listOf("failed", "rejected", "cancelled")) {
        throw LocalRuntimeIssueException(LocalRuntimeIssue(LocalRuntimeIssueStage.CALLBACK,
            LocalRuntimeIssueReason.COMMAND_REFUSED, LocalRuntimeIssuePhase.RECEIPT, LocalRuntimeIssueType.SHELL))
    }
    require(obj.string("operation") == "start" && obj.string("result") == "started" && obj.string("requestId") == attemptId)
    val owner = parseLocalOwner(obj["owner"] as? JsonObject) ?: error("No accepted process owner")
    require(owner.attemptId == attemptId && owner.channel == channel && obj.string("channel") == channel.argument &&
        obj.string("version") == owner.version && obj.string("profile") == owner.profile)
    return owner
}

private fun JsonObject.string(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

private fun parseLocalOwner(obj: JsonObject?): LocalRuntimeOwnedProcess? {
    obj ?: return null
    if (obj.string("phase") != "running") return null
    val requestId = obj.string("requestId")?.takeIf { it.matches(Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,63}")) } ?: return null
    val channel = LocalServerChannel.entries.find { it.argument == obj.string("channel") } ?: return null
    val version = obj.string("version")?.takeIf { LocalServerChannel.fromVersion(it) == channel } ?: return null
    val pid = (obj["pid"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it > 0 } ?: return null
    val ticks = obj.string("startTicks")?.takeIf { it.matches(Regex("[0-9]{1,20}")) } ?: return null
    val boot = obj.string("bootId")?.takeIf { it.matches(Regex("[0-9a-fA-F]{8}-(?:[0-9a-fA-F]{4}-){3}[0-9a-fA-F]{12}")) } ?: return null
    val hash = obj.string("cmdlineSha256")?.takeIf { it.matches(Regex("[0-9a-fA-F]{64}")) } ?: return null
    val profile = obj.string("profile")?.takeIf {
        it == channel.argument || it == "legacy-${channel.argument}" ||
            (channel == LocalServerChannel.V2 && it in listOf("v1", "legacy-v1"))
    } ?: return null
    return LocalRuntimeOwnedProcess(requestId, channel, version, pid, ticks, boot, hash, profile)
}

internal fun parseLocalInstallation(json: Json, text: String): LocalRuntimeInstallation {
    require(text.length <= 65_536)
    val obj = json.parseToJsonElement(text) as? JsonObject ?: error("Invalid runtime status")
    fun string(key: String) = (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    require((obj["schemaVersion"] as? JsonPrimitive)?.takeUnless { it.isString }?.contentOrNull == "1")
    val present = (obj["installed"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
    val presence = when (present) {
        true -> LocalRuntimePresence.PRESENT
        false -> if (string("source") == "missing" && string("integrity") == "missing") LocalRuntimePresence.MISSING else LocalRuntimePresence.UNKNOWN
        null -> LocalRuntimePresence.UNKNOWN
    }
    val ready = if ("controllerReady" in obj) {
        (obj["controllerReady"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull == true
    } else true // Existing schema-1 managed controller.
    val base = LocalRuntimeInstallation(presence = presence, controllerReady = ready,
        legacyLauncher = !ready && (obj["legacyLauncher"] as? JsonPrimitive)?.booleanOrNull == true,
        supportsV2Upgrade = ready && (obj["supportsV2Upgrade"] as? JsonPrimitive)?.booleanOrNull == true)
    if ((obj["busy"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull == true) return base.copy(lifecycleBusy = true)
    if (string("integrity") != "ok" || string("source") !in listOf("managed", "legacy") ||
        (obj["busy"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull != false ||
        (obj["installed"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull != true) return base
    val version = string("version")?.takeIf { it.length <= 80 }
    val channel = LocalServerChannel.entries.find { it.argument == string("channel") }
    val observed = LocalServerChannel.fromVersion(version)
    require(channel != null && observed == channel) { "Conflicting installation status" }
    // Only the verified script's disk observation can establish an installed branch.
    return base.copy(version = version, channel = channel ?: observed, source = string("source")?.take(80))
}

internal data class LocalHealthObservation(val healthy: Boolean, val version: String? = null, val httpStatus: Int? = null)

internal fun parseLocalHealth(json: Json, text: String): LocalHealthObservation {
    require(text.length <= 16_384)
    val obj = json.parseToJsonElement(text) as? JsonObject ?: return LocalHealthObservation(false)
    val version = (obj["version"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        ?.takeIf { it.length <= 80 && LocalServerChannel.fromVersion(it) != null }
    return LocalHealthObservation((obj["healthy"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull == true, version)
}

internal fun parseLocalV2Info(json: Json, text: String): LocalHealthObservation {
    require(text.length <= 16_384)
    val obj = json.parseToJsonElement(text) as? JsonObject ?: return LocalHealthObservation(false)
    val version = (obj["version"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    return if (LocalServerChannel.fromVersion(version) == LocalServerChannel.V2) LocalHealthObservation(true, version)
    else LocalHealthObservation(false)
}
