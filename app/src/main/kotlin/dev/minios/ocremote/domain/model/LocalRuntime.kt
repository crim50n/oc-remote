package dev.minios.ocremote.domain.model

enum class LocalServerChannel(val argument: String, val major: Int) {
    V1("v1", 1),
    V2("v2", 2);

    companion object {
        // Preserve the previous V1 default without claiming that V1 is installed.
        fun fromPreference(value: String?): LocalServerChannel = entries.find { it.argument == value } ?: V1
        fun fromVersion(value: String?): LocalServerChannel? = when {
            value?.matches(Regex("1\\.\\d+\\.\\d+(?:[-+][0-9A-Za-z.-]+)?")) == true -> V1
            value?.matches(Regex("2\\.\\d+\\.\\d+(?:[-+][0-9A-Za-z.-]+)?")) == true -> V2
            else -> null
        }
    }
}

/** Observations from the Termux status bridge; never synthesized from the preference or health. */
enum class LocalRuntimePresence { UNKNOWN, MISSING, PRESENT }
enum class LocalRuntimeProbeFailure { PERMISSION_DENIED, TIMEOUT, COMMAND_REJECTED, INVALID_STATUS, UNAVAILABLE }

data class LocalRuntimeInstallation(
    val version: String? = null,
    val channel: LocalServerChannel? = null,
    val source: String? = null,
    val lifecycleBusy: Boolean = false,
    val presence: LocalRuntimePresence = if (channel != null) LocalRuntimePresence.PRESENT else LocalRuntimePresence.UNKNOWN,
    val controllerReady: Boolean = channel != null,
    val legacyLauncher: Boolean = false,
    val supportsV2Upgrade: Boolean = false,
)

enum class LocalRuntimeMaintenance { INSTALL, UPDATE, UPGRADE_V2, REFRESH_CONTROL }

data class LocalRuntimeControlState(
    val selected: LocalServerChannel = LocalServerChannel.V1,
    val installed: LocalRuntimeInstallation = LocalRuntimeInstallation(),
    val runningVersion: String? = null,
    val busy: Boolean = false,
    val checking: Boolean = false,
    val ownedRunning: Boolean = false,
    val legacyRunning: Boolean = false,
    val legacyOffline: Boolean = false,
    val processState: String = "unknown",
) {
    val usesLegacyControl: Boolean get() = !installed.controllerReady && installed.source == "legacy"
    val canUpdate: Boolean get() = !busy && !checking && !installed.lifecycleBusy && installed.channel != null &&
        (installed.controllerReady || (usesLegacyControl && installed.version != null))
    val canUpgradeToV2: Boolean get() = canUpdate && installed.channel == LocalServerChannel.V1 &&
        (usesLegacyControl || installed.supportsV2Upgrade)
    val canStart: Boolean get() = !busy && !installed.lifecycleBusy && installed.version != null &&
        installed.channel != null && runningVersion == null &&
        ((installed.controllerReady && processState == "stopped") || (usesLegacyControl && processState !in listOf("running", "owned", "ambiguous")))
    val canStop: Boolean get() = !busy && (ownedRunning || legacyRunning || runningVersion != null ||
        processState in listOf("owned", "running", "ambiguous") ||
        (installed.version != null && processState in listOf("unknown", "unavailable", "occupied")))
    fun allows(action: LocalRuntimeMaintenance): Boolean = when (action) {
        LocalRuntimeMaintenance.INSTALL -> !busy && !checking && !installed.lifecycleBusy && installed.presence == LocalRuntimePresence.MISSING
        LocalRuntimeMaintenance.UPDATE -> canUpdate
        LocalRuntimeMaintenance.UPGRADE_V2 -> canUpgradeToV2
        LocalRuntimeMaintenance.REFRESH_CONTROL -> !busy && !checking && !installed.lifecycleBusy
    }
}
