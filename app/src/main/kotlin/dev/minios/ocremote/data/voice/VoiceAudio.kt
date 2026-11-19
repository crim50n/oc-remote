package dev.minios.ocremote.data.voice

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.*
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import dev.minios.ocremote.logging.AppLogger as Log

/** One call-owned communication lease shared by WebRTC and PCM, retained by the foreground service. */
internal class VoiceAudioFocus(
    private val context: Context,
    private val routes: VoiceAudioRouteControl,
    private val current: () -> Boolean,
    private val stop: () -> Unit,
) : AutoCloseable {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private var oldMode = AudioManager.MODE_NORMAL
    private var oldSpeaker = false
    private var oldExternalDevices = emptySet<Int>()
    private var registered = false
    private var deviceCallbackRegistered = false
    private var routeListenerRegistered = false
    private val disconnects = VoiceAudioRouteDisconnects()
    private var focused = false
    private var changedMode = false
    private var changedRoute = false
    private var lastSpeakerRequest: Boolean? = null
    private var ownsAudio = false
    @Volatile private var closed = false
    private var routeBinding: VoiceAudioRouteControl.Binding? = null
    private var communicationRouting: VoiceCommunicationRouting? = null
    private var lastRouteSummary: String? = null
    private val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(voiceAudioAttributes()).setOnAudioFocusChangeListener { change ->
            if (change < 0 && ownsAudio && !closed) {
                // Fixed event category only; no recorded audio or device identifiers.
                Log.w("Voice", "Voice call stopping: audio_focus_loss kind=" + when (change) {
                    AudioManager.AUDIOFOCUS_LOSS -> "permanent"
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> "transient"
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> "duck"
                    else -> "other"
                })
                stop()
            }
        }.build()
    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (closed || !ownsAudio || communicationRouting?.usesSpeakerOverride == true) return
            // A2DP music disconnects often send AUDIO_BECOMING_NOISY while the actual
            // Bluetooth SCO voice route is still present (notably on Samsung). Never
            // interpret that unrelated profile transition as loss of the voice headset.
            val lost = runCatching { noisyCommunicationOutputLost() }.getOrElse {
                Log.w("Voice", "Voice audio route inspection failed after noisy broadcast")
                true // Fail safely if we cannot establish whether audio became public.
            }
            if (lost) {
                Log.w("Voice", "Voice call stopping: active_communication_output_lost")
                stop()
            } else {
                Log.d("Voice", "Ignored noisy broadcast: communication output still available")
            }
        }
    }
    /** Inspect only the actual communication device, not the unrelated A2DP media route. */
    private fun noisyCommunicationOutputLost(): Boolean {
        if (Build.VERSION.SDK_INT >= 31) {
            val available = manager.availableCommunicationDevices
                .filter(AudioDeviceInfo::isSink)
            val active = manager.communicationDevice
            val externalId = active?.id?.takeIf { active.isSink &&
                active.type != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER &&
                active.type != AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
            return disconnects.noisyRequiresStop(externalId, available.map { it.id }.toSet())
        }
        // Pre-31 has no authoritative communication-device API. readRoute() already
        // tracks a uniquely identifiable SCO/wired voice route, if one exists.
        readRoute()
        return disconnects.hasLostExternal()
    }

    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            if (closed || !ownsAudio || !current()) return
            // Device arrival may require explicitly activating Bluetooth HFP/LE Audio.
            // Ordinary route callbacks only observe; they never fight a system selection.
            voiceRelease { communicationRouting?.devicesChanged() }
            observeRoute()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            if (closed || !ownsAudio) return
            // Only the actual communication output may end the call. The tracker also retains
            // an active device lost before an earlier route callback reported its fallback.
            val lostActive = disconnects.removed(removedDevices.filter { it.isSink }.map { it.id }.toSet())
            if (lostActive && communicationRouting?.usesSpeakerOverride != true) {
                Log.w("Voice", "Voice call stopping: active_communication_output_removed")
                stop()
            }
            observeRoute()
        }
    }
    private val routeListener = if (Build.VERSION.SDK_INT >= 31) AudioManager.OnCommunicationDeviceChangedListener {
        observeRoute()
    } else null
    private val legacyObservation = object : Runnable {
        override fun run() {
            if (closed || !ownsAudio) return
            observeRoute()
            handler.postDelayed(this, 300)
        }
    }

    private val backend = object : VoiceAudioRouteBackend {
        override fun read(): VoiceAudioRouteState = try {
            readRoute()
        } catch (error: Exception) {
            Log.e("Voice", "Reading voice audio route failed ${voiceDiagnostic(error, VoiceStage.AUDIO_ROUTE).fields()}")
            VoiceAudioRouteState()
        }
        override fun setSpeaker(enabled: Boolean): Boolean {
            if (closed || !ownsAudio || !current() || !read().canToggle) return false
            return try {
                val accepted = if (Build.VERSION.SDK_INT >= 31) {
                    communicationRouting?.select(enabled) == true
                } else {
                    @Suppress("DEPRECATION")
                    manager.isSpeakerphoneOn = enabled
                    true
                }
                if (accepted) {
                    changedRoute = true
                    lastSpeakerRequest = enabled
                }
                accepted
            } catch (error: Exception) {
                Log.e("Voice", "Changing voice audio route failed ${voiceDiagnostic(error, VoiceStage.AUDIO_ROUTE).fields()}")
                false
            }
        }
    }

    fun acquire(speaker: Boolean) = voiceBoundary(VoiceStage.AUDIO_FOCUS) {
        check(!closed && !ownsAudio)
        if (!ownership.claim(this)) throw VoiceFailure(VoiceFailure.Reason.AUDIO_FOCUS)
        ownsAudio = true
        try {
            if (!current()) throw CancellationException("Voice call invalidated")
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
                throw VoiceFailure(VoiceFailure.Reason.MICROPHONE)
            // Snapshot only after winning ownership; constructing a second lease must not take a
            // stale snapshot or request focus before the first call has finished restoring audio.
            oldMode = manager.mode
            @Suppress("DEPRECATION")
            oldSpeaker = manager.isSpeakerphoneOn
            oldExternalDevices = externalDevices()
            if (manager.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
                throw VoiceFailure(VoiceFailure.Reason.AUDIO_FOCUS)
            focused = true
            voiceBoundary(VoiceStage.AUDIO_ROUTE) {
                manager.mode = AudioManager.MODE_IN_COMMUNICATION
                changedMode = true
                // Both playback engines use USAGE_VOICE_COMMUNICATION. AUTO explicitly
                // prefers an available headset; setting MODE_IN_COMMUNICATION alone does not
                // activate a connected Bluetooth communication route on every device.
                if (Build.VERSION.SDK_INT >= 31) {
                    manager.addOnCommunicationDeviceChangedListener(ContextCompat.getMainExecutor(context), requireNotNull(routeListener))
                    routeListenerRegistered = true
                }
                ContextCompat.registerReceiver(context, noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                    ContextCompat.RECEIVER_NOT_EXPORTED)
                registered = true
                manager.registerAudioDeviceCallback(devices, handler)
                deviceCallbackRegistered = true
                routeBinding = routes.attach(backend) { !closed && current() }
                if (Build.VERSION.SDK_INT >= 31) {
                    communicationRouting = VoiceCommunicationRouting(::communicationSnapshot, ::requestCommunicationDevice)
                    if (preferredVoiceCommunicationDevice(communicationSnapshot(), speaker) != null &&
                        communicationRouting?.start(speaker) != true) {
                        throw VoiceFailure(VoiceFailure.Reason.CONNECTION,
                            VoiceDiagnostic(VoiceStage.AUDIO_ROUTE, VoiceFault.AUDIO_PLAYBACK))
                    }
                } else if (speaker) routes.speaker(true)
                observeRoute()
                if (Build.VERSION.SDK_INT < 31) handler.post(legacyObservation)
            }
        } catch (e: Exception) { close(); throw e }
    }

    /** Finish asynchronous headset activation before either engine can capture/play audio. */
    suspend fun awaitInitialRoute() {
        if (Build.VERSION.SDK_INT < 31 || communicationRouting?.requestedId == null) return
        val applied = withTimeoutOrNull(30_000) {
            while (true) {
                if (closed || !current()) throw CancellationException("Voice audio route invalidated")
                val requested = communicationRouting?.requestedId ?: return@withTimeoutOrNull true
                if (manager.communicationDevice?.id == requested) return@withTimeoutOrNull true
                delay(50)
            }
            @Suppress("UNREACHABLE_CODE") false
        }
        if (applied != true) throw VoiceFailure(VoiceFailure.Reason.CONNECTION,
            VoiceDiagnostic(VoiceStage.AUDIO_ROUTE, VoiceFault.TIMEOUT))
        observeRoute()
    }

    @android.annotation.TargetApi(31)
    private fun communicationSnapshot() = VoiceCommunicationSnapshot(
        manager.availableCommunicationDevices.filter { it.isSink }.map {
            VoiceCommunicationDevice(it.id, communicationKind(it.type))
        }, manager.communicationDevice?.id)

    @android.annotation.TargetApi(31)
    private fun requestCommunicationDevice(id: Int): Boolean {
        if (closed || !ownsAudio || !current()) return false
        val device = manager.availableCommunicationDevices.firstOrNull { it.id == id && it.isSink } ?: return false
        val accepted = manager.setCommunicationDevice(device)
        if (accepted) changedRoute = true
        else Log.e("Voice", "Audio route request rejected stage=AUDIO_ROUTE target=${communicationKind(device.type)}")
        return accepted
    }

    private fun observeRoute() {
        if (closed || !ownsAudio) return
        voiceRelease {
            val binding = routeBinding
            if (binding == null) backend.read() else binding.refresh()
        }
    }

    private fun readRoute(): VoiceAudioRouteState {
        if (closed || !ownsAudio) return VoiceAudioRouteState()
        if (Build.VERSION.SDK_INT >= 31) {
            val devices = manager.availableCommunicationDevices
            val device = manager.communicationDevice
            val output = when (device?.type) {
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> VoiceAudioOutput.SPEAKER
                AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> VoiceAudioOutput.EARPIECE
                null -> VoiceAudioOutput.UNKNOWN
                else -> VoiceAudioOutput.EXTERNAL
            }
            disconnects.observe(device?.id?.takeIf { output == VoiceAudioOutput.EXTERNAL },
                devices.map { it.id }.toSet())
            return voiceAudioRouteState(output,
                hasSpeaker = devices.any { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER },
                hasEarpiece = devices.any { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE },
                hasHeadset = devices.any { communicationKind(it.type) in headsetKinds })
                .also { state ->
                    val summary = "output=${state.output} canToggle=${state.canToggle} devices=${devices.size} " +
                        "headsets=${devices.count { communicationKind(it.type) in headsetKinds }}"
                    if (summary != lastRouteSummary) {
                        lastRouteSummary = summary
                        Log.i("Voice", "Audio route stage=AUDIO_ROUTE $summary")
                    }
                }
        }
        val outputs = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val wired = outputs.filter { externalOutput(it.type) &&
            it.type !in setOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO) }
        // Legacy speaker flags cannot safely override a wired/SCO route. Do not claim that a
        // flag write reached the speaker while a headset owns the output. Tablets without an
        // earpiece likewise have no private built-in route to toggle back to.
        @Suppress("DEPRECATION")
        val sco = manager.isBluetoothScoOn
        @Suppress("DEPRECATION")
        val state = legacyVoiceAudioRouteState(
            speakerOn = manager.isSpeakerphoneOn,
            bluetoothScoOn = sco,
            wiredOutputPresent = wired.isNotEmpty(),
            hasSpeaker = outputs.any { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER },
            hasEarpiece = outputs.any { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE })
        // Pre-31 has no authoritative communication-device ID. Identify a unique SCO/wired
        // output only; never guess between multiple headsets and stop for an unused one.
        // ACTION_AUDIO_BECOMING_NOISY still stops on a real unsafe fallback in that case.
        val candidates = if (sco) outputs.filter { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO } else wired
        val externalId = candidates.singleOrNull()?.id?.takeIf { state.output == VoiceAudioOutput.EXTERNAL }
        disconnects.observe(externalId, outputs.map { it.id }.toSet())
        return state
    }

    private fun externalDevices(): Set<Int> = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        .filter { externalOutput(it.type) }.map { it.id }.toSet()

    override fun close() {
        if (closed) return
        closed = true
        routeBinding?.close()
        routeBinding = null
        communicationRouting = null
        handler.removeCallbacks(legacyObservation)
        if (registered) { voiceRelease { context.unregisterReceiver(noisy) }; registered = false }
        if (deviceCallbackRegistered) {
            voiceRelease { manager.unregisterAudioDeviceCallback(devices) }; deviceCallbackRegistered = false
        }
        if (Build.VERSION.SDK_INT >= 31 && routeListenerRegistered) {
            voiceRelease { manager.removeOnCommunicationDeviceChangedListener(requireNotNull(routeListener)) }
            routeListenerRegistered = false
        }
        if (ownsAudio && changedMode) {
            if (Build.VERSION.SDK_INT >= 31 && changedRoute) {
                voiceRelease {
                    // This is the app's only communication-device owner. Release our app-scoped
                    // request to restore system/other-app routing, including newly attached
                    // headsets. Re-selecting a snapshot here would leave an app pin after End.
                    manager.clearCommunicationDevice()
                }
            } else if (Build.VERSION.SDK_INT < 31 && changedRoute) {
                @Suppress("DEPRECATION")
                voiceRelease {
                    // Restore only our own last flag, not a newer system/app choice. With a
                    // changed headset topology release speaker override rather than revive one.
                    if (manager.isSpeakerphoneOn == lastSpeakerRequest)
                        manager.isSpeakerphoneOn = oldSpeaker && oldExternalDevices == externalDevices()
                }
            }
            voiceRelease { if (manager.mode == AudioManager.MODE_IN_COMMUNICATION) manager.mode = oldMode }
            changedMode = false
        }
        if (focused) { voiceRelease { manager.abandonAudioFocusRequest(request) }; focused = false }
        if (ownsAudio) { ownership.release(this); ownsAudio = false }
    }

    companion object {
        private val ownership = VoiceAudioLeaseGate()
        private val headsetKinds = setOf(VoiceCommunicationKind.WIRED, VoiceCommunicationKind.USB,
            VoiceCommunicationKind.BLUETOOTH, VoiceCommunicationKind.HEARING_AID)

        private fun communicationKind(type: Int): VoiceCommunicationKind = when (type) {
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> VoiceCommunicationKind.SPEAKER
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> VoiceCommunicationKind.EARPIECE
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> VoiceCommunicationKind.WIRED
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_USB_ACCESSORY -> VoiceCommunicationKind.USB
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER -> VoiceCommunicationKind.BLUETOOTH
            AudioDeviceInfo.TYPE_HEARING_AID -> VoiceCommunicationKind.HEARING_AID
            else -> VoiceCommunicationKind.OTHER
        }

        private fun externalOutput(type: Int): Boolean = type in setOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_HEARING_AID,
        )
    }
}

