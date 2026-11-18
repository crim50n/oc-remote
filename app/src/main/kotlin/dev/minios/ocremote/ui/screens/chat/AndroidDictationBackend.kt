package dev.minios.ocremote.ui.screens.chat

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.annotation.RequiresApi
import java.util.Locale
import dev.minios.ocremote.logging.AppLogger as Log

internal class AndroidDictationBackend(private val context: Context) : DictationBackend {
    private var recognizer: SpeechRecognizer? = null
    private var audio: DictationPcmPipe? = null
    private var closed = false
    private var stopping = false
    private var preparation: DictationSupportProbe? = null
    private var recognitionStarted = false
    private val main = Handler(Looper.getMainLooper())
    private val transcript = DictationTranscript()

    override fun start(listener: DictationBackend.Listener) {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (Build.VERSION.SDK_INT >= 33) {
            prepare(listener)
        } else {
            beginRecognition(DictationRecognitionSelection(
                DictationRecognizerKind.DEFAULT, Locale.getDefault().toLanguageTag(), supportKnown = false,
            ), listener)
        }
    }

    @RequiresApi(33)
    private fun prepare(listener: DictationBackend.Listener) {
        val availability = dictationServiceAvailability(context)
        val owner = DictationSupportProbe(
            locale = Locale.getDefault(),
            onDeviceAvailable = availability.onDevice,
            defaultAvailable = availability.default,
            createProbe = { AndroidDictationRecognizerProbe(context, it) },
            canStart = { !closed && !stopping },
            schedule = { delay, task ->
                val runnable = Runnable { task() }
                main.postDelayed(runnable, delay)
                val cancel: () -> Unit = { main.removeCallbacks(runnable) }
                cancel
            },
            nowMillis = SystemClock::uptimeMillis,
            onReady = { selected ->
                preparation = null
                listener.preparing()
                if (!closed && !stopping) beginRecognition(selected, listener)
            },
            onPreparing = listener::preparing,
            onWaitingForModel = listener::waitingForModel,
            onFailure = listener::failure,
            diagnose = { Log.e("ComposerDictation", it.logMessage()) },
        )
        preparation = owner
        owner.check()
    }

    private fun beginRecognition(selection: DictationRecognitionSelection, listener: DictationBackend.Listener) {
        if (closed || stopping) return
        try {
            startSelectedRecognition(selection, listener)
        } catch (e: Exception) {
            if (closed) return
            val piped = Build.VERSION.SDK_INT >= 33
            Log.e("ComposerDictation", DictationDiagnostic(
                if (piped) DictationDiagnosticStage.PCM_START else DictationDiagnosticStage.LEGACY_RECOGNITION,
                exception = dictationExceptionCode(e),
            ).logMessage())
            listener.failure(when (e) {
                is SecurityException -> DictationFailure.PERMISSION
                is UnsupportedOperationException -> if (piped) DictationFailure.UNSUPPORTED else DictationFailure.SERVICE
                else -> if (piped) DictationFailure.PCM_SERVICE else DictationFailure.SERVICE
            })
        }
    }

