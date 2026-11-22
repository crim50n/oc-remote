package dev.minios.ocremote.data.voice

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.atomic.AtomicBoolean

/**
 * OpenCode's closing semantics (83960f8a, packages/app/src/voice/transport-machine.ts):
 * stop media first, then accept only the close acknowledgement or transport loss until release.
 * The transport owner retains its callbacks for this bounded handshake, even after End.
 */
internal class VoiceRtcCloseHandshake(
    private val json: Json,
    private val confirmed: () -> Unit = {},
) {
    enum class Message { FORWARD, CLOSED, IGNORED }

    private val started = AtomicBoolean()
    private val closing = AtomicBoolean()
    private val finalized = AtomicBoolean()
    private val ended = CompletableDeferred<Unit>()

    fun receive(raw: String, active: Boolean): Message {
        val type = voiceEnvelope(json, raw)["type"]?.jsonPrimitive?.content
        if (type == "session.closed") {
            // Transport loss ends the local wait, but only this provider event confirms finalization.
            if (finalized.compareAndSet(false, true)) confirmed()
            ended.complete(Unit)
            return Message.CLOSED
        }
        if (!active || closing.get() || ended.isCompleted) return Message.IGNORED
        if (type == "session.started") started.set(true)
        return Message.FORWARD
    }

    /** The exact HTTP session and first speech wake can establish readiness without session.started. */
    fun sessionReady() { started.set(true) }

    fun transportClosed() { ended.complete(Unit) }

    suspend fun close(liveEngine: Boolean, channelOpen: Boolean, send: () -> Boolean) =
        withContext(NonCancellable) {
            if (!closing.compareAndSet(false, true) || !liveEngine ||
                !started.get() || !channelOpen || ended.isCompleted) return@withContext
            var sent = false
            voiceRelease { sent = send() }
            if (sent) withTimeoutOrNull(CLOSE_TIMEOUT_MS) { ended.await() }
            Unit
        }

    companion object {
        private const val CLOSE_TIMEOUT_MS = 1_000L
    }
}
