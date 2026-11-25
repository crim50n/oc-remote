package dev.minios.ocremote.data.voice

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.serialization.json.*
import okhttp3.*
import java.util.concurrent.TimeUnit
import dev.minios.ocremote.distribution.distributionTransport

/** Dedicated provider-only client: no server auth, logging, cookies, retry or redirects. */
internal class VoiceWebSocket(private val json: Json, private val network: VoiceProxyRepository? = null) {
    suspend fun run(
        engine: VoiceEngine,
        model: String,
        session: JsonObject,
        ticket: VoiceTicket,
        current: () -> Boolean,
        ready: () -> Unit,
        transcript: (VoiceTranscriptUpdate) -> Unit,
        attachment: VoiceMediaAttachment? = null,
        muted: StateFlow<Boolean>? = null,
        playbackLimited: () -> Unit = {},
        audioActivity: (VoiceAudioLevels) -> Unit = {},
    ): Nothing = coroutineScope {
        val mediaScope = this
        fun live() = current() && attachment?.isCurrent != false
        val request = voiceStage(VoiceStage.SOCKET_REQUEST) {
            voiceSocketRequest(engine, model, ticket, System.currentTimeMillis())
        }
        val proxy = network?.snapshot()
        val client = OkHttpClient.Builder().apply { proxy?.let { voiceProxy(it) } }.distributionTransport().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).connectTimeout(15, TimeUnit.SECONDS).readTimeout(0, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS).build()
        val meter = VoiceAudioMeter()
        val audio = VoicePcmAudio(engine.inputRate, ::live, meter)
        val playback = VoiceSocketPlayback(json, engine, audio, ::live,
            envelope = { attachment?.receive(it) }, transcript = transcript, saturated = playbackLimited)
        lateinit var connection: VoiceSocketConnection
        connection = VoiceSocketConnection(engine,
            onEvent = { raw, ws -> voiceBoundary(VoiceStage.SOCKET_RECEIVE) {
                playback.receive(raw) { connection.send(ws, it) }
            } }, current = ::live)
        var socket: WebSocket? = null
        val audioJobs = mutableListOf<Job>()
        fun send(value: JsonObject) { connection.send(requireNotNull(socket), value) }
        try {
            if (!current()) throw CancellationException("Voice configuration changed")
            socket = client.newWebSocket(request, connection)
            voiceStage(VoiceStage.SOCKET_CONNECT) { voiceTimeout(20_000) { connection.opened.await() } }
            attachment?.let {
                launch(VoiceTrace(VoiceStage.DELEGATION_MEDIA)) {
                    voiceStage(VoiceStage.DELEGATION_MEDIA) { it.pump { batch -> batch.forEach(::send); true } }
                    mediaScope.cancel("Voice tool ended session")
                }
            }
            voiceStage(VoiceStage.SOCKET_SETUP) { send(voiceSetup(engine, model, session)) }
            // Readiness and errors are signaled independently of PCM capacity.
            voiceStage(VoiceStage.SOCKET_SETUP) { voiceTimeout(20_000) {
                select {
                    playback.configured.onAwait { }
                    connection.failure.onAwait { throw it }
                }
            } }
            if (!current()) throw CancellationException("Voice configuration changed")
            voiceStage(VoiceStage.AUDIO_OPEN) { audio.open() }
            val inputStarted = CompletableDeferred<Unit>()
            val outputStarted = CompletableDeferred<Unit>()
            audioJobs += launch(VoiceTrace(VoiceStage.AUDIO_PLAYBACK)) {
                voiceStage(VoiceStage.AUDIO_PLAYBACK) { audio.play { outputStarted.complete(Unit) } }
            }
            audioJobs += launch(VoiceTrace(VoiceStage.AUDIO_CAPTURE)) {
                voiceStage(VoiceStage.AUDIO_CAPTURE) {
                    captureVoiceSocketInput(muted, ::live, { inputStarted.complete(Unit) }, audio::capture) {
                        send(voiceAudio(engine, it))
                    }
                }
            }
            voiceStage(VoiceStage.AUDIO_OPEN) { voiceTimeout(5000) { inputStarted.await(); outputStarted.await() } }
            ready()
            audioJobs += launch {
                while (isActive && live()) {
                    meter.output(audio.playbackLevel())
                    audioActivity(meter.read(muted?.value == true))
                    delay(50)
                }
            }
            voiceStage(VoiceStage.SOCKET_RECEIVE) { throw connection.failure.await() }
        } finally {
            attachment?.close()
            audioJobs.forEach { it.cancel() }
            withContext(NonCancellable) { audioJobs.forEach { it.join() } }
            meter.clear()
            audioActivity(VoiceAudioLevels())
            audio.close()
            socket?.cancel()
            connection.events.cancel()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }
}

/** A listen-only start is ready without ever starting AudioRecord. No muted PCM reaches the socket. */
internal suspend fun captureVoiceSocketInput(
    muted: StateFlow<Boolean>?,
    current: () -> Boolean,
    ready: () -> Unit,
    capture: suspend (() -> Unit, (ByteArray) -> Unit) -> Unit,
    send: (ByteArray) -> Unit,
) {
    val initiallyMuted = muted?.value == true
    if (muted != null && initiallyMuted) {
        ready()
        muted.first { !it }
    }
    if (!current()) throw CancellationException("Voice call invalidated")
    capture(if (initiallyMuted) ({}) else ready) { if (current() && muted?.value != true) send(it) }
}
