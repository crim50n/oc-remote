package dev.minios.ocremote.domain.model

/** Stable local preference IDs; label and palette are supplied by the UI. */
enum class AppAccentColor(val id: String) {
    DEFAULT("default"),
    BLUE("blue"),
    TEAL("teal"),
    ROSE("rose"),
    AMBER("amber"),
    PURPLE("purple"),
    GREEN("green");

    companion object {
        fun fromStoredId(id: String?): AppAccentColor = entries.firstOrNull { it.id == id } ?: DEFAULT
    }
}
