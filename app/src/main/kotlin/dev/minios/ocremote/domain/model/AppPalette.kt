package dev.minios.ocremote.domain.model

/** Stable local preference IDs for the app's manual color palettes. */
enum class AppPalette(val id: String, val isDark: Boolean?) {
    DEFAULT("default", null),
    CATPPUCCIN_LATTE("catppuccin_latte", false),
    CATPPUCCIN_FRAPPE("catppuccin_frappe", true),
    CATPPUCCIN_MACCHIATO("catppuccin_macchiato", true),
    CATPPUCCIN_MOCHA("catppuccin_mocha", true),
    DRACULA("dracula", true),
    NORD("nord", true),
    SOLARIZED_LIGHT("solarized_light", false),
    SOLARIZED_DARK("solarized_dark", true),
    GRUVBOX_DARK("gruvbox_dark", true);

    companion object {
        fun fromStoredId(id: String?): AppPalette = entries.firstOrNull { it.id == id } ?: DEFAULT
    }
}
