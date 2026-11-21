package dev.minios.ocremote.data.voice

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*

/** The production libwebrtc adapter implements this seam; JVM fixtures exercise the actual handshake. */
internal interface VoiceRtcPeer {
    fun createEvents(spec: VoiceRtcChannelSpec)
    suspend fun offer(): String
    suspend fun answer(sdp: String)
    suspend fun connected()
    suspend fun eventsOpen()
    fun send(event: JsonObject): Boolean
    fun capture(enabled: Boolean)
    fun remoteAudio(enabled: Boolean)
}

internal class VoiceRtcHandshake(
    private val peer: VoiceRtcPeer,
    private val json: Json,
    private val engine: VoiceEngine,
    private val signaling: VoiceRtcSignaling,
    private val model: String?,
    private val session: JsonObject,
    private val current: () -> Boolean,
) {
    @Volatile var configured = false
        private set
    suspend fun connect(exchange: suspend (String) -> VoiceTicket) {
        checkCurrent()
        if (signaling == VoiceRtcSignaling.OPENAI_REALTIME &&
            (engine != VoiceEngine.REALTIME || model == null || !supportedRealtimePhoneModel(model)))
            throw VoiceFailure(VoiceFailure.Reason.UNSUPPORTED)
        if (signaling == VoiceRtcSignaling.OPENAI_LIVE && (engine != VoiceEngine.LIVE || model != "gpt-live-1"))
            throw VoiceFailure(VoiceFailure.Reason.UNSUPPORTED)
        peer.createEvents(signaling.channelSpec()) // Must precede offer/SDP application negotiation.
        val offer = peer.offer()
        checkCurrent()
        val ticket = exchange(offer)
        checkCurrent()
        if (ticket.type != "webrtc" || ticket.sdp.isNullOrBlank())
            throw VoiceFailure(VoiceFailure.Reason.PROTOCOL)
        peer.answer(ticket.sdp)
        checkCurrent()
        voiceStage(VoiceStage.RTC_CONNECT) { voiceTimeout(25_000) {
            peer.connected()
            peer.eventsOpen()
        } }
        checkCurrent()
    }

    suspend fun configure(
        receive: suspend () -> String,
        envelope: (JsonObject) -> Unit,
        rejectionCapture: VoiceRejectionCapture.Session? = null,
        linked: Boolean = false,
    ) = voiceStage(VoiceStage.RTC_SETUP) { voiceTimeout(25_000) {
        checkCurrent()
        if (engine == VoiceEngine.REALTIME && !peer.send(voiceSetup(engine, model.orEmpty(), session)))
            throw VoiceFailure(VoiceFailure.Reason.CONNECTION)
        while (true) {
            val raw = receive()
            checkCurrent()
            val event = voiceEvent(json, engine, raw, rejectionCapture = rejectionCapture)
            val root = voiceEnvelope(json, raw)
            checkLiveMode(root, linked)
            if (event.ready) {
                if (signaling == VoiceRtcSignaling.OPENAI_REALTIME) validateConfigured(root)
                if (signaling == VoiceRtcSignaling.OPENAI_LIVE) {
                    val actual = root["session"] as? JsonObject ?: bad()
                    if ((actual["id"] as? JsonPrimitive)?.content.isNullOrBlank()) bad()
                    if (actual["model"] != null && actual["model"] != JsonPrimitive(model)) bad()
                    val delegation = actual["delegation"] as? JsonObject
                    val expected = (session["delegation"] as? JsonObject)?.get("type")
                    if (delegation != null && delegation["type"] != expected) bad()
                }
                checkCurrent()
                configured = true
                envelope(root)
                return@voiceTimeout Unit
            }
            if (signaling != VoiceRtcSignaling.BROKER_NEGOTIATED) {
                // No coding work may be admitted by an unvalidated direct session.
                val type = (root["type"] as? JsonPrimitive)?.content.orEmpty()
                if (type.startsWith("response.") || type == "session.delegation.created") bad()
            } else envelope(root)
        }
        @Suppress("UNREACHABLE_CODE")
        Unit
    } }

    fun event(
        raw: String,
        linked: Boolean,
        envelope: (JsonObject, VoiceClientRejection?) -> Unit,
        rejectionCapture: VoiceRejectionCapture.Session? = null,
    ): VoiceEvent = voiceBoundary(VoiceStage.RTC_RECEIVE) {
        if (!current()) throw CancellationException("Voice configuration changed")
        val event = voiceEvent(json, engine, raw, allowLiveRejections = linked, rejectionCapture = rejectionCapture)
        val root = voiceEnvelope(json, raw)
        checkLiveMode(root, linked)
        envelope(root, event.rejection?.atStage(VoiceStage.RTC_RECEIVE))
        event
    }

    private fun checkLiveMode(root: JsonObject, linked: Boolean) {
        if (engine != VoiceEngine.LIVE) return
        val embedded = (session["delegation"] as? JsonObject)?.get("type") == JsonPrimitive("responses")
        if (root["type"] == JsonPrimitive("response.event") && (!linked || !embedded) ||
            !linked && root["type"] == JsonPrimitive("session.delegation.created"))
            throw VoiceFailure(VoiceFailure.Reason.UNSUPPORTED)
    }

    private fun validateConfigured(root: JsonObject) {
        val actual = root["session"] as? JsonObject ?: bad()
        if (actual["type"] != JsonPrimitive("realtime") || actual["model"] != JsonPrimitive(model)) bad()
        val expectedTools = session["tools"] as? JsonArray
        if (!expectedTools.isNullOrEmpty()) {
            fun names(tools: JsonArray) = tools.map {
                val tool = it as? JsonObject ?: bad()
                if (tool["type"] != JsonPrimitive("function")) bad()
                (tool["name"] as? JsonPrimitive)?.takeIf { name -> name.isString }?.content ?: bad()
            }
            val actualTools = actual["tools"] as? JsonArray ?: bad()
            if (actualTools.size != expectedTools.size || names(actualTools).toSet() != names(expectedTools).toSet()) bad()
        }
    }

    private suspend fun checkCurrent() {
        currentCoroutineContext().ensureActive()
        if (!current()) throw CancellationException("Voice configuration changed")
    }
    private fun bad(): Nothing = throw VoiceFailure(VoiceFailure.Reason.PROTOCOL,
        VoiceDiagnostic(VoiceStage.RTC_SETUP, VoiceFault.PROTOCOL))
}

