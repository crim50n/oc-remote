package dev.minios.ocremote.ui.screens.home

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Main-thread confined: coalesce settings/resume checks and replace retired observations. */
internal class LocalRuntimeRefreshQueue(
    private val scope: CoroutineScope,
    private val allowed: () -> Boolean,
    private val refresh: suspend () -> Unit,
    private val finished: () -> Unit,
) {
    private var job: Job? = null
    private var requested = false

    fun request() {
        requested = true
        drain()
    }

    /** Call when lifecycle/maintenance releases its guard. Do not spin while blocked. */
    fun drain() {
        if (!requested || !allowed()) return
        if (job?.isActive == true) return
        val next = scope.launch(start = CoroutineStart.LAZY) {
            while (requested && allowed()) {
                requested = false
                refresh()
            }
        }
        job = next
        next.invokeOnCompletion {
            if (job === next) {
                job = null
                finished()
            }
        }
        next.start()
    }

    fun cancel() {
        requested = false
        job?.cancel()
    }
}
