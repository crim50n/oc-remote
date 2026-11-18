package dev.minios.ocremote.data.voice

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.JsonObject
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.util.concurrent.atomic.AtomicReference

/** Callback/send seam shared by production and deterministic fixtures; never retains provider prose. */
internal class VoiceSocketConnection(
    private val engine: VoiceEngine,
    private val onEvent: ((String, WebSocket) -> Unit)? = null,
    private val beforeSendFailureLatch: () -> Unit = {},
    private val current: () -> Boolean,
) : WebSocketListener() {
    val opened = CompletableDeferred<Unit>()
    val events = Channel<String>(32)
    val failure = CompletableDeferred<VoiceFailure>()
    private val firstFailure = AtomicReference<VoiceFailure?>()

    private fun fail(error: VoiceFailure): VoiceFailure {
        firstFailure.compareAndSet(null, error)
        val first = requireNotNull(firstFailure.get())
        opened.completeExceptionally(first)
        events.close(first)
        failure.complete(first)
        return first
    }

    private fun receive(text: String, socket: WebSocket) {
        if (!current() || firstFailure.get() != null) return
        if (text.length > 512 * 1024) {
            fail(VoiceFailure(VoiceFailure.Reason.PROTOCOL,
                VoiceDiagnostic(VoiceStage.SOCKET_RECEIVE, VoiceFault.PROTOCOL)))
            return
        }
        // Production dispatch is synchronous and non-suspending: neither audio capacity nor a
        // coroutine consumer may block this reader and starve control frames or OkHttp pongs.
        try {
            if (onEvent != null) onEvent.invoke(text, socket)
            else if (!events.trySend(text).isSuccess)
                fail(VoiceFailure(VoiceFailure.Reason.PROTOCOL,
                    VoiceDiagnostic(VoiceStage.SOCKET_RECEIVE, VoiceFault.PROTOCOL)))
        }
        catch (_: CancellationException) { /* Stale generation; its owner performs cleanup. */ }
        catch (error: Exception) { fail(voiceFailure(error, VoiceStage.SOCKET_RECEIVE)) }
    }

    override fun onOpen(webSocket: WebSocket, response: Response) { opened.complete(Unit) }
    override fun onMessage(webSocket: WebSocket, text: String) = receive(text, webSocket)
    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
        if (engine != VoiceEngine.GEMINI || bytes.size > 512 * 1024)
            fail(VoiceFailure(VoiceFailure.Reason.PROTOCOL,
                VoiceDiagnostic(VoiceStage.SOCKET_RECEIVE, VoiceFault.PROTOCOL)))
        else receive(bytes.utf8(), webSocket)
    }
    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        val error = response?.takeIf { !it.isSuccessful }?.let { voiceHttpFailure(it.code, VoiceStage.SOCKET_CONNECT) }
            ?: voiceFailure(t, if (opened.isCompleted) VoiceStage.SOCKET_RECEIVE else VoiceStage.SOCKET_CONNECT)
        fail(error)
    }
    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        closed(code)
        webSocket.close(code, null)
    }
    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { closed(code) }

    private fun closed(code: Int) = fail(VoiceFailure(VoiceFailure.Reason.CONNECTION,
        VoiceDiagnostic(stage = VoiceStage.SOCKET_RECEIVE, fault = VoiceFault.NETWORK,
            socketCode = code.takeIf { it in 1000..4999 })))

    fun send(webSocket: WebSocket, value: JsonObject) {
        if (!current()) throw CancellationException("Voice configuration changed")
        firstFailure.get()?.let { throw it }
        val rejected = when {
            webSocket.queueSize() > 256 * 1024 -> VoiceSocketSendFailure.QUEUE_LIMIT
            !webSocket.send(value.toString()) -> VoiceSocketSendFailure.SEND_REJECTED
            else -> null
        }
        if (rejected != null) {
            val error = VoiceFailure(VoiceFailure.Reason.CONNECTION,
                VoiceDiagnostic(VoiceStage.SOCKET_SEND, VoiceFault.NETWORK, socketSendFailure = rejected))
            beforeSendFailureLatch()
            // Return the CAS winner, including a callback arriving after this local error was built.
            throw fail(error)
        }
        firstFailure.get()?.let { throw it }
    }
}
