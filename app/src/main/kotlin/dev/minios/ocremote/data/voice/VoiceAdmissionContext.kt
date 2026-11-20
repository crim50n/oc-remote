package dev.minios.ocremote.data.voice

import kotlinx.coroutines.currentCoroutineContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Local request authority only: never serialize this gate into provider input or saved state.
 * A newer user input refuses a new action, but does not cancel an already admitted task or read.
 */
internal class VoiceAdmissionContext(val current: () -> Boolean) :
    AbstractCoroutineContextElement(VoiceAdmissionContext) {
    companion object Key : CoroutineContext.Key<VoiceAdmissionContext>
}

/** Native UI actions without a voice request context have their own explicit user authorization. */
internal suspend fun voiceAdmissionCurrent(): () -> Boolean =
    currentCoroutineContext()[VoiceAdmissionContext]?.current ?: { true }

internal suspend fun voiceRequireCurrentAdmission() {
    if (!voiceAdmissionCurrent().invoke())
        throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.NEW_INPUT_BEFORE_ADMISSION)
}
