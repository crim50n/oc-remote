package dev.minios.ocremote.ui.screens.server

import dev.minios.ocremote.data.voice.VoiceModel
import dev.minios.ocremote.data.voice.VoiceEngine
import dev.minios.ocremote.data.voice.VoiceFailure
import dev.minios.ocremote.data.voice.VoiceProviderReason
import dev.minios.ocremote.data.voice.voiceDiagnostic

/** Call evidence belongs to the current credential/server revision, not the model globally. */
enum class VoiceModelCallStatus { CONNECTED, ACCESS_DENIED, UNAVAILABLE, FAILED }
internal fun VoiceModelCallStatus?.blocked() = this == VoiceModelCallStatus.ACCESS_DENIED || this == VoiceModelCallStatus.UNAVAILABLE

internal fun voiceModelCallFailure(error: Exception): VoiceModelCallStatus {
    val detail = voiceDiagnostic(error).providerDetail
    return when {
        error is VoiceFailure && error.reason == VoiceFailure.Reason.MODEL_ACCESS_DENIED -> VoiceModelCallStatus.ACCESS_DENIED
        detail?.reason == VoiceProviderReason.MODEL_UNAVAILABLE -> VoiceModelCallStatus.UNAVAILABLE
        detail?.reason == VoiceProviderReason.MODEL_ACCESS_DENIED -> VoiceModelCallStatus.ACCESS_DENIED
        else -> VoiceModelCallStatus.FAILED // A timeout, bad parameter or microphone failure is NOT an entitlement verdict.
    }
}

internal fun primaryVoiceModels(models: List<VoiceModel>, selected: String?, results: Map<String, VoiceModelCallStatus>): List<VoiceModel> {
    val preferred = setOf("gpt-live-1", "gpt-realtime-2.1")
    val primary = models.filter { it.model == selected || results[it.model] == VoiceModelCallStatus.CONNECTED ||
        it.available && (it.model in preferred || VoiceEngine.of(it.model) in setOf(VoiceEngine.GEMINI, VoiceEngine.GROK)) }
    // A broker with a different catalog still has a usable picker. Never fabricate missing IDs.
    return if (primary.isNotEmpty()) primary else models.filter { VoiceEngine.of(it.model) != null }
        .sortedByDescending { it.available }.take(2)
}
