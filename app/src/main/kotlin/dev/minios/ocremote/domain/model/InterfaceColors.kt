package dev.minios.ocremote.domain.model

/** One local color choice: a palette, or Classic with a standalone accent. */
data class InterfaceColors(
    val palette: AppPalette = AppPalette.DEFAULT,
    val accentColor: AppAccentColor = AppAccentColor.DEFAULT,
    val customTheme: CustomTheme? = null,
) {
    companion object {
        fun fromStoredIds(paletteId: String?, accentId: String?, customTheme: CustomTheme? = null): InterfaceColors {
            val accent = AppAccentColor.fromStoredId(accentId)
            val palette = AppPalette.entries.firstOrNull { it.id == paletteId } ?: when {
                paletteId == "oc_mint_light" -> AppPalette.OC_MINT
                // Older versions could save an accent without a palette. Unknown palettes
                // previously fell back to the same accent-capable base as a missing palette.
                accent != AppAccentColor.DEFAULT -> AppPalette.CLASSIC
                else -> AppPalette.DEFAULT
            }
            if (palette == AppPalette.CUSTOM) {
                return if (customTheme == null) InterfaceColors() else InterfaceColors(palette, customTheme = customTheme)
            }
            return InterfaceColors(palette, if (palette.supportsStandaloneAccent) accent else AppAccentColor.DEFAULT)
        }
    }
}
