package dev.minios.ocremote.data.voice

/** Live settings captured when a call starts. */
data class VoiceOptions(
    val voice: String = DEFAULT_VOICE,
    val standbyEnabled: Boolean = true,
    val standbyIdleTimeoutSeconds: Int = DEFAULT_IDLE_TIMEOUT_SECONDS,
    val responsesEnabled: Boolean = true,
) {
    init {
        require(supportsVoice(voice)) { "Unsupported Live voice" }
        require(standbyIdleTimeoutSeconds in MIN_IDLE_TIMEOUT_SECONDS..MAX_IDLE_TIMEOUT_SECONDS) {
            "Live standby timeout must be between 5 and 60 seconds"
        }
    }

    companion object {
        const val DEFAULT_VOICE = "marin"
        const val DEFAULT_IDLE_TIMEOUT_SECONDS = 30
        const val MIN_IDLE_TIMEOUT_SECONDS = 5
        const val MAX_IDLE_TIMEOUT_SECONDS = 60

        // Official Live startup schema, verified 2026-11-22. Realtime/TTS have different catalogs.
        // https://developers.openai.com/api/reference/resources/live/methods/create
        val SUPPORTED_VOICES: List<VoiceOption> = listOf(
            "alloy", "ash", "ballad", "beacon", "bossa", "brise", "calandria", "cedar", "cinder", "compas",
            "coral", "delta", "destello", "echo", "flitz", "gleam", "halo", "harema", "hornero", "juni",
            "luciernaga", "marin", "meridian", "nira", "noeul", "nuri", "pearl", "quartz", "ripple", "sage",
            "shida", "shimmer", "sillage", "stone", "tempo", "verse", "vesper", "willow",
        ).map { VoiceOption(it, it.replaceFirstChar { first -> first.uppercaseChar() }) }

        fun supportsVoice(value: String): Boolean = SUPPORTED_VOICES.any { it.id == value }
    }
}

/** A text-first session cannot wait for microphone speech; keep the saved policy for manual Start. */
internal fun VoiceOptions.forCallStart(sendDraft: Boolean): VoiceOptions =
    if (sendDraft && standbyEnabled) copy(standbyEnabled = false) else this

/** Voice names are provider proper names; wire identifiers stay lowercase and locale-independent. */
data class VoiceOption(val id: String, val label: String) {
    internal val metadata: VoiceMetadata? get() = VoiceCatalogDetails.metadata[id]
    internal val sampleUrl: String? get() = VoiceCatalogDetails.sampleUrl(id)
}
