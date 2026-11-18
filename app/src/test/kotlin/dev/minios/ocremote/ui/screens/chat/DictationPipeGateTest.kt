package dev.minios.ocremote.ui.screens.chat

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class DictationPipeGateTest {
    @Test fun microphoneGateStaysClosedUntilFilledPipeHasBeenConsumed() {
        var writes = 0
        var polls = 0
        var time = 0L
        val gate = DictationPipeGate({ false }, { if (++writes <= 8) 1024 else 0 },
            { time += 100; ++polls == 4 }, { time })
        assertTrue(gate.prime())
        assertEquals(9, writes)
        assertEquals(0, polls)
        assertTrue(gate.consumed())
        assertEquals(4, polls)
    }

    @Test fun serviceIgnoringAudioFdNeverOpensMicrophoneGate() {
        var time = 0L
        val gate = DictationPipeGate({ false }, { 0 }, { time += 100; false }, { time })
        assertTrue(gate.prime())
        assertFalse(gate.consumed())
        assertEquals(3_000L, time)
    }

    @Test fun cancellationBeforeOrDuringConsumptionDoesNotOpenMicrophoneGate() {
        var stopped = true
        val gate = DictationPipeGate({ stopped }, { throw AssertionError("Must not write") },
            { stopped = true; true }, { 0L })
        assertFalse(gate.prime())
        assertFalse(gate.consumed())
        stopped = false
        assertFalse(gate.consumed())
    }

    @Test fun unexpectedUnboundedCapacityFailsRatherThanFillingMemoryOrLoopingForever() {
        var writes = 0
        val gate = DictationPipeGate({ false }, { writes++; 1024 }, { false }, { 0L })
        try {
            gate.prime()
            fail("Expected bounded capacity check")
        } catch (_: IOException) { assertEquals(1024, writes) }
    }
}
