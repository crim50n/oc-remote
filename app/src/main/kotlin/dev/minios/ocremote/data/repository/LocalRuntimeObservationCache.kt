package dev.minios.ocremote.data.repository

import dev.minios.ocremote.domain.model.LocalRuntimeInstallation
import dev.minios.ocremote.domain.model.LocalRuntimePresence
import dev.minios.ocremote.domain.model.LocalRuntimeProbeFailure
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Main-thread confined installation facts and last optional process measurement. Live HTTP health is never cached. */
internal class LocalRuntimeObservationCache(initialInstallation: LocalRuntimeInstallation? = null) {
    // Auto-start belongs to this app process, so returning Home cannot undo an explicit Stop.
    var autoStartConsumed = false
    var checkedAtMillis: Long? = null
        private set
    private val mutex = Mutex()
    private var key: String? = null
    private var generation = 0L
    private var observation: Result<LocalRuntimeSnapshot>? = null
    val hasObservation: Boolean get() = observation != null
    // A persisted installation is a display hint; it does not satisfy the first fresh probe.
    var snapshot: LocalRuntimeSnapshot? = initialInstallation?.let { LocalRuntimeSnapshot(it, null, "unknown") }
        private set

    fun rememberProcess(state: String, residentBytes: Long? = snapshot?.residentBytes) {
        snapshot = snapshot?.copy(runningState = state,
            residentBytes = residentBytes?.takeIf { state in listOf("owned", "running") })
        if (observation?.isSuccess == true) snapshot?.let { observation = Result.success(it) }
    }

    fun invalidate(forgetInstallation: Boolean = false) {
        generation++
        key = null
        observation = null
        if (forgetInstallation) {
            snapshot = null
            checkedAtMillis = null
        }
    }

    suspend fun read(
        environment: String,
        force: Boolean = false,
        probe: suspend () -> Result<LocalRuntimeSnapshot>,
    ): Result<LocalRuntimeSnapshot> = mutex.withLock {
        if (!force && key == environment) observation?.let { return@withLock it }
        val revision = generation
        var result = probe()
        currentCoroutineContext().ensureActive()
        if (revision == generation) {
            key = environment
            result.getOrNull()?.let { fresh ->
                // A script can successfully return JSON even though its inner version probe timed out.
                // Keep fresh process/lock facts, but do not erase a previously observed installation.
                val uncertain = fresh.installation.presence != LocalRuntimePresence.MISSING &&
                    fresh.installation.channel == null
                val known = snapshot?.installation?.takeIf { it.version != null }
                snapshot = if (uncertain && known != null) fresh.copy(installation = known.copy(
                    lifecycleBusy = fresh.installation.lifecycleBusy,
                    controllerReady = fresh.installation.controllerReady,
                    legacyLauncher = fresh.installation.legacyLauncher,
                    supportsV2Upgrade = fresh.installation.supportsV2Upgrade,
                )) else fresh
                if (uncertain) result = Result.failure(LocalRuntimeProbeException(LocalRuntimeProbeFailure.UNAVAILABLE))
                else checkedAtMillis = System.currentTimeMillis()
            }
            observation = result
        }
        result
    }
}
