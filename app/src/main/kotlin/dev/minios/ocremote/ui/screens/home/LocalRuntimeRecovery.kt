package dev.minios.ocremote.ui.screens.home

import dev.minios.ocremote.data.repository.LocalHealthObservation
import dev.minios.ocremote.data.repository.LocalRuntimeSnapshot
import dev.minios.ocremote.domain.model.LocalRuntimePresence

internal enum class LocalRuntimeRecovery { RUNNING, STOPPED, MISSING, UNAVAILABLE }

/** Disk discovery, controller availability and HTTP health answer different questions. */
internal fun localRuntimeRecovery(snapshot: LocalRuntimeSnapshot?, health: LocalHealthObservation): LocalRuntimeRecovery = when {
    health.healthy -> LocalRuntimeRecovery.RUNNING
    snapshot?.runningState in listOf("owned", "running") -> LocalRuntimeRecovery.RUNNING
    snapshot == null -> LocalRuntimeRecovery.UNAVAILABLE
    snapshot.installation.presence == LocalRuntimePresence.MISSING -> LocalRuntimeRecovery.MISSING
    snapshot.runningState == "stopped" && snapshot.installation.channel != null -> LocalRuntimeRecovery.STOPPED
    else -> LocalRuntimeRecovery.UNAVAILABLE
}
