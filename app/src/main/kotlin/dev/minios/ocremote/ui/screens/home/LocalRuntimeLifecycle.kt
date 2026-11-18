package dev.minios.ocremote.ui.screens.home

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Release the lifecycle guard after every finally block, then drain deferred configuration probes. */
internal class LocalRuntimeLifecycle(
    private val scope: CoroutineScope,
    private val finished: () -> Unit,
) {
    private var job: Job? = null
    val isActive: Boolean get() = job?.isActive == true

    fun launch(block: suspend CoroutineScope.() -> Unit) {
        if (isActive) return
        val next = scope.launch(start = CoroutineStart.LAZY, block = block)
        job = next
        next.invokeOnCompletion {
            if (job === next) {
                job = null
                finished()
            }
        }
        next.start()
    }
}