internal fun voiceAudioAttributes(): AudioAttributes = AudioAttributes.Builder()
    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()

internal data class VoicePlaybackPosition(val item: String, val index: Int, val milliseconds: Long)

/** Actual mono PCM16 capture/playback; bounded queues, no recordings or disk storage. */
internal class VoicePcmAudio(private val inputRate: Int, private val current: () -> Boolean = { true },
    private val meter: VoiceAudioMeter? = null) :
    AutoCloseable, VoiceSocketAudio {
    private val lock = Any()
    private val queue = VoicePlaybackBuffer()
    private val timeline = VoicePlaybackTimeline()
    private val levels = VoicePlaybackLevels()

    fun playbackLevel(): Float = synchronized(lock) {
        val head = player?.playbackHeadPosition?.toLong()?.and(0xffffffffL) ?: return@synchronized 0f
        levels.at(head)
    }
    private var recorder: AudioRecord? = null
    private var player: AudioTrack? = null
    private var echo: AcousticEchoCanceler? = null
    private var noise: NoiseSuppressor? = null

    // Called only inside the runtime-permission-checked VoiceAudioFocus lease. Revocation is
    // still handled as a microphone failure by the platform call below.
    @android.annotation.SuppressLint("MissingPermission")
    fun open() {
        if (!current()) throw kotlinx.coroutines.CancellationException("Voice call invalidated")
        try {
            val inputMin = AudioRecord.getMinBufferSize(inputRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val outputMin = AudioTrack.getMinBufferSize(24000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            require(inputMin > 0 && outputMin > 0)
            recorder = AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                .setAudioFormat(AudioFormat.Builder().setSampleRate(inputRate).setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(maxOf(inputMin * 2, inputRate / 5 * 2)).build()
            player = AudioTrack.Builder().setAudioAttributes(voiceAudioAttributes())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(24000).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(maxOf(outputMin, 4800)).build()
            require(recorder!!.state == AudioRecord.STATE_INITIALIZED && recorder!!.sampleRate == inputRate)
            require(player!!.state == AudioTrack.STATE_INITIALIZED && player!!.sampleRate == 24000)
            if (AcousticEchoCanceler.isAvailable()) echo = AcousticEchoCanceler.create(recorder!!.audioSessionId)?.also { it.enabled = true }
            if (NoiseSuppressor.isAvailable()) noise = NoiseSuppressor.create(recorder!!.audioSessionId)?.also { it.enabled = true }
        } catch (e: Exception) { close(); throw voiceFailure(e, VoiceStage.AUDIO_OPEN, VoiceFailure.Reason.MICROPHONE) }
    }

    suspend fun capture(started: () -> Unit, send: (ByteArray) -> Unit) = withContext(Dispatchers.IO) {
        val input = requireNotNull(recorder)
        if (!current()) throw kotlinx.coroutines.CancellationException("Voice call invalidated")
        val bytes = ByteArray(inputRate / 50 * 2) // 20 ms, little-endian PCM16.
        input.startRecording()
        if (input.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw VoiceFailure(VoiceFailure.Reason.MICROPHONE)
        started()
        while (currentCoroutineContext().isActive && current()) {
            val count = input.read(bytes, 0, bytes.size, AudioRecord.READ_NON_BLOCKING)
            if (count < 0 || count % 2 != 0) throw VoiceFailure(VoiceFailure.Reason.MICROPHONE)
            if (count > 0 && current()) {
                meter?.input(pcm16Rms(bytes, 0, count))
                send(bytes.copyOf(count))
            } else delay(5)
        }
    }

    override fun offer(bytes: ByteArray, item: String?, index: Int, response: String?): Boolean =
        synchronized(lock) { queue.tryEnqueue(bytes, item, index, response, current) }

    suspend fun play(started: () -> Unit) = withContext(Dispatchers.IO) {
        val output = requireNotNull(player)
        if (!current()) throw kotlinx.coroutines.CancellationException("Voice call invalidated")
        output.play()
        if (output.playState != AudioTrack.PLAYSTATE_PLAYING) throw VoiceFailure(VoiceFailure.Reason.CONNECTION,
            VoiceDiagnostic(VoiceStage.AUDIO_PLAYBACK, VoiceFault.AUDIO_PLAYBACK))
        started()
        while (currentCoroutineContext().isActive && current()) {
            val chunk = queue.receive() ?: break
            var offset = 0
            while (offset < chunk.bytes.size && currentCoroutineContext().isActive) {
                val count = synchronized(lock) {
                    if (!queue.isCurrent(chunk) || !current()) return@synchronized -1
                    val output = requireNotNull(player)
                    val item = chunk.item?.let { VoicePlaybackItem(chunk.response, it, chunk.index) }
                    val n = output.write(chunk.bytes, offset, minOf(1920, chunk.bytes.size - offset), AudioTrack.WRITE_NON_BLOCKING)
                    if (n < 0 || n % 2 != 0) throw VoiceFailure(VoiceFailure.Reason.CONNECTION,
                        VoiceDiagnostic(VoiceStage.AUDIO_PLAYBACK, VoiceFault.AUDIO_PLAYBACK))
                    queue.consumed(chunk, n)
                    val head = output.playbackHeadPosition.toLong() and 0xffffffffL
                    timeline.written(item, n / 2, head)
                    levels.written(chunk.bytes, offset, n)
                    n
                }
                if (count < 0) break
                offset += count
                if (count == 0) delay(5)
            }
        }
    }

    /** Drop queued and hardware-buffered audio; report only samples actually played for truncation. */
    override fun drain(): VoicePlaybackDrain = voiceBoundary(VoiceStage.AUDIO_PLAYBACK) { synchronized(lock) {
        val pending = queue.pendingItems()
        queue.interrupt()
        val output = player
        val head = output?.playbackHeadPosition?.toLong()?.and(0xffffffffL) ?: 0
        val drain = timeline.snapshot(pending, head)
        output?.let { it.pause(); it.flush(); it.play() }
        timeline.clear()
        levels.clear()
        drain
    } }

    override fun close() {
        queue.close()
        recorder?.let {
            voiceRelease { if (it.recordingState == AudioRecord.RECORDSTATE_RECORDING) it.stop() }
            voiceRelease { it.release() }
        }
        recorder = null
        player?.let {
            voiceRelease { if (it.state == AudioTrack.STATE_INITIALIZED) { it.pause(); it.flush() } }
            voiceRelease { it.release() }
        }
        player = null
        voiceRelease { echo?.release() }; echo = null
        voiceRelease { noise?.release() }; noise = null
    }
}

internal inline fun voiceRelease(action: () -> Unit) {
    try { action() }
    catch (error: Exception) {
        Log.e("Voice", "Releasing voice audio resource failed ${voiceDiagnostic(error, VoiceStage.CLEANUP).fields()}")
    }
}
