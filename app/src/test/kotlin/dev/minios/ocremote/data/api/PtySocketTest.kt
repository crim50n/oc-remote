package dev.minios.ocremote.data.api

import io.ktor.client.call.HttpClientCall
import io.ktor.client.plugins.websocket.ClientWebSocketSession
import io.ktor.util.InternalAPI
import io.ktor.websocket.CloseReason
import io.ktor.websocket.DefaultWebSocketSession
import io.ktor.websocket.Frame
import io.ktor.websocket.WebSocketExtension
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

class PtySocketTest {
    @Test
    fun `replay cursor and live output stay ordered and close exposes 4404`() = runBlocking {
        val session = PtyFixtureSession(
            listOf(
                Frame.Text("replay 😀"),
                metadata("""{"cursor":4294967331,"future":true}"""),
                Frame.Binary(true, "live: é".toByteArray()),
            ),
            CloseReason(4404.toShort(), "session exited"),
        )
        val events = mutableListOf<Any>()
        val closed = withTimeout(1_000) {
            PtySocket(asClientSession(session)).readLoop(
                onText = { events.add(it) },
                onCursor = { events.add(it) },
            )
        }
        assertEquals(listOf("replay 😀", 4_294_967_331L, "live: é"), events)
        assertEquals(4404, closed?.code?.toInt())
        assertEquals("session exited", closed?.message)
    }

    @Test
    fun `invalid and unknown metadata is neither text nor a cursor`() = runBlocking {
        val session = PtyFixtureSession(
            listOf(
                metadata(""),
                metadata("""{"cursor":}"""),
                metadata("""{"future":4}"""),
                metadata("""{"cursor":"4"}"""),
                metadata("""{"cursor":-1}"""),
                metadata("""{"cursor":1.5}"""),
                metadata("""{"cursor":9223372036854775808}"""),
                metadata("""{"cursor":6,"future":"${"x".repeat(1024)}"}"""),
                metadata("""{"cursor":0}"""),
                Frame.Text("output"),
            ),
        )
        val events = mutableListOf<Any>()
        val closed = withTimeout(1_000) {
            PtySocket(asClientSession(session)).readLoop(
                onText = { events.add(it) },
                onCursor = { events.add(it) },
            )
        }
        assertEquals(listOf(0L, "output"), events)
        assertNull(closed)
    }

    @Test
    fun `stream errors do not expose transport details and cancellation is not wrapped`() = runBlocking {
        val failed = PtySocket(asClientSession(PtyFixtureSession(failure = IOException("sensitive detail"))))
        val error = runCatching { failed.readLoop {} }.exceptionOrNull()
        assertEquals("PTY stream failed: IOException", error?.message)
        assertNull(error?.cause)

        val cancelled = PtySocket(asClientSession(PtyFixtureSession(failure = CancellationException("cancelled"))))
        assertTrue(runCatching { cancelled.readLoop {} }.exceptionOrNull() is CancellationException)
    }

    private fun metadata(value: String) = Frame.Binary(true, byteArrayOf(0) + value.toByteArray())

    private fun asClientSession(session: DefaultWebSocketSession) =
        object : ClientWebSocketSession, DefaultWebSocketSession by session {
            override val call: HttpClientCall get() = error("PTY reads do not use the originating call")
        }
}

/** Models Ktor's default session: close frames are filtered and the reason is available separately. */
@OptIn(InternalAPI::class)
internal class PtyFixtureSession(
    frames: List<Frame> = emptyList(),
    reason: CloseReason? = null,
    failure: Exception? = null,
) : DefaultWebSocketSession {
    override val coroutineContext: CoroutineContext = EmptyCoroutineContext
    override val closeReason = CompletableDeferred(reason)
    override val incoming = Channel<Frame>(Channel.UNLIMITED).apply {
        frames.forEach { check(trySend(it).isSuccess) }
        close(failure)
    }
    override val outgoing = Channel<Frame>(Channel.UNLIMITED)
    override val extensions: List<WebSocketExtension<*>> = emptyList()
    override var masking = false
    override var maxFrameSize = Long.MAX_VALUE
    override var pingIntervalMillis = -1L
    override var timeoutMillis = 0L

    override suspend fun flush() = Unit
    override fun start(negotiatedExtensions: List<WebSocketExtension<*>>) = Unit

    @Deprecated("Unused by this fixture")
    override fun terminate() = Unit
}
