package dev.minios.ocremote.ui.screens.chat

import android.content.Context
import android.content.Intent
import android.os.Build
import android.speech.ModelDownloadListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.annotation.RequiresApi

/** Capability/model owner only. It never starts recognition or opens the microphone. */
@RequiresApi(33)
internal class AndroidDictationRecognizerProbe(
    private val context: Context,
    kind: DictationRecognizerKind,
) : DictationRecognizerProbe {
    private val service = when (kind) {
        DictationRecognizerKind.ON_DEVICE -> SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        DictationRecognizerKind.DEFAULT -> SpeechRecognizer.createSpeechRecognizer(context)
    }
    private var closed = false

    override fun query(callback: DictationRecognizerProbe.SupportCallback) {
        // Official ga case17 uses a BARE recognition intent to enumerate languages. The locale
        // and PCM fd belong to the later recording intent, not this capability query.
        service.checkRecognitionSupport(
            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH),
            context.mainExecutor,
            object : RecognitionSupportCallback {
                override fun onSupportResult(recognitionSupport: RecognitionSupport) {
                    if (!closed) callback.supported(DictationLanguageSupport(
                        installed = recognitionSupport.installedOnDeviceLanguages.toList(),
                        pending = recognitionSupport.pendingOnDeviceLanguages.toList(),
                        supported = recognitionSupport.supportedOnDeviceLanguages.toList(),
                        online = recognitionSupport.onlineLanguages.toList(),
                    ))
                }
                override fun onError(error: Int) {
                    if (!closed) callback.error(error)
                }
            },
        )
    }

    override fun download(language: String, callback: DictationRecognizerProbe.DownloadCallback) {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
        if (Build.VERSION.SDK_INT >= 34) {
            downloadWithEvents(intent, callback)
        } else {
            service.triggerModelDownload(intent)
            // API33 has no completion callback. This means poll, NOT that installation succeeded.
            if (!closed) callback.scheduled()
        }
    }

    @RequiresApi(34)
    private fun downloadWithEvents(intent: Intent, callback: DictationRecognizerProbe.DownloadCallback) {
        service.triggerModelDownload(intent, context.mainExecutor, object : ModelDownloadListener {
            override fun onProgress(completedPercent: Int) = Unit
            override fun onSuccess() {
                if (!closed) callback.downloaded()
            }
            override fun onScheduled() {
                if (!closed) callback.scheduled()
            }
            override fun onError(error: Int) {
                if (!closed) callback.error(error)
            }
        })
    }

    override fun close() {
        if (closed) return
        closed = true
        service.destroy()
    }
}
