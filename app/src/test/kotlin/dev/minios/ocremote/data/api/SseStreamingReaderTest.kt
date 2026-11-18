package dev.minios.ocremote.data.api

import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class SseStreamingReaderTest {
    @Test fun readsSingleDataLineBeyond64KiBAndOldOneMiBFrameLimitWithoutTruncation() = runTest {
        val payload = "x".repeat(2 * 1024 * 1024 + 17)
        val frames = readChunked("data: $payload\n\n".toByteArray(), chunkSize = 997)

        assertEquals(listOf(payload), frames.map { it.data })
    }

    @Test fun decodesUtf8BomAndCodePointsSplitAtEveryByteAndCrLfSplitAcrossReads() = runTest {
        val payload = "A😀中é𝄞\uFEFFZ"
        val frames = readChunked("\uFEFFdata: $payload\r\n\r\n".toByteArray(), chunkSize = 1)

        assertEquals(listOf(payload), frames.map { it.data })
    }

    @Test fun preservesDataWhitespaceEmptyFieldsAndMultilineSemantics() = runTest {
        val frames = readChunked((
            "\uFEFF: heartbeat\r\nretry: 01200\r\nid: first\r\nevent: custom\r\n" +
                "unknown: ignored\r\ndata: one\r\ndata:  two:three\r\ndata\r\n\r\n" +
                "data:\n\n"
            ).toByteArray(), chunkSize = 3)

        assertEquals(listOf("one\n two:three\n", ""), frames.map { it.data })
        assertEquals(listOf("custom", "message"), frames.map { it.eventType })
        assertEquals(listOf("first", "first"), frames.map { it.lastEventId })
        assertEquals(listOf(1200L, 1200L), frames.map { it.retryMillis })
    }

    @Test fun handlesCrOnlyAndIdOnlyBlocksAndRejectsInvalidRetryAndNulIds() = runTest {
        val frames = readChunked((
            "id: retained\rretry: 5\revent: discarded\r\r" +
                "id: bad\u0000id\rretry: -1\rretry: 1.5\rretry: ９\r" +
                "retry: 999999999999999999999999\rdata: first\r\r" +
                "id\rretry: 0\revent:\rdata: second\r\r"
            ).toByteArray(), chunkSize = 1)

        assertEquals(listOf("first", "second"), frames.map { it.data })
        assertEquals(listOf("retained", ""), frames.map { it.lastEventId })
        assertEquals(listOf(5L, 0L), frames.map { it.retryMillis })
        assertEquals(listOf("message", "message"), frames.map { it.eventType })
    }

    @Test fun doesNotDispatchCommentsOrUnterminatedFramesOnDisconnect() = runTest {
        for (suffix in listOf("data: truncated", "data: truncated\n", "event: ignored\n")) {
            val frames = readChunked(": heartbeat\n\ndata: complete\n\n$suffix".toByteArray(), 7)
            assertEquals(listOf("complete"), frames.map { it.data })
        }
    }

    @Test fun byteLimitCountsUtf8AndCrLfRatherThanCharacters() = runTest {
        val body = "data: é😀\r\n\r\n".toByteArray()
        val contentBytes = "data: é😀\r\n".toByteArray().size
        assertEquals(listOf("é😀"), readChunked(body, 1, contentBytes).map { it.data })

        val channel = ByteReadChannel(body)
        val error = capFailure(channel, contentBytes - 1)
        assertFalse(error.retryable)
        assertTrue(channel.isClosedForRead)
    }

    @Test fun capsAggregateDataCommentsAndIgnoredFieldsEvenWithoutNewlines() = runTest {
        for (body in listOf(
            "data: a\ndata: b\ndata: c\ndata: d\ndata: e\n\n",
            ": ${"x".repeat(100)}", // No terminator: must fail before allocating an unlimited line.
            "unknown: ${"x".repeat(100)}\n\n",
            ": small\n".repeat(10), // Many small ignored lines still belong to one frame.
            "id: ${"x".repeat(100)}\n\n",
            "retry: ${"9".repeat(100)}\n\n",
        )) {
            val channel = ByteReadChannel(body)
            val error = capFailure(channel, 32)
            assertFalse(error.retryable)
            assertTrue(error.message.orEmpty().contains("32-byte safety limit"))
            assertTrue(error.message.orEmpty().contains("reconnect manually"))
            assertFalse(error.message.orEmpty().contains(body))
            assertTrue(channel.isClosedForRead)
        }
    }

    @Test fun limitIsPerFrameRatherThanPerConnection() = runTest {
        val frames = readChunked("data: ok\n\n".repeat(1000).toByteArray(), 113, maxFrameBytes = 16)
        assertEquals(1000, frames.size)
        assertTrue(frames.all { it.data == "ok" })
    }

    @Test fun capFailureDoesNotSkipAnEventOrContinueWithPartialStateAndNewConnectionRecovers() = runTest {
        val delivered = mutableListOf<String>()
        val channel = ByteReadChannel("data: before\n\ndata: ${"x".repeat(100)}\n\ndata: after\n\n")
        try {
            readSseFrames(channel, maxFrameBytes = 32) { delivered += it.data }
            fail("Oversized event must terminate the stream")
        } catch (error: SseConnectionException) {
            assertFalse(error.retryable)
        }
        assertEquals(listOf("before"), delivered)
        assertTrue(channel.isClosedForRead)

        // Explicit recovery has fresh frame/id/retry state, not a poisoned partial frame.
        val recovered = readChunked("data: recovered\n\n".toByteArray(), 2, maxFrameBytes = 32).single()
        assertEquals("recovered", recovered.data)
        assertEquals("", recovered.lastEventId)
        assertNull(recovered.retryMillis)
    }

    @Test fun idleReadTimesOutAndClosesBody() = runTest {
        val channel = ByteChannel(autoFlush = true)
        val result = async {
            try {
                readSseFrames(channel, readTimeoutMillis = 100) { fail("No event expected") }
                null
            } catch (error: SseConnectionException) { error }
        }
        runCurrent()
        advanceTimeBy(101)
        runCurrent()

        val error = result.await()!!
        assertTrue(error.retryable)
        assertTrue(error.message.orEmpty().contains("timed out"))
        assertTrue(channel.isClosedForWrite)
    }

    @Test fun receivingLongLineBytesRefreshesIdleTimeoutBeforeLineCompletes() = runTest {
        val channel = ByteChannel(autoFlush = true)
        val writer = launch {
            for (byte in "data: ok\n\n".toByteArray()) {
                delay(60)
                channel.writeFully(byteArrayOf(byte))
            }
            channel.close(null)
        }
        val delivered = mutableListOf<String>()
        readSseFrames(channel, readTimeoutMillis = 100) { delivered += it.data }
        writer.join()
        assertEquals(listOf("ok"), delivered)
    }

    @Test fun networkFailurePropagatesWithoutDispatchingPartialData() = runTest {
        val channel = ByteChannel(autoFlush = true)
        val failure = IOException("fixture disconnect")
        val writer = launch {
            channel.writeFully("data: incomplete".toByteArray())
            yield()
            channel.close(failure)
        }
        try {
            readSseFrames(channel) { fail("Partial event must not be dispatched") }
            fail("Network failure must propagate")
        } catch (error: IOException) {
            assertEquals(failure.message, error.message)
        }
        writer.join()
        assertTrue(channel.isClosedForWrite)
    }

    @Test fun cancellationDuringPartialUtf8ClosesBodyAndIsNotConvertedToTransportFailure() = runTest {
        val channel = ByteChannel(autoFlush = true)
        val stopped = CancellationException("fixture stop")
        var cancellation: CancellationException? = null
        val reader = launch {
            try {
                readSseFrames(channel) { fail("Partial UTF-8 is not an event") }
            } catch (error: CancellationException) {
                cancellation = error
                throw error
            }
        }
        channel.writeFully("data: ".toByteArray() + byteArrayOf(0xf0.toByte(), 0x9f.toByte()))
        runCurrent()
        reader.cancel(stopped)
        reader.join()

        assertEquals(stopped.message, cancellation?.message)
        assertTrue(channel.isClosedForWrite)
    }

    @Test fun cancellationFromCollectorClosesBodyAndPropagatesUnchanged() = runTest {
        val channel = ByteReadChannel("data: complete\n\ndata: unread\n\n")
        val stopped = CancellationException("fixture collector stop")
        try {
            readSseFrames(channel) { throw stopped }
            fail("Collector cancellation must propagate")
        } catch (error: CancellationException) {
            assertSame(stopped, error)
        }
        assertTrue(channel.isClosedForRead)
    }

    private suspend fun capFailure(channel: ByteReadChannel, maxBytes: Int): SseConnectionException {
        try {
            readSseFrames(channel, maxFrameBytes = maxBytes) { fail("No event expected") }
        } catch (error: SseConnectionException) {
            return error
        }
        error("Expected frame byte limit failure")
    }

    private suspend fun readChunked(
        bytes: ByteArray,
        chunkSize: Int,
        maxFrameBytes: Int = MAX_GLOBAL_SSE_FRAME_BYTES,
    ): List<SseWireFrame> = coroutineScope {
        val channel = ByteChannel(autoFlush = true)
        val writer = launch {
            try {
                var offset = 0
                while (offset < bytes.size) {
                    val count = minOf(chunkSize, bytes.size - offset)
                    channel.writeFully(bytes, offset, count)
                    offset += count
                    yield() // Allow the reader to observe every split, including within UTF-8/CRLF.
                }
            } finally {
                channel.close(null)
            }
        }
        val frames = mutableListOf<SseWireFrame>()
        try {
            readSseFrames(channel, maxFrameBytes) { frames += it }
        } finally {
            writer.cancelAndJoin()
        }
        frames
    }
}
