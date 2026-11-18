package dev.minios.ocremote.ui.screens.chat

import java.util.Locale

internal enum class DictationRecognizerKind { ON_DEVICE, DEFAULT }

internal data class DictationLanguageSupport(
    val installed: List<String> = emptyList(),
    val pending: List<String> = emptyList(),
    val supported: List<String> = emptyList(),
    val online: List<String> = emptyList(),
)

internal data class DictationRecognitionSelection(
    val kind: DictationRecognizerKind,
    val language: String,
    val supportKnown: Boolean,
)

/** Official odb.b: exact locale, first same-language entry, then en-US; never an arbitrary model. */
internal fun selectDictationLanguage(locale: Locale, candidates: List<String>?): String? {
    val preferred = normalizeDictationLanguage(locale.toLanguageTag()) ?: "en-US"
    if (candidates == null) return preferred // Capability query unavailable, not an empty support list.
    val languages = candidates.mapNotNull(::normalizeDictationLanguage).distinct()
    return languages.firstOrNull { it.equals(preferred, ignoreCase = true) }
        ?: languages.firstOrNull { Locale.forLanguageTag(it).language == locale.language }
        ?: languages.firstOrNull { it.equals("en-US", ignoreCase = true) }
}

internal fun normalizeDictationLanguage(tag: String): String? {
    val language = Locale.forLanguageTag(tag.trim().replace('_', '-'))
    return language.toLanguageTag().takeIf { language.language.isNotEmpty() && it != "und" }
}

internal fun List<String>.containsDictationLanguage(tag: String): Boolean =
    any { normalizeDictationLanguage(it)?.equals(tag, ignoreCase = true) == true }

internal interface DictationRecognizerProbe {
    interface SupportCallback {
        fun supported(languages: DictationLanguageSupport)
        fun error(code: Int)
    }
    interface DownloadCallback {
        fun downloaded()
        fun scheduled()
        fun error(code: Int)
    }

    fun query(callback: SupportCallback)
    fun download(language: String, callback: DownloadCallback)
    fun close()
}
