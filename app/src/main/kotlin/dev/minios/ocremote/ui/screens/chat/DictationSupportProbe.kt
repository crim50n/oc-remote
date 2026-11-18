package dev.minios.ocremote.ui.screens.chat

import android.speech.SpeechRecognizer
import java.util.Locale

/** Fixed codes only: never include an Intent, exception message, audio or recognized text. */
internal enum class DictationDiagnosticStage(val code: Int) {
    SUPPORT_QUERY(1),
    PCM_START(2),
    PCM_RECOGNITION(3),
    LEGACY_RECOGNITION(4),
    PCM_INPUT(5),
    LANGUAGE_SELECTION(6),
    MODEL_PREPARATION(7),
}

internal data class DictationDiagnostic(
    val stage: DictationDiagnosticStage,
    val code: Int = 0,
    val action: String = "failed",
    val exception: String = "none",
) {
    fun logMessage(): String =
        "Dictation stage=${stage.code} code=$code action=$action exception=$exception"
}

/**
 * Official dictation preparation: on-device availability -> bare support query -> locale/model
 * selection -> fresh selected recognizer for PCM. No microphone is opened by this coordinator.
 * Main-thread-only. Every async callback/timer is both owner- and operation-scoped.
 */
internal class DictationSupportProbe(
    private val locale: Locale,
    private val onDeviceAvailable: Boolean,
    private val defaultAvailable: Boolean,
    private val createProbe: (DictationRecognizerKind) -> DictationRecognizerProbe,
    private val canStart: () -> Boolean,
    private val schedule: (Long, () -> Unit) -> (() -> Unit),
    private val nowMillis: () -> Long,
    private val onReady: (DictationRecognitionSelection) -> Unit,
    private val onPreparing: () -> Unit,
    private val onWaitingForModel: () -> Unit,
    private val onFailure: (DictationFailure) -> Unit,
    private val diagnose: (DictationDiagnostic) -> Unit,
) {
    private enum class State { NEW, QUERYING, DOWNLOADING, WAITING, COMPLETE, CLOSED }
    private var state = State.NEW
    private var kind = DictationRecognizerKind.DEFAULT
    private var probe: DictationRecognizerProbe? = null
    private var operation = 0L
    private var modelLanguage: String? = null
    private var downloadRequested = false
    private var modelStartedAt = 0L
    private var modelEpoch = 0L
    private var pollEpoch = 0L
    private var cancelPoll: (() -> Unit)? = null
    private var cancelModelDeadline: (() -> Unit)? = null

    fun check() {
        if (state != State.NEW || !canStart()) return
        kind = when {
            onDeviceAvailable -> DictationRecognizerKind.ON_DEVICE
            defaultAvailable -> DictationRecognizerKind.DEFAULT
            else -> {
                fail(DictationFailure.UNAVAILABLE)
                return
            }
        }
        openProbe()
    }

    private fun openProbe() {
        if (!canStart()) return
        onPreparing()
        if (!canStart()) return
        try {
            probe = createProbe(kind)
        } catch (e: Exception) {
            diagnose(DictationDiagnostic(
                DictationDiagnosticStage.LANGUAGE_SELECTION, exception = dictationExceptionCode(e),
            ))
            if (e is UnsupportedOperationException && kind == DictationRecognizerKind.ON_DEVICE) {
                fallbackOrFail(DictationFailure.UNAVAILABLE)
            } else {
                fail(if (e is SecurityException) DictationFailure.PERMISSION else DictationFailure.SERVICE)
            }
            return
        }
        query()
    }

    private fun query() {
        if (!active()) return
        ++pollEpoch
        cancelPoll?.invoke()
        cancelPoll = null
        state = State.QUERYING
        val ticket = ++operation
        try {
            probe?.query(object : DictationRecognizerProbe.SupportCallback {
                override fun supported(languages: DictationLanguageSupport) {
                    if (!accepts(ticket, State.QUERYING)) return
                    ++operation
                    select(languages)
                }
                override fun error(code: Int) {
                    if (!accepts(ticket, State.QUERYING)) return
                    ++operation
                    if (code == SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT) {
                        diagnose(DictationDiagnostic(
                            DictationDiagnosticStage.SUPPORT_QUERY, code,
                            action = if (modelLanguage == null) "attempt_pcm" else "model_support_unknown",
                        ))
                        unknownSupport()
                    } else {
                        diagnose(DictationDiagnostic(DictationDiagnosticStage.SUPPORT_QUERY, code))
                        val failure = dictationRecognitionFailure(code, piped = false)
                        if (failure == DictationFailure.LANGUAGE_UNSUPPORTED ||
                            failure == DictationFailure.LANGUAGE_UNAVAILABLE
                        ) fallbackOrFail(failure) else fail(failure)
                    }
                }
            })
        } catch (e: UnsupportedOperationException) {
            if (!accepts(ticket, State.QUERYING)) return
            ++operation
            diagnose(DictationDiagnostic(
                DictationDiagnosticStage.SUPPORT_QUERY,
                action = if (modelLanguage == null) "attempt_pcm" else "model_support_unknown",
                exception = "unsupported_operation",
            ))
            unknownSupport()
        } catch (e: Exception) {
            if (!accepts(ticket, State.QUERYING)) return
            ++operation
            diagnose(DictationDiagnostic(
                DictationDiagnosticStage.SUPPORT_QUERY, exception = dictationExceptionCode(e),
            ))
            fail(if (e is SecurityException) DictationFailure.PERMISSION else DictationFailure.SERVICE)
        }
    }

    private fun unknownSupport() {
        // Preserve the bounded code14 path, but never pretend an unverified model downloaded.
        if (modelLanguage != null) {
            fallbackOrFail(DictationFailure.LANGUAGE_UNAVAILABLE)
        } else {
            complete(selectDictationLanguage(locale, null)!!, supportKnown = false)
        }
    }

    private fun select(languages: DictationLanguageSupport) {
        if (!active()) return
        val onDevice = kind == DictationRecognizerKind.ON_DEVICE
        val candidates = if (onDevice) languages.installed + languages.pending + languages.supported
            else languages.online + languages.installed
        val language = modelLanguage ?: selectDictationLanguage(locale, candidates)
        if (language == null) {
            fallbackOrFail(DictationFailure.LANGUAGE_UNSUPPORTED)
            return
        }
        if (modelLanguage == null) {
            diagnose(DictationDiagnostic(
                DictationDiagnosticStage.LANGUAGE_SELECTION,
                action = when {
                    language.equals(locale.toLanguageTag(), ignoreCase = true) -> "language_exact"
                    Locale.forLanguageTag(language).language == locale.language -> "language_same"
                    else -> "language_en_us"
                },
            ))
        }
        if (!onDevice || languages.installed.containsDictationLanguage(language)) {
            complete(language, supportKnown = true)
            return
        }
        val pending = languages.pending.containsDictationLanguage(language)
        val supported = languages.supported.containsDictationLanguage(language)
        if (!pending && !supported && modelLanguage == null
        ) {
            fallbackOrFail(DictationFailure.LANGUAGE_UNAVAILABLE)
            return
        }
        if (modelLanguage == null) {
            modelLanguage = language
            modelStartedAt = nowMillis()
            val epoch = ++modelEpoch
            onWaitingForModel()
            if (!active()) return
            cancelModelDeadline = schedule(MODEL_WAIT_MS) {
                if (active() && epoch == modelEpoch && kind == DictationRecognizerKind.ON_DEVICE) {
                    fallbackOrFail(DictationFailure.LANGUAGE_UNAVAILABLE)
                }
            }
        }
        if (!pending && nowMillis() - modelStartedAt >= MODEL_NOT_PENDING_WAIT_MS
        ) {
            fallbackOrFail(DictationFailure.LANGUAGE_UNAVAILABLE)
            return
        }
        if (!pending && supported && !downloadRequested) {
            requestDownload(language)
        } else {
            poll()
        }
    }

    private fun requestDownload(language: String) {
        if (!active()) return
        downloadRequested = true
        state = State.DOWNLOADING
        val ticket = ++operation
        diagnose(DictationDiagnostic(DictationDiagnosticStage.MODEL_PREPARATION, action = "model_download_requested"))
        try {
            probe?.download(language, object : DictationRecognizerProbe.DownloadCallback {
                override fun downloaded() {
                    if (!accepts(ticket, State.DOWNLOADING)) return
                    ++operation
                    query() // A callback is not installed-model evidence; re-read actual support.
                }
                override fun scheduled() {
                    if (!accepts(ticket, State.DOWNLOADING)) return
                    ++operation
                    diagnose(DictationDiagnostic(
                        DictationDiagnosticStage.MODEL_PREPARATION, action = "model_download_scheduled",
                    ))
                    poll()
                }
                override fun error(code: Int) {
                    if (!accepts(ticket, State.DOWNLOADING)) return
                    ++operation
                    diagnose(DictationDiagnostic(DictationDiagnosticStage.MODEL_PREPARATION, code))
                    fallbackOrFail(DictationFailure.LANGUAGE_UNAVAILABLE)
                }
            })
        } catch (e: Exception) {
            if (!accepts(ticket, State.DOWNLOADING)) return
            ++operation
            diagnose(DictationDiagnostic(
                DictationDiagnosticStage.MODEL_PREPARATION, exception = dictationExceptionCode(e),
            ))
            if (e is SecurityException) fail(DictationFailure.PERMISSION)
            else fallbackOrFail(DictationFailure.LANGUAGE_UNAVAILABLE)
        }
    }

    private fun poll() {
        if (!active()) return
        state = State.WAITING
        cancelPoll?.invoke()
        val epoch = ++pollEpoch
        cancelPoll = schedule(MODEL_POLL_MS) {
            if (epoch == pollEpoch) {
                cancelPoll = null
                if (state == State.WAITING && canStart()) query()
            }
        }
    }

    private fun fallbackOrFail(failure: DictationFailure) {
        if (!active()) return
        if (kind == DictationRecognizerKind.ON_DEVICE && defaultAvailable) {
            retireProbe()
            if (!canStart() || state == State.CLOSED) return
            kind = DictationRecognizerKind.DEFAULT
            modelLanguage = null
            diagnose(DictationDiagnostic(DictationDiagnosticStage.LANGUAGE_SELECTION, action = "default_fallback"))
            openProbe() // At most ON_DEVICE -> DEFAULT; no service/package iteration or restart loop.
        } else {
            fail(failure)
        }
    }

    private fun complete(language: String, supportKnown: Boolean) {
        if (!active()) return
        state = State.COMPLETE
        val selection = DictationRecognitionSelection(kind, language, supportKnown)
        retireProbe()
        if (canStart() && state != State.CLOSED) onReady(selection)
    }

    private fun fail(failure: DictationFailure) {
        if (!canStart() || state == State.CLOSED || state == State.COMPLETE) return
        state = State.COMPLETE
        retireProbe()
        if (canStart() && state != State.CLOSED) onFailure(failure)
    }

    fun close() {
        state = State.CLOSED
        retireProbe()
    }

    private fun retireProbe() {
        ++operation // Before close/destroy, which can synchronously deliver callbacks.
        ++modelEpoch
        ++pollEpoch
        cancelPoll?.invoke()
        cancelPoll = null
        cancelModelDeadline?.invoke()
        cancelModelDeadline = null
        val retired = probe
        probe = null
        try { retired?.close() } catch (e: Exception) {
            diagnose(DictationDiagnostic(
                DictationDiagnosticStage.LANGUAGE_SELECTION,
                action = "cleanup_failed",
                exception = dictationExceptionCode(e),
            ))
        }
    }

    private fun active(): Boolean = state != State.CLOSED && state != State.COMPLETE && canStart()
    private fun accepts(ticket: Long, expected: State): Boolean =
        ticket == operation && state == expected && canStart()

    companion object {
        const val MODEL_POLL_MS = 1_000L
        const val MODEL_NOT_PENDING_WAIT_MS = 15_000L
        const val MODEL_WAIT_MS = 300_000L
    }
}

internal fun dictationRecognitionFailure(code: Int, piped: Boolean): DictationFailure = when (code) {
    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> DictationFailure.NO_MATCH
    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> DictationFailure.PERMISSION
    SpeechRecognizer.ERROR_AUDIO -> DictationFailure.AUDIO
    SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> DictationFailure.LANGUAGE_UNSUPPORTED
    SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> DictationFailure.LANGUAGE_UNAVAILABLE
    // Code 14 is advisory ONLY at the support-query stage, never a recognition-time retry.
    else -> if (piped) DictationFailure.PCM_SERVICE else DictationFailure.SERVICE
}

internal fun dictationExceptionCode(error: Exception): String = when (error) {
    is UnsupportedOperationException -> "unsupported_operation"
    is SecurityException -> "security"
    is IllegalArgumentException -> "invalid_argument"
    is IllegalStateException -> "invalid_state"
    else -> "other"
}
