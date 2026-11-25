package dev.minios.ocremote.data.voice

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceSocketInputTest {
    @Test fun mutedStartupIsReadyBeforeCaptureAndOnlyAnUnmutedCurrentFrameIsSent() = runTest {
        val muted = MutableStateFlow(true)
        val pcm = Channel<ByteArray>(Channel.UNLIMITED)
        val events = mutableListOf<String>()
        val sent = mutableListOf<Byte>()
        val job = launch {
            captureVoiceSocketInput(muted, { true }, { events += "ready" }, { started, send ->
                events += "recording"
                started()
                for (frame in pcm) send(frame)
            }) { sent += it.single() }
        }
        runCurrent()
        assertEquals(listOf("ready"), events)
        assertTrue(sent.isEmpty())

        muted.value = false; runCurrent()
        pcm.send(byteArrayOf(1)); runCurrent()
        assertEquals(listOf("ready", "recording"), events)
        assertEquals(listOf<Byte>(1), sent)
        muted.value = true
        pcm.send(byteArrayOf(2)); runCurrent()
        assertEquals(listOf<Byte>(1), sent)
        job.cancelAndJoin()
    }

    @Test fun canceledOrInvalidatedMutedStartupCannotOpenTheRecorderAfterUnmute() = runTest {
        val muted = MutableStateFlow(true)
        var starts = 0
        fun runInput(current: () -> Boolean) = launch {
            captureVoiceSocketInput(muted, current, {}, { _, _ -> starts++ }, { fail("Unexpected PCM") })
        }
        val ended = runInput { true }
        runCurrent()
        ended.cancelAndJoin()
        var live = true
        val obsolete = runInput { live }
        runCurrent()
        live = false
        muted.value = false
        runCurrent()
        assertTrue(obsolete.isCancelled)
        assertEquals(0, starts)
    }
}
