package dev.minios.ocremote.ui.screens.server

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** Resume only canceled setup/catalog initialization. Never captures a target or starts a call. */
internal class VoiceForegroundInitialization(
    private val scope: CoroutineScope,
    private val awaitReady: suspend () -> Unit,
    private val initialize: () -> Unit,
) {
    var opened = false
        private set
    private var foreground = true
    private var job: Job? = null

    fun open() { opened = true; schedule() }
    fun start() {
        if (foreground) return // Registering an observer on a started Activity replays ON_START.
        foreground = true
        if (opened) schedule()
    }
    fun stop() { foreground = false; job?.cancel() }
    fun close() { opened = false; job?.cancel() }

    private fun schedule() {
        job?.cancel()
        if (!foreground) return
        job = scope.launch {
            awaitReady()
            currentCoroutineContext().ensureActive()
            if (opened && foreground) initialize()
        }
    }
}
