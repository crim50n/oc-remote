package dev.minios.ocremote.domain.model

enum class WebOpeningPreference {
    ASK, IN_APP, EXTERNAL_BROWSER;

    companion object {
        /** Missing keys (including upgrades) and unknown future values always ask. */
        fun fromStoredValue(value: String?): WebOpeningPreference =
            entries.firstOrNull { it.name == value } ?: ASK
    }
}
