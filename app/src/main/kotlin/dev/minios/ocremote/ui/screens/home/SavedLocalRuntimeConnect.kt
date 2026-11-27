package dev.minios.ocremote.ui.screens.home

import dev.minios.ocremote.R
import dev.minios.ocremote.data.repository.LocalHealthObservation
import dev.minios.ocremote.data.repository.LocalRuntimeSnapshot
import dev.minios.ocremote.data.repository.isPortableSyncServerUrl
import dev.minios.ocremote.data.repository.savedProfileRevision
import dev.minios.ocremote.domain.model.LocalRuntimeControlState
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.domain.model.hasSameConnectionIdentity

internal const val LOCAL_RUNTIME_RUN_COMMAND_PERMISSION = "com.termux.permission.RUN_COMMAND"

internal fun isManagedLocalEndpoint(server: ServerConfig): Boolean =
    !isPortableSyncServerUrl(server.url)

/** Home and the local upsert use the first normalized endpoint match as the managed profile. */
internal fun currentSavedLocalProfile(expected: ServerConfig, profiles: List<ServerConfig>): ServerConfig? {
    val revision = expected.savedProfileRevision() ?: return null
    val current = profiles.singleOrNull { it.id == expected.id } ?: return null
    return current.takeIf {
        it.savedProfileRevision() == revision && it.hasSameConnectionIdentity(expected) &&
            profiles.firstOrNull(::isManagedLocalEndpoint)?.id == it.id
    }
}

internal fun usesManagedLocalConnect(server: ServerConfig, localRuntimeSupported: Boolean): Boolean =
    localRuntimeSupported && isManagedLocalEndpoint(server)

/**
 * Explicit Connect only. HTTP evidence is checked before requesting Termux permission; a process
 * is never started on an incomplete/stale inspection or for a profile that changed in the meantime.
 */
internal suspend fun connectSavedLocalRuntime(
    isCurrent: suspend () -> Boolean,
    observeHealth: suspend () -> LocalHealthObservation,
    termuxInstalled: () -> Boolean,
    requestPermission: suspend () -> Boolean,
    inspect: suspend () -> LocalRuntimeSnapshot,
    start: suspend (LocalRuntimeSnapshot) -> String?,
    attach: suspend () -> String?,
    message: (Int) -> String,
): String? {
    fun stale() = message(R.string.session_link_unavailable)
    if (!isCurrent()) return stale()
    val health = observeHealth()
    if (!isCurrent()) return stale()
    if (health.healthy) return attach()
    if (health.httpStatus in listOf(401, 403)) return message(R.string.home_server_auth_failed)
    if (!termuxInstalled()) return message(R.string.home_local_status_unavailable)
    val allowed = requestPermission()
    if (!isCurrent()) return stale()
    if (!allowed) return message(R.string.home_local_permission_required)
    val snapshot = inspect()
    if (!isCurrent()) return stale()
    return when (localRuntimeRecovery(snapshot, health)) {
        LocalRuntimeRecovery.RUNNING -> {
            val latest = observeHealth()
            if (!isCurrent()) stale()
            else if (latest.healthy) attach()
            else if (latest.httpStatus in listOf(401, 403)) message(R.string.home_server_auth_failed)
            else message(R.string.local_runtime_running_unreachable)
        }
        LocalRuntimeRecovery.MISSING -> message(R.string.home_local_status_needs_setup)
        LocalRuntimeRecovery.UNAVAILABLE -> message(R.string.local_runtime_control_unavailable)
        LocalRuntimeRecovery.STOPPED -> {
            val control = LocalRuntimeControlState(installed = snapshot.installation, processState = snapshot.runningState)
            if (control.canStart) start(snapshot) else message(R.string.local_runtime_maintenance_unavailable)
        }
    }
}
