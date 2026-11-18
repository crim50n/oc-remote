package dev.minios.ocremote.data.voice

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoicePlaybackBufferTest {
    @Test fun partialWritesReleaseExactCreditAndDequeueOrZeroWritesDoNot() = runTest {
        val buffer = VoicePlaybackBuffer(maxBytes = 8)
        buffer.enqueue(ByteArray(8), "item", 0) { true }
        val chunk = requireNotNull(buffer.receive())
        assertEquals(8, buffer.pendingBytes)
        buffer.consumed(chunk, 0)
        assertEquals(8, buffer.pendingBytes)
        buffer.consumed(chunk, 2)
        assertEquals(6, buffer.pendingBytes)
        buffer.consumed(chunk, 6)
        assertEquals(0, buffer.pendingBytes)
        buffer.close()
    }

    @Test fun producerAheadOfPlaybackWaitsWithoutDroppingSpeechOrFailingAfterAMinute() = runTest {
        val buffer = VoicePlaybackBuffer(maxBytes = 8)
        buffer.enqueue(ByteArray(8) { 1 }, "one", 0) { true }
        val first = requireNotNull(buffer.receive())
        val producer = async { buffer.enqueue(ByteArray(4) { 2 }, "two", 0) { true } }
        runCurrent()
        advanceTimeBy(120_000); runCurrent()
        assertFalse(producer.isCompleted)
        assertEquals(8, buffer.pendingBytes)
        buffer.consumed(first, 2); runCurrent()
        assertFalse(producer.isCompleted)
        buffer.consumed(first, 2); runCurrent()
        assertTrue(producer.await())
        assertEquals(8, buffer.pendingBytes)
        buffer.consumed(first, 4)
        val second = requireNotNull(buffer.receive())
        assertEquals("two", second.item)
        assertArrayEquals(ByteArray(4) { 2 }, second.bytes)
        buffer.consumed(second, 4)
        assertEquals(0, buffer.pendingBytes)
        buffer.close()
    }

    @Test fun manyChunksDrainInOrderWithoutAccountingDrift() = runTest {
        val buffer = VoicePlaybackBuffer(maxBytes = 32, maxChunks = 4)
        val producer = launch {
            repeat(100) { n -> buffer.enqueue(ByteArray(8) { n.toByte() }, "item-$n", n % 2) { true } }
        }
        repeat(100) { n ->
            val chunk = requireNotNull(buffer.receive())
            assertEquals("item-$n", chunk.item)
            assertEquals(n % 2, chunk.index)
            assertArrayEquals(ByteArray(8) { n.toByte() }, chunk.bytes)
            repeat(4) { buffer.consumed(chunk, 2) }
            assertTrue(buffer.pendingBytes in 0..32)
        }
        producer.join()
        assertEquals(0, buffer.pendingBytes)
        buffer.close()
    }

    @Test fun chunkLimitIncludesInProgressChunkAndBackpressuresSmallFrames() = runTest {
        val buffer = VoicePlaybackBuffer(maxBytes = 100, maxChunks = 1)
        buffer.enqueue(ByteArray(2), "one", 0) { true }
        val chunk = requireNotNull(buffer.receive())
        val waiting = async { buffer.enqueue(ByteArray(2), "two", 0) { true } }
        runCurrent()
        assertFalse(waiting.isCompleted)
        buffer.consumed(chunk, 2); runCurrent()
        assertTrue(waiting.await())
        buffer.close()
    }

    @Test fun interruptionWakesBlockedProducerButDoesNotRequeueItsOldEpochAudio() = runTest {
        val buffer = VoicePlaybackBuffer(maxBytes = 8)
        buffer.enqueue(ByteArray(8), "old", 0) { true }
        val active = requireNotNull(buffer.receive())
        val waiting = async { buffer.enqueue(ByteArray(4), "old-later", 0) { true } }
        runCurrent()
        buffer.interrupt(); runCurrent()
        assertFalse(waiting.await())
        assertFalse(buffer.isCurrent(active))
        buffer.consumed(active, 8) // Late old writer cannot decrement a new generation's accounting.
        assertEquals(0, buffer.pendingBytes)
        assertTrue(buffer.enqueue(ByteArray(4), "new", 0) { true })
        val fresh = requireNotNull(buffer.receive())
        assertEquals("new", fresh.item)
        buffer.consumed(active, 8)
        assertEquals(4, buffer.pendingBytes)
        buffer.consumed(fresh, 4)
        assertEquals(0, buffer.pendingBytes)
        buffer.close()
    }

    @Test fun interruptClearsQueuedAndPartialChunksExactlyOnce() = runTest {
        val buffer = VoicePlaybackBuffer(maxBytes = 16)
        repeat(2) { buffer.enqueue(ByteArray(8), "old-$it", 0) { true } }
        val partial = requireNotNull(buffer.receive())
        buffer.consumed(partial, 2)
        assertEquals(14, buffer.pendingBytes)
        buffer.interrupt()
        buffer.interrupt()
        assertEquals(0, buffer.pendingBytes)
        assertFalse(buffer.isCurrent(partial))
        buffer.close()
    }

    @Test fun cancellationOfBlockedProducerDoesNotReserveOrLeakCapacity() = runTest {
        val buffer = VoicePlaybackBuffer(maxBytes = 8)
        buffer.enqueue(ByteArray(8), "one", 0) { true }
        val waiting = launch { buffer.enqueue(ByteArray(8), "cancelled", 0) { true } }
        runCurrent()
        waiting.cancelAndJoin()
        assertEquals(8, buffer.pendingBytes)
        val one = requireNotNull(buffer.receive())
        buffer.consumed(one, 8)
        assertEquals(0, buffer.pendingBytes)
        buffer.close()
    }

    @Test fun closingBufferReleasesBlockedProducerAndConsumerWithoutDeadlock() = runTest {
        val full = VoicePlaybackBuffer(maxBytes = 8)
        full.enqueue(ByteArray(8), null, 0) { true }
        val producer = async { full.enqueue(ByteArray(8), null, 0) { true } }
        val empty = VoicePlaybackBuffer()
        val consumer = async { empty.receive() }
        runCurrent()
        full.close(); empty.close(); runCurrent()
        assertFalse(producer.await())
        assertNull(consumer.await())
        assertEquals(0, full.pendingBytes)
    }

    @Test fun oversizedOrOddPcmIsRejectedWithoutUnboundedReservation() = runTest {
        val buffer = VoicePlaybackBuffer(maxBytes = 8)
        for (size in listOf(9, 10)) {
            try { buffer.enqueue(ByteArray(size), null, 0) { true }; fail() }
            catch (_: IllegalArgumentException) { }
            assertEquals(0, buffer.pendingBytes)
        }
        buffer.close()
    }
}
