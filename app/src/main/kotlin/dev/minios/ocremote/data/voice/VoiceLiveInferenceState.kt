package dev.minios.ocremote.data.voice

/** Inference can sleep while the connected session continues to accept backend commands. */
internal data class VoiceLiveInferenceState(val standby: Boolean, val commandsReady: Boolean)

internal class VoiceLiveInferenceStateTracker(waitingForSpeech: Boolean) {
    var state = VoiceLiveInferenceState(standby = waitingForSpeech, commandsReady = false)
        private set

    fun observe(type: String, configured: Boolean): VoiceLiveInferenceState? {
        val next = VoiceLiveInferenceState(
            standby = when (type) {
                "session.paused" -> true
                "session.resumed" -> false
                else -> state.standby
            },
            commandsReady = configured,
        )
        if (next == state) return null
        state = next
        return next
    }
}
