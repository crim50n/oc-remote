package dev.minios.ocremote.data.voice

internal enum class VoiceRtcSignaling { BROKER_NEGOTIATED, OPENAI_REALTIME, OPENAI_LIVE }
internal data class VoiceRtcChannelSpec(
    val label: String = "oai-events",
    val negotiated: Boolean,
    val id: Int?,
    val ordered: Boolean = true,
)

internal fun VoiceRtcSignaling.channelSpec() = when (this) {
    VoiceRtcSignaling.BROKER_NEGOTIATED -> VoiceRtcChannelSpec(negotiated = true, id = 4)
    VoiceRtcSignaling.OPENAI_REALTIME, VoiceRtcSignaling.OPENAI_LIVE -> VoiceRtcChannelSpec(negotiated = false, id = null)
}

/** Explicit transport selection, never a retry/fallback or credential/model substitution. */
internal sealed interface VoiceMediaPlan {
    data class Rtc(val signaling: VoiceRtcSignaling) : VoiceMediaPlan
    data object Socket : VoiceMediaPlan
}

internal suspend fun <T> VoiceMediaPlan.dispatch(
    rtc: suspend (VoiceRtcSignaling) -> T,
    socket: suspend () -> T,
): T = when (this) {
    is VoiceMediaPlan.Rtc -> rtc(signaling)
    VoiceMediaPlan.Socket -> socket()
}

internal fun voiceMediaPlan(source: VoiceCredentialSource, model: String, transport: String): VoiceMediaPlan {
    val engine = VoiceEngine.of(model) ?: throw VoiceFailure(VoiceFailure.Reason.UNSUPPORTED)
    if (source == VoiceCredentialSource.PHONE_OPENAI_KEY) {
        if (model !in OpenAiPhoneVoiceApi.SUPPORTED_MODELS || transport != "webrtc")
            throw VoiceFailure(VoiceFailure.Reason.UNSUPPORTED)
        return VoiceMediaPlan.Rtc(if (engine == VoiceEngine.LIVE) VoiceRtcSignaling.OPENAI_LIVE
            else VoiceRtcSignaling.OPENAI_REALTIME)
    }
    if (transport !in engine.transports) throw VoiceFailure(VoiceFailure.Reason.UNSUPPORTED)
    return if (transport == "webrtc") VoiceMediaPlan.Rtc(VoiceRtcSignaling.BROKER_NEGOTIATED)
        else VoiceMediaPlan.Socket
}
