package dev.minios.ocremote.data.voice

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.serialization.json.*
import org.webrtc.*
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer

/** libwebrtc owns the real capture, AEC/NS, Opus, ICE, DTLS/SRTP and remote AudioTrack playout. */
internal class VoiceWebRtc(private val context: Context, private val json: Json) {
    suspend fun run(
        engine: VoiceEngine,
        session: JsonObject,
        broker: suspend (String) -> VoiceTicket,
        current: () -> Boolean,
        ready: () -> Unit,
        transcript: (VoiceTranscriptUpdate) -> Unit,
        attachment: VoiceMediaAttachment? = null,
        muted: StateFlow<Boolean>? = null,
        rejectionCapture: VoiceRejectionCapture.Session? = null,
        signaling: VoiceRtcSignaling = VoiceRtcSignaling.BROKER_NEGOTIATED,
        model: String? = null,
        audioActivity: (VoiceAudioLevels) -> Unit = {},
        inferenceState: (VoiceLiveInferenceState) -> Unit = {},
        responsesUnavailable: () -> Unit = {},
    ): Nothing = withContext(Dispatchers.Default) {
        val mediaScope = this
        val responsesRetired = java.util.concurrent.atomic.AtomicBoolean()
        fun live() = current() && (responsesRetired.get() || attachment?.isCurrent != false)
        fun retireResponses() {
            // The provider confirms this is a backend configuration error, not a closed
            // audio session. Release the sole tool/text writer without ending its peer.
            attachment?.retireResponses { responsesRetired.set(true) }
            if (responsesRetired.get()) responsesUnavailable()
        }
        if (!live()) throw CancellationException("Voice configuration changed")
        val events = Channel<String>(64)
        val gathered = CompletableDeferred<Unit>()
        val connected = CompletableDeferred<Unit>()
        val dataOpen = CompletableDeferred<Unit>()
        val cleanupTicket = java.util.concurrent.atomic.AtomicReference<VoiceTicket?>()
        val closeHandshake = VoiceRtcCloseHandshake(json) { cleanupTicket.get()?.confirmProviderClosed() }
        val disposing = java.util.concurrent.atomic.AtomicBoolean()
        val meter = VoiceAudioMeter()
        var metering: Job? = null
        fun fail(reason: VoiceFailure.Reason = VoiceFailure.Reason.CONNECTION,
            stage: VoiceStage = VoiceStage.RTC_CONNECT, fault: VoiceFault = voiceFault(reason)) {
            if (disposing.get()) return
            val error = VoiceFailure(reason, VoiceDiagnostic(stage, fault))
            gathered.completeExceptionally(error); connected.completeExceptionally(error)
            dataOpen.completeExceptionally(error); events.close(error)
        }
        val device = voiceStage(VoiceStage.RTC_INITIALIZE) {
            initialize(context)
            JavaAudioDeviceModule.builder(context)
            .setAudioSource(android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            .setAudioAttributes(voiceAudioAttributes())
            .setSamplesReadyCallback { sample ->
                if (!disposing.get() && live() && muted?.value != true &&
                    sample.audioFormat == android.media.AudioFormat.ENCODING_PCM_16BIT)
                    meter.input(pcm16Rms(sample.data))
            }
            .setPlaybackSamplesReadyCallback { sample ->
                if (!disposing.get() && live() && sample.audioFormat == android.media.AudioFormat.ENCODING_PCM_16BIT)
                    meter.output(pcm16Rms(sample.data))
            }
            .setAudioRecordErrorCallback(object : JavaAudioDeviceModule.AudioRecordErrorCallback {
                override fun onWebRtcAudioRecordInitError(errorMessage: String) =
                    fail(VoiceFailure.Reason.MICROPHONE, VoiceStage.AUDIO_OPEN)
                override fun onWebRtcAudioRecordStartError(errorCode: JavaAudioDeviceModule.AudioRecordStartErrorCode, errorMessage: String) =
                    fail(VoiceFailure.Reason.MICROPHONE, VoiceStage.AUDIO_CAPTURE)
                override fun onWebRtcAudioRecordError(errorMessage: String) =
                    fail(VoiceFailure.Reason.MICROPHONE, VoiceStage.AUDIO_CAPTURE)
            }).setAudioTrackErrorCallback(object : JavaAudioDeviceModule.AudioTrackErrorCallback {
                override fun onWebRtcAudioTrackInitError(errorMessage: String) =
                    fail(stage = VoiceStage.AUDIO_OPEN, fault = VoiceFault.AUDIO_PLAYBACK)
                override fun onWebRtcAudioTrackStartError(errorCode: JavaAudioDeviceModule.AudioTrackStartErrorCode, errorMessage: String) =
                    fail(stage = VoiceStage.AUDIO_PLAYBACK, fault = VoiceFault.AUDIO_PLAYBACK)
                override fun onWebRtcAudioTrackError(errorMessage: String) =
                    fail(stage = VoiceStage.AUDIO_PLAYBACK, fault = VoiceFault.AUDIO_PLAYBACK)
            }).createAudioDeviceModule().also {
                // Peer negotiation can start the native recorder before the track gate is ready.
                // Silence the call-local source before the peer can consume its first sample.
                it.setMicrophoneMute(true)
            }
        }
        var factory: PeerConnectionFactory? = null
        var source: AudioSource? = null
        var track: AudioTrack? = null
        var peer: PeerConnection? = null
        var channel: DataChannel? = null
        val mediaGate = java.util.concurrent.atomic.AtomicReference<VoiceRtcMediaGate?>()
        val remoteTracks = java.util.concurrent.CopyOnWriteArrayList<AudioTrack>()
        try {
            voiceStage(VoiceStage.RTC_PEER) {
                factory = PeerConnectionFactory.builder().setAudioDeviceModule(device).createPeerConnectionFactory()
                source = factory.createAudioSource(MediaConstraints())
                track = factory.createAudioTrack("oc-voice", source).also { it.setEnabled(false) }
                val config = PeerConnection.RTCConfiguration(emptyList()).apply {
                    sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                    bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
                    rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
                }
                peer = factory.createPeerConnection(config, object : PeerConnection.Observer {
                    override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
                    override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
                        when (state) {
                            PeerConnection.IceConnectionState.CONNECTED, PeerConnection.IceConnectionState.COMPLETED -> connected.complete(Unit)
                            PeerConnection.IceConnectionState.FAILED, PeerConnection.IceConnectionState.CLOSED -> {
                                closeHandshake.transportClosed()
                                fail()
                            }
                            PeerConnection.IceConnectionState.DISCONNECTED -> fail()
                            else -> Unit
                        }
                    }
                    override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
                    override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
                        if (state == PeerConnection.IceGatheringState.COMPLETE) gathered.complete(Unit)
                    }
                    override fun onIceCandidate(candidate: IceCandidate) = Unit // All candidates included in the exchanged SDP.
                    override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
                    override fun onAddStream(stream: MediaStream) = Unit
                    override fun onRemoveStream(stream: MediaStream) = Unit
                    override fun onDataChannel(dataChannel: DataChannel) = Unit
                    override fun onRenegotiationNeeded() = Unit
                    override fun onTrack(transceiver: RtpTransceiver) {
                        if (disposing.get() || !live()) return
                        voiceRelease {
                            (transceiver.receiver.track() as? AudioTrack)?.let {
                                mediaGate.get()?.attachRemote(signaling == VoiceRtcSignaling.BROKER_NEGOTIATED) { enabled ->
                                    remoteTracks += it
                                    it.setEnabled(enabled)
                                }
                            }
                        }
                    }
                }) ?: throw VoiceFailure(VoiceFailure.Reason.CONNECTION)
                peer.addTrack(track, listOf("oc-voice"))
            }
            val activePeer = requireNotNull(peer)
            val rtcPeer = object : VoiceRtcPeer {
                override fun createEvents(spec: VoiceRtcChannelSpec) {
                    val created = activePeer.createDataChannel(spec.label, voiceRtcChannelInit(spec))
                        ?: throw VoiceFailure(VoiceFailure.Reason.CONNECTION)
                    channel = created
                    created.registerObserver(object : DataChannel.Observer {
                        override fun onBufferedAmountChange(previousAmount: Long) = Unit
                        override fun onStateChange() {
                            val state = created.state()
                            if (state in listOf(DataChannel.State.CLOSED, DataChannel.State.CLOSING)) {
                                closeHandshake.transportClosed()
                                if (!disposing.get()) fail(stage = VoiceStage.RTC_RECEIVE)
                            } else if (!disposing.get() && state == DataChannel.State.OPEN) dataOpen.complete(Unit)
                        }
                        override fun onMessage(buffer: DataChannel.Buffer) {
                            try {
                                require(!buffer.binary && buffer.data.remaining() <= 512 * 1024)
                                val bytes = ByteArray(buffer.data.remaining()); buffer.data.get(bytes)
                                val raw = bytes.toString(Charsets.UTF_8)
                                // End invalidates ordinary events, not the awaited session.closed acknowledgement.
                                when (closeHandshake.receive(raw, active = !disposing.get() && live())) {
                                    VoiceRtcCloseHandshake.Message.CLOSED ->
                                        if (!disposing.get() && live()) fail(stage = VoiceStage.RTC_RECEIVE)
                                    VoiceRtcCloseHandshake.Message.FORWARD ->
                                        if (!events.trySend(raw).isSuccess && !disposing.get())
                                            fail(VoiceFailure.Reason.PROTOCOL, VoiceStage.RTC_RECEIVE)
                                    VoiceRtcCloseHandshake.Message.IGNORED -> Unit
                                }
                            } catch (_: Exception) { fail(VoiceFailure.Reason.PROTOCOL, VoiceStage.RTC_RECEIVE) }
                        }
                    })
                }
                override suspend fun offer(): String {
                    val offer = voiceStage(VoiceStage.RTC_OFFER) {
                        voiceTimeout(10_000) { sdpCreate { activePeer.createOffer(it, MediaConstraints()) } }
                    }
                    voiceStage(VoiceStage.RTC_LOCAL_SDP) {
                        voiceTimeout(10_000) { sdpSet { activePeer.setLocalDescription(it, offer) } }
                    }
                    voiceStage(VoiceStage.RTC_GATHER) { voiceTimeout(20_000) {
                        if (activePeer.iceGatheringState() != PeerConnection.IceGatheringState.COMPLETE) gathered.await()
                    } }
                    return activePeer.localDescription.description
                }
                override suspend fun answer(sdp: String) = voiceStage(VoiceStage.RTC_REMOTE_SDP) {
                    voiceTimeout(10_000) {
                        sdpSet { activePeer.setRemoteDescription(it, SessionDescription(SessionDescription.Type.ANSWER, sdp)) }
                    }
                }
                override suspend fun connected() { connected.await() }
                override suspend fun eventsOpen() {
                    if (requireNotNull(channel).state() != DataChannel.State.OPEN) dataOpen.await()
                }
                override fun send(event: JsonObject): Boolean {
                    val active = requireNotNull(channel)
                    return live() && !disposing.get() && active.state() == DataChannel.State.OPEN &&
                        active.bufferedAmount() <= 256 * 1024 &&
                        active.send(DataChannel.Buffer(ByteBuffer.wrap(event.toString().toByteArray()), false))
                }
                override fun capture(enabled: Boolean) {
                    if (!enabled) device.setMicrophoneMute(true)
                    requireNotNull(track).setEnabled(enabled)
                    if (enabled) device.setMicrophoneMute(false)
                }
                override fun remoteAudio(enabled: Boolean) {
                    remoteTracks.forEach { it.setEnabled(enabled) }
                }
            }
            val handshake = VoiceRtcHandshake(rtcPeer, json, engine, signaling, model, session, ::live)
            mediaGate.set(VoiceRtcMediaGate(rtcPeer, ::live) { handshake.captureReady })
            handshake.connect { offer -> broker(offer).also { cleanupTicket.set(it) } }
            val gate = requireNotNull(mediaGate.get())
            suspend fun activateMedia() {
                if (!live()) throw CancellationException("Voice configuration changed")
                voiceStage(VoiceStage.AUDIO_CAPTURE) { gate.start(muted?.value == true) }
                muted?.let { flow ->
                    mediaScope.launch {
                        flow.collect { value -> if (!disposing.get()) gate.mute(value) }
                    }
                }
                if (engine == VoiceEngine.LIVE) inferenceState(handshake.inferenceState)
                ready()
                metering = launch {
                    while (isActive && live() && !disposing.get()) {
                        audioActivity(meter.read(muted?.value == true))
                        delay(50)
                    }
                }
            }
            // Speech wake needs a real microphone before inference starts. Silence is a valid
            // connected state, so neither UI readiness nor capture waits for session.started.
            if (handshake.waitsForSpeech) activateMedia()
            handshake.configure({ events.receive() }, { attachment?.receive(it) }, rejectionCapture,
                linked = attachment != null,
                inferenceState = { state ->
                    // Publish command readiness only once the validated session's writer is running.
                    if (!state.commandsReady && live()) inferenceState(state)
                },
                transcript = { if (live()) transcript(it) },
                responsesUnavailable = ::retireResponses)
            if (!live()) throw CancellationException("Voice configuration changed")
            if (engine == VoiceEngine.LIVE) closeHandshake.sessionReady()
            attachment?.takeUnless { responsesRetired.get() }?.let {
                mediaScope.launch(VoiceTrace(VoiceStage.DELEGATION_MEDIA), start = CoroutineStart.UNDISPATCHED) {
                    voiceStage(VoiceStage.DELEGATION_MEDIA) { it.pump { batch -> batch.all(rtcPeer::send) } }
                    if (!responsesRetired.get()) mediaScope.cancel("Voice tool ended session")
                }
            }
            if (!live()) throw CancellationException("Voice configuration changed")
            if (handshake.waitsForSpeech) inferenceState(handshake.inferenceState) else activateMedia()
            voiceStage(VoiceStage.RTC_RECEIVE) { for (raw in events) {
                if (!live()) throw CancellationException("Voice configuration changed")
                // Only the active, linked call has an owner for nonfatal client-event rejection.
                // Handshake errors above and standalone calls retain their fail-closed behavior.
                val event = handshake.event(raw, attachment != null,
                    { root, rejection -> attachment?.receive(root, rejection) }, rejectionCapture,
                    inferenceState = { if (live()) inferenceState(it) },
                    responsesUnavailable = ::retireResponses)
                event.transcript.forEach { if (live()) transcript(it) }
            } }
            throw VoiceFailure(VoiceFailure.Reason.CONNECTION)
        } finally {
            attachment?.close()
            disposing.set(true)
            metering?.cancel()
            withContext(NonCancellable) { metering?.join() }
            meter.clear()
            audioActivity(VoiceAudioLevels())
            voiceRelease { mediaGate.get()?.close() }
            voiceRelease { track?.setEnabled(false) }
            remoteTracks.forEach { voiceRelease { it.setEnabled(false) } }
            closeHandshake.close(engine == VoiceEngine.LIVE, channel?.state() == DataChannel.State.OPEN) {
                val event = buildJsonObject {
                    put("type", "session.close")
                    put("event_id", java.util.UUID.randomUUID().toString())
                }
                channel?.send(DataChannel.Buffer(ByteBuffer.wrap(event.toString().toByteArray()), false)) == true
            }
            voiceRelease { channel?.unregisterObserver() }
            voiceRelease { channel?.close() }; voiceRelease { channel?.dispose() }
            voiceRelease { peer?.close() }; voiceRelease { peer?.dispose() }
            voiceRelease { track?.dispose() }; voiceRelease { source?.dispose() }
            voiceRelease { factory?.dispose() }; voiceRelease { device.release() }
            events.cancel()
        }
    }

    companion object {
        @Volatile private var initialized = false
        @Synchronized private fun initialize(context: Context) {
            if (initialized) return
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context)
                .setEnableInternalTracer(false).createInitializationOptions())
            Logging.enableLogToDebugOutput(Logging.Severity.LS_NONE)
            initialized = true
        }
    }
}

