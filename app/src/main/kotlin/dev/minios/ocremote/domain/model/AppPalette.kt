package dev.minios.ocremote.domain.model

/** Stable local preference IDs, independent of the app's light/dark mode. */
enum class AppPalette(val id: String) {
    OC_MINT("oc_mint"),
    OC_MINT_MONO("oc_mint_white"), // Retain the saved ID of the original light-only version.
    CUSTOM("custom"),
    // Keep the old ID for explicitly saved defaults and standalone accents.
    CLASSIC("default"),
    CATPPUCCIN_LATTE("catppuccin_latte"),
    CATPPUCCIN_FRAPPE("catppuccin_frappe"),
    CATPPUCCIN_MACCHIATO("catppuccin_macchiato"),
    CATPPUCCIN_MOCHA("catppuccin_mocha"),
    DRACULA("dracula"),
    NORD("nord"),
    SOLARIZED_LIGHT("solarized_light"),
    SOLARIZED_DARK("solarized_dark"),
    GRUVBOX_DARK("gruvbox_dark");

    val supportsStandaloneAccent: Boolean get() = this == CLASSIC

    companion object {
        val DEFAULT = OC_MINT_MONO
    }

    /** Pairs with identical variants share a picker row without rewriting saved preferences. */
    internal val representative: AppPalette
        get() = when (this) {
            CATPPUCCIN_LATTE -> CATPPUCCIN_MOCHA
            SOLARIZED_DARK -> SOLARIZED_LIGHT
            else -> this
        }
}