/** A closed/stale gate cannot re-enable a real microphone track from a late mute callback. */
internal class VoiceRtcMediaGate(
    private val peer: VoiceRtcPeer,
    private val current: () -> Boolean,
    private val configured: () -> Boolean,
) {
    private var active = false
    private var closed = false
    private var muted = false
    @Synchronized fun attachRemote(beforeConfigured: Boolean, attach: (Boolean) -> Unit) {
        if (closed) return
        attach(current() && (active || beforeConfigured))
    }
    @Synchronized fun start(muted: Boolean) {
        if (closed || !current()) throw CancellationException("Voice configuration changed")
        if (!configured()) throw VoiceFailure(VoiceFailure.Reason.PROTOCOL)
        this.muted = muted
        active = true
        voiceBoundary(VoiceStage.AUDIO_CAPTURE) { peer.capture(!muted) }
        voiceBoundary(VoiceStage.AUDIO_PLAYBACK) { peer.remoteAudio(true) }
    }
    @Synchronized fun mute(value: Boolean) {
        muted = value
        if (!closed && active && current()) voiceBoundary(VoiceStage.AUDIO_CAPTURE) { peer.capture(!muted) }
    }
    @Synchronized fun close() {
        closed = true
        active = false
        try { peer.capture(false) } finally { peer.remoteAudio(false) }
    }
}