internal fun voiceRtcChannelInit(spec: VoiceRtcChannelSpec) = DataChannel.Init().apply {
    negotiated = spec.negotiated
    ordered = spec.ordered
    spec.id?.let { id = it } // Direct GA WebRTC deliberately leaves the SCTP ID unset (DCEP).
}

private suspend fun sdpCreate(start: (SdpObserver) -> Unit): SessionDescription = suspendCancellableCoroutine { continuation ->
    start(object : SdpObserver {
        override fun onCreateSuccess(description: SessionDescription) { if (continuation.isActive) continuation.resumeWith(Result.success(description)) }
        override fun onCreateFailure(error: String) { if (continuation.isActive) continuation.resumeWith(Result.failure(VoiceFailure(VoiceFailure.Reason.CONNECTION))) }
        override fun onSetSuccess() = Unit
        override fun onSetFailure(error: String) = Unit
    })
}

private suspend fun sdpSet(start: (SdpObserver) -> Unit): Unit = suspendCancellableCoroutine { continuation ->
    start(object : SdpObserver {
        override fun onSetSuccess() { if (continuation.isActive) continuation.resumeWith(Result.success(Unit)) }
        override fun onSetFailure(error: String) { if (continuation.isActive) continuation.resumeWith(Result.failure(VoiceFailure(VoiceFailure.Reason.CONNECTION))) }
        override fun onCreateSuccess(description: SessionDescription) = Unit
        override fun onCreateFailure(error: String) = Unit
    })
}
