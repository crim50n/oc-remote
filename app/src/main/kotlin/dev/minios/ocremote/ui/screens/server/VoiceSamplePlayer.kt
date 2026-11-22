package dev.minios.ocremote.ui.screens.server

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import dev.minios.ocremote.data.voice.VoiceOption
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Playback only. It never touches a Live session, API key, recorder or call service. */
internal data class VoiceSampleStatus(
    val voiceId: String? = null,
    val loading: Boolean = false,
    val error: Boolean = false,
)

internal interface VoiceSamplePlayback : AutoCloseable {
    val status: StateFlow<VoiceSampleStatus>
    fun toggle(voice: VoiceOption)
    fun stop()
}

/** Streams the twelve published OpenAI WAV demonstrations through Android media output. */
internal class VoiceSamplePlayer(context: Context) : VoiceSamplePlayback {
    private val audioManager = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    private val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(attributes)
        .setOnAudioFocusChangeListener({ change ->
            if (change == AudioManager.AUDIOFOCUS_LOSS ||
                change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT ||
                change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) stop()
        }, Handler(Looper.getMainLooper()))
        .build()
    private val mutableStatus = MutableStateFlow(VoiceSampleStatus())
    override val status: StateFlow<VoiceSampleStatus> = mutableStatus.asStateFlow()
    private var player: MediaPlayer? = null
    private var focusHeld = false

    override fun toggle(voice: VoiceOption) {
        val url = voice.sampleUrl ?: return
        // No arbitrary URI or user input can reach the platform player.
        if (!url.startsWith("https://assets.ctfassets.net/kftzwdyauwt9/") || !url.endsWith(".wav")) return
        if (mutableStatus.value.voiceId == voice.id && !mutableStatus.value.error) {
            stop()
            return
        }
        stop()
        if (audioManager.requestAudioFocus(focusRequest) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            mutableStatus.value = VoiceSampleStatus(voiceId = voice.id, error = true)
            return
        }
        focusHeld = true
        val instance = MediaPlayer()
        player = instance
        mutableStatus.value = VoiceSampleStatus(voiceId = voice.id, loading = true)
        try {
            instance.setAudioAttributes(attributes)
            instance.setOnPreparedListener { prepared ->
                if (player === prepared) {
                    try {
                        prepared.start()
                        mutableStatus.value = VoiceSampleStatus(voiceId = voice.id)
                    } catch (_: IllegalStateException) {
                        fail(prepared)
                    }
                }
            }
            instance.setOnCompletionListener { completed ->
                if (player === completed) stop()
            }
            instance.setOnErrorListener { failed, _, _ ->
                fail(failed)
                true
            }
            instance.setDataSource(url)
            instance.prepareAsync()
        } catch (_: Exception) {
            fail(instance)
        }
    }

    private fun fail(instance: MediaPlayer) {
        if (player !== instance) return
        val id = mutableStatus.value.voiceId
        stop()
        mutableStatus.value = VoiceSampleStatus(voiceId = id, error = true)
    }

    override fun stop() {
        val previous = player
        player = null
        if (previous != null) {
            runCatching {
                previous.setOnPreparedListener(null)
                previous.setOnCompletionListener(null)
                previous.setOnErrorListener(null)
                previous.release()
            }
        }
        if (focusHeld) {
            focusHeld = false
            audioManager.abandonAudioFocusRequest(focusRequest)
        }
        mutableStatus.value = VoiceSampleStatus()
    }

    override fun close() = stop()
}
