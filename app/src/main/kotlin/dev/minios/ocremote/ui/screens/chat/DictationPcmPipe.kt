package dev.minios.ocremote.ui.screens.chat

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import dev.minios.ocremote.logging.AppLogger as Log

/**
 * One foreground-owned capture worker; the recognizer receives ONLY the read end.
 * Nonblocking writes bound cancellation latency even when a service stops reading.
 * Stop harvests the native tail and drains queued frames before EOF; cancel discards them.
 */
internal class DictationPcmPipe(
    private val main: Handler,
    private val prepared: (ParcelFileDescriptor) -> Unit,
    private val listening: () -> Unit,
    private val failed: (DictationFailure) -> Unit,
    private val level: (Float) -> Unit = {},
) {
    private val cancelled = AtomicBoolean(false)
    private val stopping = AtomicBoolean(false)
    private val ready = CountDownLatch(1)
    private val pipe = ParcelFileDescriptor.createPipe()
    val source: ParcelFileDescriptor get() = pipe[0]

    init {
        try {
            if (Build.VERSION.SDK_INT < 33) throw UnsupportedOperationException("PCM dictation requires API 33")
            Os.fcntlInt(pipe[1].fileDescriptor, OsConstants.F_SETFL, OsConstants.O_NONBLOCK)
        } catch (e: Exception) {
            closeUnstartedPipe()
            throw e
        }
    }

    fun start() {
        try {
            Thread(::capture, "ocremote-dictation-pipe").start()
        } catch (e: Exception) {
            closeUnstartedPipe()
            throw e
        }
    }

    fun recognizerReady() = ready.countDown()
    fun finish() { stopping.set(true); ready.countDown() }
    fun cancel() {
        cancelled.set(true)
        ready.countDown()
        closeSource()
    }

    fun closeSource() {
        try { pipe[0].close() } catch (e: IOException) {
            Log.e("ComposerDictation", "Cannot close speech pipe reader", e)
        }
    }

    private fun closeUnstartedPipe() {
        pipe.forEach {
            try { it.close() } catch (e: IOException) {
                Log.e("ComposerDictation", "Cannot close unstarted speech pipe", e)
            }
        }
    }

    private fun write(bytes: ByteArray, offset: Int, length: Int): Int = try {
        Os.write(pipe[1].fileDescriptor, bytes, offset, length)
    } catch (e: ErrnoException) {
        if (e.errno == OsConstants.EAGAIN) 0 else throw e
    }

    @SuppressLint("MissingPermission") // Explicit UI runtime permission gate; revocation is caught below.
    private fun capture() {
        var recorder: AudioRecord? = null
        var locked = false
        try {
            // Fill the pipe with bounded silence BEFORE recognition. Once full, subsequent writable
            // capacity proves the service consumed this FD. Services ignoring AUDIO_SOURCE cannot
            // cause a competing app AudioRecord to open while their own microphone is active.
            val silence = ByteArray(1024)
            val gate = DictationPipeGate(
                stopped = { cancelled.get() || stopping.get() },
                writeSilence = { write(silence, 0, silence.size) },
                awaitWritable = {
                    val poll = android.system.StructPollfd().apply {
                        fd = pipe[1].fileDescriptor
                        events = OsConstants.POLLOUT.toShort()
                    }
                    Os.poll(arrayOf(poll), 100)
                    poll.revents.toInt() and OsConstants.POLLOUT != 0
                },
                nowMillis = SystemClock::elapsedRealtime,
            )
            if (!gate.prime()) return
            main.post { if (!cancelled.get() && !stopping.get()) prepared(source) }
            if (!ready.await(10, TimeUnit.SECONDS)) throw IOException("Speech service did not become ready")
            if (cancelled.get() || stopping.get()) return
            if (!gate.consumed()) {
                main.post { if (!cancelled.get() && !stopping.get()) failed(DictationFailure.UNSUPPORTED) }
                return
            }
            if (cancelled.get() || stopping.get()) return
            locked = microphone.tryLock(1, TimeUnit.SECONDS)
            if (!locked) throw IOException("Previous microphone cleanup still active")
            val minimum = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (minimum <= 0) throw IOException("16 kHz PCM capture unavailable")
            recorder = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                // Capture and writes are interleaved; this bounds short scheduling/backpressure gaps.
                .setBufferSizeInBytes(maxOf(minimum * 2, RATE * 2 * 2)).build()
            if (recorder.state != AudioRecord.STATE_INITIALIZED) throw IOException("Microphone initialization failed")
            if (cancelled.get() || stopping.get()) return
            recorder.startRecording()
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw IOException("Microphone did not start")
            main.post { if (!cancelled.get() && !stopping.get()) listening() }
            val active = recorder
            recorder = null // Ownership transfers to the pump, including exceptional/cancel cleanup.
            var lastLevelAt = 0L
            DictationPcmCapture(
                source = object : DictationPcmSource {
                    override val bufferSamples: Int get() = active.bufferSizeInFrames
                    override fun read(samples: ShortArray, count: Int): Int =
                        active.read(samples, 0, count, AudioRecord.READ_NON_BLOCKING)
                    override fun stop() = active.stop()
                    override fun close() {
                        try {
                            if (active.recordingState == AudioRecord.RECORDSTATE_RECORDING) active.stop()
                        } finally { active.release() }
                    }
                },
                write = ::write,
                stopping = stopping::get,
                cancelled = cancelled::get,
                nowMillis = SystemClock::elapsedRealtime,
                idle = { Thread.sleep(5) },
                level = { value ->
                    val time = SystemClock.elapsedRealtime()
                    if (time - lastLevelAt >= 50) {
                        lastLevelAt = time
                        main.post { if (!cancelled.get() && !stopping.get()) level(value) }
                    }
                },
            ).run()
        } catch (e: Exception) {
            if (!cancelled.get()) {
                Log.e("ComposerDictation", "PCM capture/pipe failed", e)
                main.post { if (!cancelled.get()) failed(
                    if (e is SecurityException) DictationFailure.PERMISSION else DictationFailure.AUDIO,
                ) }
            }
        } finally {
            try {
                if (recorder?.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop()
            } catch (e: Exception) { Log.e("ComposerDictation", "Cannot stop dictation microphone", e) }
            try { recorder?.release() } catch (e: Exception) {
                Log.e("ComposerDictation", "Cannot release dictation microphone", e)
            }
            if (locked) microphone.unlock()
            try { pipe[1].close() } catch (e: IOException) {
                Log.e("ComposerDictation", "Cannot close speech pipe writer", e)
            }
        }
    }

    companion object {
        const val RATE = 16_000
        // Serializes only the brief overlap between retired UI owners' capture cleanup.
        private val microphone = ReentrantLock()
    }
}
