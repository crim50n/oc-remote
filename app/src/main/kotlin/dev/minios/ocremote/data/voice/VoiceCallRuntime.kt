package dev.minios.ocremote.data.voice

import dev.minios.ocremote.logging.AppLogger as Log
import dev.minios.ocremote.ui.screens.server.VoiceSessionLaunch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

enum class VoiceCallPhase { CONNECTING, ACTIVE, STOPPING }

/** Notification projection only. Never put credentials, transcript or provider errors here. */
data class VoiceCallStatus(
    val phase: VoiceCallPhase = VoiceCallPhase.CONNECTING,
    val muted: Boolean = false,
    val standby: Boolean = false,
)

data class VoiceCallSnapshot(
    val id: String,
    val launch: VoiceSessionLaunch?,
    val status: VoiceCallStatus = VoiceCallStatus(),
    /** Monotonic process-local call start; preserved by status.copy and UI detachment. */
    val startedMonotonicMs: Long = 0L,
    /** Controller identity, so two owners with no session cannot borrow one another\'s call. */
    val ownerCallId: String? = null,
)

/** The service must acknowledge successful microphone-type promotion before any media may run. */
interface VoiceCallForeground {
    fun start(id: String)
    suspend fun awaitReady(id: String)
    fun finished(id: String)
}

class VoiceCallStartFailure(val reason: Reason) : IllegalStateException("Voice call unavailable: ${reason.name}") {
    enum class Reason { ALREADY_ACTIVE, MICROPHONE_PERMISSION, NOTIFICATION_UNAVAILABLE, FOREGROUND_REJECTED, SERVICE_STOPPED }
}

/**
 * Process-only, single-call media lifetime. There is deliberately no restore/reconnect API.
 *
 * All entry points run on Main. The caller MUST be a retained session owner, not a screen or
 * ViewModel coroutine. Its immutable source/key/target/model snapshot is captured by [operation].
 * Canceling that owner still ends the call; merely detaching a UI must not cancel that owner.
 * Foreground promotion precedes credential/network, audio-focus and microphone work.
 */
