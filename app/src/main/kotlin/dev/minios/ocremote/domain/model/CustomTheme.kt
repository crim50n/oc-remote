package dev.minios.ocremote.domain.model

/** Opaque 24-bit sRGB, with no platform or Material color dependency. */
@JvmInline
value class ThemeRgb(val rgb: Int) {
    init {
        require(rgb in 0..0xFFFFFF)
    }

    fun toHex(): String = "#" + rgb.toString(16).padStart(6, '0').uppercase()

    companion object {
        private val hexPattern = Regex("[0-9a-fA-F]{6}")

        fun parse(input: String): ThemeRgb? = input.trim().removePrefix("#")
            .takeIf(hexPattern::matches)?.toInt(16)?.let(::ThemeRgb)
    }
}

data class CustomThemeColors(
    val roles: Map<ThemeColorRole, ThemeRgb>,
    val legacyChatStyling: Boolean = false,
    val legacySourceAccent: ThemeRgb? = null,
) {
    constructor(accent: ThemeRgb, canvas: ThemeRgb, outgoing: ThemeRgb, assistant: ThemeRgb) : this(
        mapOf(
            ThemeColorRole.PRIMARY to accent, ThemeColorRole.SURFACE to canvas,
            ThemeColorRole.OUTGOING to outgoing, ThemeColorRole.ASSISTANT to assistant,
        ),
    )

    val accent get() = get(ThemeColorRole.PRIMARY)
    val canvas get() = get(ThemeColorRole.SURFACE)
    val outgoing get() = get(ThemeColorRole.OUTGOING)
    val assistant get() = get(ThemeColorRole.ASSISTANT)

    internal val isFullPalette get() = roles.keys.containsAll(ThemeColorRole.requiredFullRoles)

    internal operator fun get(role: ThemeColorRole): ThemeRgb = roles.getValue(role)

    internal fun withColor(role: ThemeColorRole, color: ThemeRgb) =
        copy(roles = roles + (role to color))

    internal fun hexFields(): List<String> = listOf(accent, canvas, outgoing, assistant).map(ThemeRgb::toHex)

    companion object {
        internal const val FIELD_COUNT = 4

        internal fun fromHexFields(fields: List<String>): CustomThemeColors? {
            if (fields.size != FIELD_COUNT) return null
            val colors = fields.map { ThemeRgb.parse(it) ?: return null }
            return CustomThemeColors(colors[0], colors[1], colors[2], colors[3])
        }
    }
}

data class CustomTheme(
    val light: CustomThemeColors,
    val dark: CustomThemeColors,
    val amoled: CustomThemeColors? = null,
) {
    fun colors(darkMode: Boolean, amoledMode: Boolean = false): CustomThemeColors =
        if (darkMode) (if (amoledMode) amoled else null) ?: dark else light

    internal fun toStoredValue(): String {
        require(light.isFullPalette == dark.isFullPalette && (amoled == null || amoled.isFullPalette && dark.isFullPalette))
        return if (light.isFullPalette) fullSpec()
        else (listOf("1") + light.hexFields() + dark.hexFields()).joinToString(",")
    }

    /** A standalone palette spec: no account, sync, or other Settings data. */
    internal fun paletteSpec(): String = if (light.isFullPalette && dark.isFullPalette) fullSpec() else buildString {
        appendLine("OC Remote custom palette v1")
        for ((mode, colors) in listOf("light" to light, "dark" to dark)) {
            appendLine()
            appendLine("[$mode]")
            appendLine("accent = ${colors.accent.toHex()}")
            appendLine("canvas = ${colors.canvas.toHex()}")
            appendLine("outgoing = ${colors.outgoing.toHex()}")
            append("assistant = ${colors.assistant.toHex()}")
            if (mode == "light") appendLine()
        }
    }

    private fun fullSpec(): String = buildString {
        append(FULL_HEADER)
        val modes = listOfNotNull("light" to light, "dark" to dark, amoled?.let { "amoled" to it })
        for ((mode, colors) in modes) {
            append("\n\n[$mode]")
            append("\nlegacy_chat_styling = ${colors.legacyChatStyling}")
            colors.legacySourceAccent?.let { append("\nlegacy_source_accent = ${it.toHex()}") }
            for (role in ThemeColorRole.entries) {
                colors.roles[role]?.let { append("\n${role.id} = ${it.toHex()}") }
            }
        }
    }

    companion object {
        private const val FULL_HEADER = "OC Remote custom palette v2"

        internal fun fromStoredValue(value: String?): CustomTheme? {
            if (value?.startsWith("$FULL_HEADER\n") == true) return readFull(value)
            val expectedCount = CustomThemeColors.FIELD_COUNT
            val fields = value?.split(',', limit = expectedCount * 2 + 2) ?: return null
            if (fields.size != expectedCount * 2 + 1 || fields[0] != "1") return null
            return CustomTheme(
                light = CustomThemeColors.fromHexFields(fields.subList(1, expectedCount + 1)) ?: return null,
                dark = CustomThemeColors.fromHexFields(fields.drop(expectedCount + 1)) ?: return null,
            )
        }

        private fun readFull(value: String): CustomTheme? {
            val modes = mutableMapOf<String, MutableMap<ThemeColorRole, ThemeRgb>>()
            val legacyStyling = mutableMapOf<String, Boolean>()
            val legacyAccents = mutableMapOf<String, ThemeRgb>()
            var mode: String? = null
            for (line in value.lineSequence().drop(1).filterNot(String::isBlank)) {
                if (line in listOf("[light]", "[dark]", "[amoled]")) {
                    mode = line.substring(1, line.lastIndex)
                    if (modes.put(mode, mutableMapOf()) != null) return null
                    continue
                }
                val target = mode ?: return null
                val parts = line.split(" = ", limit = 2)
                if (parts.size != 2) return null
                val (key, raw) = parts
                if (key == "legacy_chat_styling") {
                    if (legacyStyling.put(target, raw.toBooleanStrictOrNull() ?: return null) != null) return null
                } else if (key == "legacy_source_accent") {
                    if (legacyAccents.put(target, ThemeRgb.parse(raw) ?: return null) != null) return null
                } else {
                    val role = ThemeColorRole.byId[key] ?: return null
                    if (modes.getValue(target).put(role, ThemeRgb.parse(raw) ?: return null) != null) return null
                }
            }
            val palettes = modes.mapValues { (modeId, colors) ->
                CustomThemeColors(colors.toMap(), legacyStyling[modeId] ?: return null, legacyAccents[modeId])
                    .takeIf { it.isFullPalette } ?: return null
            }
            return CustomTheme(palettes["light"] ?: return null, palettes["dark"] ?: return null, palettes["amoled"])
        }
    }
}
