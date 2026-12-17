package dev.minios.ocremote.data.voice

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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
    val waitsForSpeech = engine == VoiceEngine.LIVE && signaling == VoiceRtcSignaling.OPENAI_LIVE &&
        (session["wake_policy"] as? JsonObject)?.get("type") == JsonPrimitive("speech")
    private val inference = VoiceLiveInferenceStateTracker(waitsForSpeech)
    val inferenceState get() = inference.state
    private val directLive = engine == VoiceEngine.LIVE && signaling == VoiceRtcSignaling.OPENAI_LIVE
    private val delegationMode = (session["delegation"] as? JsonObject)?.get("type")
    private var responsesRejected = false
    @Volatile private var connectionReady = false
    private var liveReceipt: VoiceLiveSessionReceipt? = null
    @Volatile var configured = false
        private set
    // HTTP has already created this exact Live session; speech must reach its VAD before first wake.
    val captureReady get() = configured || waitsForSpeech && connectionReady

    suspend fun connect(exchange: suspend (String) -> VoiceTicket) {
        checkCurrent()
        if (signaling == VoiceRtcSignaling.OPENAI_REALTIME &&
            (engine != VoiceEngine.REALTIME || model == null || !supportedRealtimePhoneModel(model)))
            throw VoiceFailure(VoiceFailure.Reason.UNSUPPORTED)
        if (signaling == VoiceRtcSignaling.OPENAI_LIVE &&
            (engine != VoiceEngine.LIVE || model == null || !supportedLivePhoneModel(model)))
            throw VoiceFailure(VoiceFailure.Reason.UNSUPPORTED)
        peer.createEvents(signaling.channelSpec()) // Must precede offer/SDP application negotiation.
        val offer = peer.offer()
        checkCurrent()
        val ticket = exchange(offer)
        checkCurrent()
        if (ticket.type != "webrtc" || ticket.sdp.isNullOrBlank())
            throw VoiceFailure(VoiceFailure.Reason.PROTOCOL)
        if (signaling == VoiceRtcSignaling.OPENAI_LIVE) ticket.liveReceipt?.let { receipt ->
            if (!receipt.matches(model, session, offer, ticket.sdp)) bad()
            liveReceipt = receipt
        }
        peer.answer(ticket.sdp)
        checkCurrent()
        voiceStage(VoiceStage.RTC_CONNECT) { voiceTimeout(25_000) {
            peer.connected()
            peer.eventsOpen()
        } }
        checkCurrent()
        connectionReady = true
    }

    suspend fun configure(
        receive: suspend () -> String,
        envelope: (JsonObject) -> Unit,
        rejectionCapture: VoiceRejectionCapture.Session? = null,
        linked: Boolean = false,
        inferenceState: (VoiceLiveInferenceState) -> Unit = {},
        transcript: (VoiceTranscriptUpdate) -> Unit = {},
        responsesUnavailable: () -> Unit = {},
    ) = voiceStage(VoiceStage.RTC_SETUP) {
        if (waitsForSpeech && connectionReady) coroutineScope {
            // A quiet, connected session may wait indefinitely for its first speech wake.
            // Keep one cancellable receive; timing out receive itself can lose a dequeued event.
            val setupScope = this
            val validity = launch {
                while (isActive) {
                    delay(1_000)
                    if (!current()) setupScope.cancel("Voice configuration changed")
                }
            }
            try { awaitConfigured(receive, envelope, rejectionCapture, linked, inferenceState, transcript, responsesUnavailable) }
            finally { validity.cancel() }
        } else voiceTimeout(25_000) {
            awaitConfigured(receive, envelope, rejectionCapture, linked, inferenceState, transcript, responsesUnavailable)
        }
    }

    private suspend fun awaitConfigured(
        receive: suspend () -> String,
        envelope: (JsonObject) -> Unit,
        rejectionCapture: VoiceRejectionCapture.Session?,
        linked: Boolean,
        inferenceState: (VoiceLiveInferenceState) -> Unit,
        transcript: (VoiceTranscriptUpdate) -> Unit,
        responsesUnavailable: () -> Unit,
    ) {
        checkCurrent()
        if (engine == VoiceEngine.REALTIME && !peer.send(voiceSetup(engine, model.orEmpty(), session)))
            throw VoiceFailure(VoiceFailure.Reason.CONNECTION)
        while (true) {
            val raw = receive()
            checkCurrent()
            val event = voiceEvent(json, engine, raw, rejectionCapture = rejectionCapture,
                allowLiveResponsesUnavailable = ownsDirectResponses(linked))
            val root = voiceEnvelope(json, raw)
            if (retireResponses(event, responsesUnavailable) || ignoreDelegation(root, linked)) continue
            checkLiveMode(root, linked)
            val resumed = root["type"] == JsonPrimitive("session.resumed")
            // Speech-wake readiness can arrive without a resolved session.started payload.
            // Trust it only on the exact peer/configuration accepted by our own HTTP API.
            if (event.ready || waitsForSpeech && liveReceipt != null && resumed) {
                if (signaling == VoiceRtcSignaling.OPENAI_REALTIME) validateConfigured(root)
                if (event.ready && signaling == VoiceRtcSignaling.OPENAI_LIVE) validateLiveStarted(root)
                checkCurrent()
                configured = true
                observeInference(root, inferenceState)
                envelope(root)
                return
            }
            if (signaling != VoiceRtcSignaling.BROKER_NEGOTIATED) {
                // No coding work may be admitted by an unvalidated direct session.
                val type = (root["type"] as? JsonPrimitive)?.content.orEmpty()
                if (type.startsWith("response.") || type == "session.delegation.created") bad()
                if (waitsForSpeech && event.transcript.isNotEmpty()) {
                    // Preserve first-wake ASR for the pump, which starts only after validation.
                    envelope(root)
                    event.transcript.forEach { checkCurrent(); transcript(it) }
                }
            } else envelope(root)
            observeInference(root, inferenceState)
        }
    }

    fun event(
        raw: String,
        linked: Boolean,
        envelope: (JsonObject, VoiceClientRejection?) -> Unit,
        rejectionCapture: VoiceRejectionCapture.Session? = null,
        inferenceState: (VoiceLiveInferenceState) -> Unit = {},
        responsesUnavailable: () -> Unit = {},
    ): VoiceEvent = voiceBoundary(VoiceStage.RTC_RECEIVE) {
        if (!current()) throw CancellationException("Voice configuration changed")
        val event = voiceEvent(json, engine, raw, allowLiveRejections = linked, rejectionCapture = rejectionCapture,
            allowLiveResponsesUnavailable = ownsDirectResponses(linked))
        val root = voiceEnvelope(json, raw)
        if (retireResponses(event, responsesUnavailable) || ignoreDelegation(root, linked)) return@voiceBoundary VoiceEvent()
        checkLiveMode(root, linked)
        if (signaling == VoiceRtcSignaling.OPENAI_LIVE && root["type"] == JsonPrimitive("session.started"))
            validateLiveStarted(root) // Also validate a late started after trusted first-resume readiness.
        observeInference(root, inferenceState)
        envelope(root, event.rejection?.atStage(VoiceStage.RTC_RECEIVE))
        event
    }

    private fun ownsDirectResponses(linked: Boolean) = directLive && linked && delegationMode == JsonPrimitive("responses")

    private fun retireResponses(event: VoiceEvent, responsesUnavailable: () -> Unit): Boolean {
        val rejection = event.rejection?.takeIf { it.responsesUnavailable } ?: return false
        if (!responsesRejected) {
            responsesRejected = true
            val stage = if (configured) VoiceStage.RTC_RECEIVE else VoiceStage.RTC_SETUP
            dev.minios.ocremote.logging.AppLogger.i("Voice", "Embedded Live Responses unavailable; keeping audio " +
                rejection.atStage(stage).diagnostic.fields())
            responsesUnavailable()
        }
        return true
    }

    private fun ignoreDelegation(root: JsonObject, linked: Boolean): Boolean {
        if (!directLive) return false
        val type = (root["type"] as? JsonPrimitive)?.content ?: return false
        // Never forward backend work after rejection. A voice-only session has no tool owner:
        // discard benign client delegation metadata instead of treating it as an audio failure.
        return responsesRejected && (type.startsWith("response.") || type == "session.delegation.created") ||
            !linked && delegationMode == JsonPrimitive("client") && type == "session.delegation.created" &&
            (root["delegation"] as? JsonObject)?.get("target") == JsonPrimitive("client")
    }

    private fun observeInference(root: JsonObject, changed: (VoiceLiveInferenceState) -> Unit) {
        if (engine != VoiceEngine.LIVE) return
        val type = (root["type"] as? JsonPrimitive)?.content.orEmpty()
        inference.observe(type, configured)?.let(changed)
    }

    private fun checkLiveMode(root: JsonObject, linked: Boolean) {
        if (engine != VoiceEngine.LIVE) return
        val embedded = delegationMode == JsonPrimitive("responses")
        if (root["type"] == JsonPrimitive("response.event") && (!linked || !embedded) ||
            !linked && root["type"] == JsonPrimitive("session.delegation.created"))
            throw VoiceFailure(VoiceFailure.Reason.UNSUPPORTED)
    }

    private fun validateLiveStarted(root: JsonObject) {
        val actual = root["session"] as? JsonObject ?: bad()
        val id = actual["id"] as? JsonPrimitive ?: bad()
        if (!id.isString || id.content.isBlank()) bad()
        if (actual["model"] != null && actual["model"] != JsonPrimitive(model)) bad()
        if (actual["delegation"] != null) {
            val delegation = actual["delegation"] as? JsonObject ?: bad()
            val expected = (session["delegation"] as? JsonObject)?.get("type")
            if (delegation["type"] != expected) bad()
        }
        if (liveReceipt?.matchesStarted(actual) == false) bad()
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
        VoiceDiagnostic(if (configured) VoiceStage.RTC_RECEIVE else VoiceStage.RTC_SETUP, VoiceFault.PROTOCOL))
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
