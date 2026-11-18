package dev.minios.ocremote.ui.screens.chat

/**
 * Toggle mode activates only after a completed tap. A cancelled touch never starts or stops
 * deliberate recording. Snapshot the intent on DOWN so a late final cannot turn Stop into Start.
 */
internal class DictationTapGesture(
    private val state: () -> DictationState,
    private val activate: () -> Boolean,
) {
    private var downState: DictationState? = null

    fun down() {
        if (downState == null) downState = state()
    }

    fun up() {
        val initial = downState ?: return
        downState = null
        val current = state()
        if (initial.generation != current.generation) return
        val starting = initial.phase == DictationPhase.IDLE && current.phase == DictationPhase.IDLE
        val stopping = initial.phase.canStop() && current.phase.canStop()
        if (starting || stopping) activate()
    }

    fun cancel() {
        downState = null
    }

    private fun DictationPhase.canStop(): Boolean =
        this != DictationPhase.IDLE && this != DictationPhase.FINISHING
}
