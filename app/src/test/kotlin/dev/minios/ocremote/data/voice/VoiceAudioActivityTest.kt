package dev.minios.ocremote.data.voice

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class VoiceAudioActivityTest {
    @Test fun invalidQuietAndBoundedSamplesNeverInventSpeech() {
        assertEquals(0f, normalizedVoiceLevel(Float.NaN))
        assertEquals(0f, normalizedVoiceLevel(Float.POSITIVE_INFINITY))
        assertEquals(0f, normalizedVoiceLevel(-1f))
        assertEquals(0f, normalizedVoiceLevel(0.003f))
        assertEquals(1f, normalizedVoiceLevel(3f))
        assertTrue(normalizedVoiceLevel(0.08f) > normalizedVoiceLevel(0.02f))
        assertEquals(0f, pcm16Rms(ByteArray(0)))
        assertEquals(0f, pcm16Rms(byteArrayOf(1)))
        assertEquals(0f, pcm16Rms(byteArrayOf(0, 0), -1, 2))
        assertEquals(0f, pcm16Rms(byteArrayOf(0, 0), 1, 2))
    }
    @Test fun signedPcmAndSlicesMeasureOnlySuppliedSamples() {
        assertEquals(1f, pcm16Rms(byteArrayOf(0, -128)), 0.0001f)
        assertEquals(0.5f, pcm16Rms(byteArrayOf(0, 0, 0, 64, 0, 0), 2, 2), 0.0001f)
        val data = ByteArray(960)
        for (i in 0 until 480) {
            val sample = (sin(i * 2 * PI / 48) * 16384).toInt()
            data[2*i] = sample.toByte(); data[2*i+1] = (sample shr 8).toByte()
        }
        assertEquals(0.35355f, pcm16Rms(data), 0.001f)
    }
    @Test fun silenceMuteAndRetiredCallbacksClearIndependentChannels() {
        var now = 0L
        val meter = VoiceAudioMeter { now }
        assertEquals(VoiceAudioLevels(), meter.read())
        meter.input(0.1f); meter.output(0.2f)
        assertTrue(meter.read().user > 0f); assertTrue(meter.read().assistant > 0f)
        assertEquals(0f, meter.read(muted = true).user)
        assertTrue(meter.read(muted = true).assistant > 0f)
        now = 161
        assertEquals(VoiceAudioLevels(), meter.read())
        meter.output(0.3f); assertEquals(0f, meter.read().user)
        meter.clear(); assertEquals(VoiceAudioLevels(), meter.read())
    }
    @Test fun socketPlaybackFollowsHeadAndFlushInsteadOfNetworkBacklog() {
        val levels = VoicePlaybackLevels()
        val quiet = ByteArray(8)
        val loud = byteArrayOf(0,64,0,64,0,64,0,64)
        levels.written(quiet,0,8);levels.written(loud,0,8)
        assertEquals(0f, levels.at(0))
        assertEquals(0.5f, levels.at(4),0.0001f)
        assertEquals(0f, levels.at(8))
        levels.written(loud,0,8);levels.clear();assertEquals(0f,levels.at(0))
    }
}
