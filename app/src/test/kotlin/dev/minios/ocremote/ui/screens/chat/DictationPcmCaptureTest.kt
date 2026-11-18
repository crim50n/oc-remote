package dev.minios.ocremote.ui.screens.chat

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.ArrayDeque
import org.junit.Assert.*
import org.junit.Test

class DictationPcmCaptureTest {
    private class Source(override val bufferSamples: Int = 4096) : DictationPcmSource {
        val native = ArrayDeque<Short>()
        var continuous = false
        var reads = 0
        var stops = 0
        var closes = 0
        var stopped = false
        fun add(vararg samples: Short) { samples.forEach(native::addLast) }
        override fun read(samples: ShortArray, count: Int): Int {
            check(!stopped) { "AudioRecord contract: no read after stop" }
            reads++
            if (continuous) { samples.fill(1, 0, count); return count }
            val read = minOf(count, native.size)
            repeat(read) { samples[it] = native.removeFirst() }
            return read
        }
        override fun stop() { check(!stopped); stopped = true; stops++ }
        override fun close() { if (!stopped) stop(); closes++ }
    }

    @Test fun stopDuringStalledWriteHarvestsNativeTailBeforeStopAndDrainsEverySampleBeforeEof() {
        val source = Source().apply { add(1, 2) }
        val output = ByteArrayOutputStream()
        var stop = false
        var writes = 0
        var time = 0L
        DictationPcmCapture(source, { bytes, offset, count ->
            when (++writes) {
                1 -> 0
                2 -> { source.add(3, 4, 5, 6); stop = true; 0 }
                else -> {
                    assertTrue("Microphone must be stopped before flushing stalled frames", source.stopped)
                    minOf(2, count).also { output.write(bytes, offset, it) }
                }
            }
        }, { stop }, { false }, { time }, { time += 5 }).run()
        assertArrayEquals(dictationPcm16Bytes(shortArrayOf(1, 2, 3, 4, 5, 6), 6), output.toByteArray())
        assertTrue(source.native.isEmpty())
        assertEquals(1, source.stops)
        assertEquals(1, source.closes)
    }

    @Test fun cancelWhileStalledDiscardsCurrentQueueAndNativeTailWithoutFurtherCaptureOrWrite() {
        val source = Source().apply { add(1, 2) }
        var cancel = false
        var writes = 0
        DictationPcmCapture(source, { _, _, _ ->
            writes++; source.add(3, 4); cancel = true; 0
        }, { false }, { cancel }, { 0L }, {}).run()
        assertEquals(1, source.reads)
        assertEquals(1, writes)
        assertEquals(2, source.native.size)
        assertEquals(1, source.closes)
        assertEquals(1, source.stops)
    }

    @Test fun cancelDuringGracefulQueueFlushDiscardsRestWithoutAnotherWriteOrRead() {
        val source = Source().apply { add(1, 2, 3, 4) }
        var cancel = false
        var writes = 0
        DictationPcmCapture(source, { _, _, _ ->
            assertTrue(source.stopped)
            writes++; cancel = true; 1
        }, { true }, { cancel }, { 0L }, {}).run()
        assertEquals(2, source.reads) // Tail read plus immediate nonblocking empty read, before stop.
        assertEquals(1, writes)
        assertEquals(1, source.stops)
        assertEquals(1, source.closes)
    }

    @Test fun gracefulStopCannotChaseUnlimitedNewCaptureOrHangOnDeadConsumer() {
        val source = Source().apply { continuous = true }
        var time = 0L
        try {
            DictationPcmCapture(source, { _, _, _ -> 0 }, { true }, { false }, { time }, { time += 5 }).run()
            fail("Expected bounded flush failure")
        } catch (_: IOException) {
            assertEquals(2_000L, time)
            assertEquals(4, source.reads) // Exactly one 4096-sample native capacity, not infinite capture.
            assertEquals(1, source.stops)
            assertEquals(1, source.closes)
        }
    }

    @Test fun tricklingConsumerStillHasAbsoluteGracefulStopDeadline() {
        val source = Source().apply { add(*ShortArray(32) { 1 }) }
        var time = 0L
        try {
            DictationPcmCapture(source, { _, _, _ -> time += 250; 1 },
                { true }, { false }, { time }, {}).run()
            fail("Expected absolute flush deadline")
        } catch (_: IOException) {
            assertEquals(2_000L, time)
            assertEquals(1, source.closes)
        }
    }

    @Test fun shortWritesAndTemporaryBackpressurePreserveEveryByteWithoutDuplication() {
        val source = Source().apply { add(*ShortArray(1024) { it.toShort() }) }
        val expected = dictationPcm16Bytes(ShortArray(1024) { it.toShort() }, 1024)
        val output = ByteArrayOutputStream()
        var calls = 0
        var time = 0L
        DictationPcmCapture(source, { bytes, offset, count ->
            if (++calls % 3 == 0) 0 else minOf(3, count).also { output.write(bytes, offset, it) }
        }, { output.size() == expected.size }, { false }, { time }, { time += 5 }).run()
        assertArrayEquals(expected, output.toByteArray())
        assertEquals(1, source.closes)
    }

    @Test fun queueOverflowAndClosedPipeFailWithBoundedMemoryAndSourceCleanup() {
        val source = Source().apply { continuous = true }
        try {
            DictationPcmCapture(source, { _, _, _ -> 0 }, { false }, { false }, { 0L }, {}).run()
            fail("Expected bounded queue failure")
        } catch (e: IOException) {
            assertEquals("Dictation audio queue full", e.message)
            assertTrue(source.reads < 130)
            assertEquals(1, source.closes)
        }
        val other = Source().apply { add(1) }
        try {
            DictationPcmCapture(other, { _, _, _ -> throw IOException("closed pipe") },
                { false }, { false }, { 0L }, {}).run()
            fail("Closed pipe")
        } catch (e: IOException) { assertEquals("closed pipe", e.message); assertEquals(1, other.closes) }
    }

    @Test fun shortsUseSignedLittleEndianPcm16AndOnlyValidReadPrefix() {
        assertArrayEquals(byteArrayOf(0, 0, -1, 127, 0, -128, -1, -1, 0x34, 0x12),
            dictationPcm16Bytes(shortArrayOf(0, Short.MAX_VALUE, Short.MIN_VALUE, -1, 0x1234, 99), 5))
    }
}