    private fun startSelectedRecognition(selection: DictationRecognitionSelection, listener: DictationBackend.Listener) {
        // Official odb.d -> hdb.b -> ga case16: choose on-device only after availability/model
        // preparation. A fresh default recognizer is the bounded fallback, not a package override.
        val service = if (selection.kind == DictationRecognizerKind.ON_DEVICE && Build.VERSION.SDK_INT >= 31) {
            SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        } else {
            SpeechRecognizer.createSpeechRecognizer(context)
        }
        recognizer = service
        Log.e("ComposerDictation", DictationDiagnostic(
            DictationDiagnosticStage.LANGUAGE_SELECTION,
            action = if (selection.kind == DictationRecognizerKind.ON_DEVICE) "on_device_selected" else "default_selected",
        ).logMessage())
        service.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                if (!closed) {
                    if (audio != null) audio?.recognizerReady() else listener.listening()
                }
            }
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) {
                // Legacy recognizer meter only; API33+ uses the existing PCM source instead.
                if (!closed && !stopping && audio == null)
                    listener.level(if (rmsdB.isFinite()) (rmsdB / 12f).coerceIn(0f, 1f) else 0f)
            }
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() {
                if (!closed && audio == null) listener.finishing()
            }
            override fun onError(error: Int) {
                if (closed) return
                val piped = audio != null
                Log.e("ComposerDictation", DictationDiagnostic(
                    if (piped) DictationDiagnosticStage.PCM_RECOGNITION
                    else DictationDiagnosticStage.LEGACY_RECOGNITION,
                    error,
                ).logMessage())
                listener.failure(dictationRecognitionFailure(error, piped))
            }
            override fun onResults(results: Bundle?) {
                if (!closed) listener.final(transcript.final(resultText(results)))
            }
            override fun onPartialResults(partialResults: Bundle?) {
                if (!closed) listener.partial(transcript.preview(resultText(partialResults)))
            }
            override fun onSegmentResults(segmentResults: Bundle) {
                if (!closed) {
                    transcript.segment(resultText(segmentResults))
                    listener.partial(transcript.preview(""))
                }
            }
            override fun onEndOfSegmentedSession() {
                if (!closed) listener.final(transcript.final())
            }
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, selection.language)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            if (Build.VERSION.SDK_INT >= 33) {
                putExtra(
                    RecognizerIntent.EXTRA_ENABLE_FORMATTING,
                    RecognizerIntent.FORMATTING_OPTIMIZE_LATENCY,
                )
                // Formatting returns the formatted hypothesis first, followed by raw text.
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 2)
            } else {
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }
        }
        if (Build.VERSION.SDK_INT >= 33) startPipe(service, intent, listener)
        else service.startListening(intent) // API26–32 documented legacy path: NO app AudioRecord.
    }

    @RequiresApi(33)
    private fun startPipe(service: SpeechRecognizer, intent: Intent, listener: DictationBackend.Listener) {
        audio = DictationPcmPipe(main, prepared = { source ->
            if (!closed && !stopping && !recognitionStarted) {
                intent.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, source)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, DictationPcmPipe.RATE)
                    .putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
                recognitionStarted = true
                try {
                    // Like official le case12: the selected, prepared PCM request starts once.
                    service.startListening(intent)
                } catch (e: Exception) {
                    if (!closed) {
                        Log.e("ComposerDictation", DictationDiagnostic(
                            DictationDiagnosticStage.PCM_START, exception = dictationExceptionCode(e),
                        ).logMessage())
                        listener.failure(when (e) {
                            is SecurityException -> DictationFailure.PERMISSION
                            is UnsupportedOperationException -> DictationFailure.UNSUPPORTED
                            else -> DictationFailure.PCM_SERVICE
                        })
                    }
                }
            }
        }, listening = { if (!closed) listener.listening() },
            level = { if (!closed && !stopping) listener.level(it) },
            failed = {
                if (!closed) {
                    Log.e("ComposerDictation", DictationDiagnostic(
                        DictationDiagnosticStage.PCM_INPUT,
                        action = if (it == DictationFailure.UNSUPPORTED) "pipe_not_consumed" else "input_failed",
                    ).logMessage())
                    listener.failure(it)
                }
            }).also { it.start() }
    }

    override fun stop() {
        check(Looper.myLooper() == Looper.getMainLooper())
        stopping = true
        if (audio != null) {
            // AUDIO_SOURCE segmented sessions finalize on producer EOF, not stopListening().
            audio?.finish()
        } else recognizer?.stopListening()
    }

    override fun close() {
        check(Looper.myLooper() == Looper.getMainLooper())
        closed = true
        preparation?.close()
        preparation = null
        audio?.cancel()
        audio = null
        val service = recognizer
        recognizer = null
        try { service?.cancel() } finally { service?.destroy() }
    }

    private fun resultText(bundle: Bundle?): String =
        bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
}

internal data class DictationServiceAvailability(val onDevice: Boolean, val default: Boolean)

internal fun dictationServiceAvailability(context: Context): DictationServiceAvailability {
    fun available(check: () -> Boolean): Boolean = try {
        check()
    } catch (e: Exception) {
        Log.e("ComposerDictation", DictationDiagnostic(
            DictationDiagnosticStage.LANGUAGE_SELECTION,
            action = "availability_failed",
            exception = dictationExceptionCode(e),
        ).logMessage())
        false
    }
    return DictationServiceAvailability(
        onDevice = Build.VERSION.SDK_INT >= 33 && available { SpeechRecognizer.isOnDeviceRecognitionAvailable(context) },
        default = available { SpeechRecognizer.isRecognitionAvailable(context) },
    )
}
