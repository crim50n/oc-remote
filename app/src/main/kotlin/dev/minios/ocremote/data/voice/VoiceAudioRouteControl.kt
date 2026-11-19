package dev.minios.ocremote.data.voice

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class VoiceAudioOutput { UNKNOWN, EARPIECE, SPEAKER, EXTERNAL }

internal data class VoiceAudioRouteState(
    val output: VoiceAudioOutput = VoiceAudioOutput.UNKNOWN,
    val canToggle: Boolean = false,
)

/** Reads must report the platform route, not the last requested route. */
internal interface VoiceAudioRouteBackend {
    fun read(): VoiceAudioRouteState
    fun setSpeaker(enabled: Boolean): Boolean
}

/** Per-call-owner bridge; the audio lease, not Compose, owns routing and restoration. */
internal class VoiceAudioRouteControl {
    private val lock = Any()
    private val _state = MutableStateFlow(VoiceAudioRouteState())
    val state = _state.asStateFlow()
    private var binding: Binding? = null

    fun attach(backend: VoiceAudioRouteBackend, current: () -> Boolean): Binding = synchronized(lock) {
        check(binding == null) { "Voice audio route already owned" }
        Binding(backend, current).also {
            binding = it
            try { it.refresh() } catch (error: Exception) { it.close(); throw error }
        }
    }

    fun speaker(enabled: Boolean): Boolean = synchronized(lock) {
        val owner = binding ?: return false
        if (!owner.current()) {
            _state.value = VoiceAudioRouteState()
            return false
        }
        // Re-read availability: a headset may have arrived since the last UI frame.
        val actual = owner.backend.read()
        _state.value = actual
        if (!actual.canToggle) return false
        val accepted = owner.backend.setSpeaker(enabled)
        owner.refresh()
        accepted
    }

    inner class Binding internal constructor(
        internal val backend: VoiceAudioRouteBackend,
        internal val current: () -> Boolean,
    ) : AutoCloseable {
        fun refresh() = synchronized(lock) {
            if (binding === this) {
                _state.value = if (current()) backend.read() else VoiceAudioRouteState()
            }
        }

        override fun close() = synchronized(lock) {
            if (binding === this) {
                binding = null
                _state.value = VoiceAudioRouteState()
            }
        }
    }
}

internal fun voiceAudioRouteState(
    output: VoiceAudioOutput,
    hasSpeaker: Boolean,
    hasEarpiece: Boolean,
    legacyExternal: Boolean = false,
    hasHeadset: Boolean = output == VoiceAudioOutput.EXTERNAL,
): VoiceAudioRouteState = VoiceAudioRouteState(
    output = output,
    canToggle = output != VoiceAudioOutput.UNKNOWN && hasSpeaker && (hasEarpiece || hasHeadset) && !legacyExternal,
)

internal fun legacyVoiceAudioRouteState(
    speakerOn: Boolean,
    bluetoothScoOn: Boolean,
    wiredOutputPresent: Boolean,
    hasSpeaker: Boolean,
    hasEarpiece: Boolean,
): VoiceAudioRouteState {
    val output = when {
        bluetoothScoOn -> VoiceAudioOutput.EXTERNAL
        speakerOn -> VoiceAudioOutput.SPEAKER
        wiredOutputPresent -> VoiceAudioOutput.EXTERNAL
        hasEarpiece -> VoiceAudioOutput.EARPIECE
        hasSpeaker -> VoiceAudioOutput.SPEAKER
        else -> VoiceAudioOutput.UNKNOWN
    }
    return voiceAudioRouteState(output, hasSpeaker, hasEarpiece,
        legacyExternal = bluetoothScoOn || wiredOutputPresent)
}

/**
 * Keeps the identity of an active output that disappeared until its removal callback arrives.
 * A communication-route callback may already report the built-in fallback at that point.
 */
internal class VoiceAudioRouteDisconnects {
    private var activeExternalId: Int? = null
    private val awaitingRemoval = mutableSetOf<Int>()

    @Synchronized fun observe(externalId: Int?, availableIds: Set<Int>) {
        activeExternalId?.let { previous ->
            if (previous != externalId && previous !in availableIds) awaitingRemoval += previous
        }
        // A route switched away while the former device remains available is a handoff,
        // not a disconnect. Do not make that now-unused device a future stop trigger.
        awaitingRemoval.removeAll(availableIds)
        activeExternalId = externalId
    }

    @Synchronized fun hasActiveOrLostExternal(): Boolean = activeExternalId != null || awaitingRemoval.isNotEmpty()
    @Synchronized fun hasLostExternal(): Boolean = awaitingRemoval.isNotEmpty()

    /**
     * ACTION_AUDIO_BECOMING_NOISY is not scoped to the communication output. On a
     * Bluetooth headset it may describe ONLY the A2DP music profile disconnecting
     * while the HFP/SCO communication device is still available. Ending the call
     * because *any* external route exists would falsely treat that as a call drop.
     *
     * Use the current communication route plus available communication device IDs.
     * An active route that has genuinely disappeared is retained in awaitingRemoval,
     * even when the platform sends this broadcast before onAudioDevicesRemoved.
     */
    @Synchronized fun noisyRequiresStop(externalId: Int?, availableIds: Set<Int>): Boolean {
        observe(externalId?.takeIf(availableIds::contains), availableIds)
        return awaitingRemoval.isNotEmpty()
    }

    @Synchronized fun removed(ids: Set<Int>): Boolean {
        val activeRemoved = activeExternalId?.let { it in ids } == true
        val disconnected = activeRemoved || awaitingRemoval.any { it in ids }
        if (activeRemoved) activeExternalId = null
        awaitingRemoval.removeAll(ids)
        return disconnected
    }
}

/** AudioManager is process-wide even when different navigation entries own controllers. */
internal class VoiceAudioLeaseGate {
    private var owner: Any? = null

    @Synchronized fun claim(candidate: Any): Boolean {
        if (owner != null) return false
        owner = candidate
        return true
    }

    @Synchronized fun release(candidate: Any) {
        if (owner === candidate) owner = null
    }
}