@Singleton
class VoiceCallRuntime internal constructor(
    private val foreground: VoiceCallForeground,
    private val scope: CoroutineScope,
    private val newId: () -> String,
) {
    @Inject constructor(foreground: VoiceCallForeground) : this(
        foreground,
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
        { UUID.randomUUID().toString() },
    )

    private class Active(
        val snapshot: VoiceCallSnapshot,
        val end: () -> Unit,
        val mute: (Boolean) -> Boolean,
    ) {
        lateinit var operation: Deferred<Unit>
        var admitted = false
        var stopping = false
        var failure: VoiceCallStartFailure? = null
    }

    /** Also read by SSE recovery on IO. True only while the microphone FGS owns its CPU lease. */
    @Volatile var hasForegroundLease: Boolean = false
        private set
    private var active: Active? = null
    private val _state = MutableStateFlow<VoiceCallSnapshot?>(null)
    val state: StateFlow<VoiceCallSnapshot?> = _state.asStateFlow()

    /**
     * Call only for an explicit Start whose permission result was accepted while UI is foreground.
     * [status] reports the controller's actual mute state, never an optimistic notification toggle.
     * [onEnd] invalidates delegation observation, not already admitted server-side coding work.
     */
    suspend fun run(
        launch: VoiceSessionLaunch?,
        status: Flow<VoiceCallStatus>,
        onEnd: () -> Unit,
        onMute: (Boolean) -> Boolean,
        ownerCallId: String? = null,
        operation: suspend (current: () -> Boolean) -> Unit,
    ) {
        if (active != null) throw VoiceCallStartFailure(VoiceCallStartFailure.Reason.ALREADY_ACTIVE)
        currentCoroutineContext().ensureActive()
        val call = Active(
            VoiceCallSnapshot(newId(), launch,
                startedMonotonicMs = System.nanoTime() / 1_000_000, ownerCallId = ownerCallId),
            onEnd, onMute,
        )
        active = call
        _state.value = call.snapshot
        val work = scope.async(start = CoroutineStart.LAZY) {
            try {
                foreground.start(call.snapshot.id)
                try {
                    withTimeout(FOREGROUND_ACK_TIMEOUT_MS) { foreground.awaitReady(call.snapshot.id) }
                } catch (error: TimeoutCancellationException) {
                    throw VoiceCallStartFailure(VoiceCallStartFailure.Reason.FOREGROUND_REJECTED)
                }
                ensureActive()
                if (active !== call || call.stopping) throw CancellationException("Voice call retired")
                call.admitted = true
                hasForegroundLease = true
                coroutineScope {
                    val observation = this.launch {
                        status.collect { value ->
                            if (active === call && !call.stopping)
                                _state.value = call.snapshot.copy(status = value)
                        }
                    }
                    try {
                        operation { active === call && call.admitted && !call.stopping }
                    } finally {
                        observation.cancel()
                    }
                }
            } finally {
                // Keep the slot and foreground service until transport/audio/key cleanup in the
                // operation's finally has completed. A new call cannot overlap stale native media.
                call.admitted = false
                if (active === call) {
                    call.stopping = true
                    _state.value = (_state.value ?: call.snapshot).copy(
                        status = VoiceCallStatus(VoiceCallPhase.STOPPING, muted = true),
                    )
                    try {
                        foreground.finished(call.snapshot.id)
                    } finally {
                        hasForegroundLease = false
                        active = null
                        _state.value = null
                    }
                }
            }
        }
        call.operation = work
        work.start()
        try {
            work.await()
        } catch (error: CancellationException) {
            // A genuinely destroyed owner must never leave an abandoned call recording.
            end(call.snapshot.id)
            withContext(NonCancellable) { work.join() }
            call.failure?.let { throw it }
            throw error
        }
    }

    fun end(id: String): Boolean {
        val call = active?.takeIf { it.snapshot.id == id && !it.stopping } ?: return false
        call.stopping = true
        call.admitted = false
        _state.value = (_state.value ?: call.snapshot).copy(
            status = VoiceCallStatus(VoiceCallPhase.STOPPING, muted = true),
        )
        try {
            call.end()
        } catch (error: Exception) {
            // Callbacks may reference transports. Do not log their exception messages/payloads.
            Log.e("VoiceCallRuntime", "Voice end callback failed", IllegalStateException(error.javaClass.simpleName))
        } finally {
            call.operation.cancel(CancellationException("Voice ended explicitly"))
        }
        return true
    }

    fun toggleMute(id: String, expectedMuted: Boolean? = null): Boolean {
        val call = active?.takeIf { it.snapshot.id == id && !it.stopping && it.admitted } ?: return false
        val state = _state.value ?: return false
        if (state.status.phase != VoiceCallPhase.ACTIVE ||
            expectedMuted != null && state.status.muted != expectedMuted) return false
        val actual = try {
            call.mute(!state.status.muted)
        } catch (error: Exception) {
            Log.e("VoiceCallRuntime", "Voice mute callback failed", IllegalStateException(error.javaClass.simpleName))
            serviceStopped(id)
            return false
        }
        if (active === call && !call.stopping)
            _state.value = state.copy(status = state.status.copy(muted = actual))
        return true
    }

    /** A stale notification/process-death intent cannot reconstruct a route or start another call. */
    fun launch(id: String): VoiceSessionLaunch? =
        active?.takeIf { it.snapshot.id == id }?.snapshot?.launch

    fun isCurrent(id: String): Boolean = active?.let { it.snapshot.id == id && !it.stopping } == true
    fun isAdmitted(id: String): Boolean = active?.let {
        it.snapshot.id == id && it.admitted && !it.stopping
    } == true

    /** Unexpected service removal fails closed; only a fresh foreground Start may try again. */
    fun serviceStopped(id: String) {
        val call = active?.takeIf { it.snapshot.id == id && !it.stopping } ?: return
        // Unlike explicit End, preserve controller validity long enough to publish a safe failure.
        // Cancellation still closes observation/media, without aborting admitted server-side work.
        hasForegroundLease = false
        call.failure = VoiceCallStartFailure(VoiceCallStartFailure.Reason.SERVICE_STOPPED)
        call.stopping = true
        call.admitted = false
        _state.value = (_state.value ?: call.snapshot).copy(
            status = VoiceCallStatus(VoiceCallPhase.STOPPING, muted = true),
        )
        call.operation.cancel(CancellationException("Voice foreground service removed"))
    }

    companion object {
        private const val FOREGROUND_ACK_TIMEOUT_MS = 5_000L
    }
}
