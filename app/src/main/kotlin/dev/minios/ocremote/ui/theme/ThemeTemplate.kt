package dev.minios.ocremote.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import dev.minios.ocremote.domain.model.CustomTheme
import dev.minios.ocremote.domain.model.CustomThemeColors
import dev.minios.ocremote.domain.model.InterfaceColors
import dev.minios.ocremote.domain.model.ThemeColorRole
import dev.minios.ocremote.domain.model.ThemeColorRole.ASSISTANT
import dev.minios.ocremote.domain.model.ThemeColorRole.ASSISTANT_CODE
import dev.minios.ocremote.domain.model.ThemeColorRole.ASSISTANT_ERROR
import dev.minios.ocremote.domain.model.ThemeColorRole.ASSISTANT_LINK
import dev.minios.ocremote.domain.model.ThemeColorRole.ASSISTANT_LINK_STYLE
import dev.minios.ocremote.domain.model.ThemeColorRole.ASSISTANT_MENTION
import dev.minios.ocremote.domain.model.ThemeColorRole.ASSISTANT_MUTED
import dev.minios.ocremote.domain.model.ThemeColorRole.ASSISTANT_TEXT
import dev.minios.ocremote.domain.model.ThemeColorRole.ASSISTANT_WARNING
import dev.minios.ocremote.domain.model.ThemeColorRole.BACKGROUND
import dev.minios.ocremote.domain.model.ThemeColorRole.BASE_PRIMARY
import dev.minios.ocremote.domain.model.ThemeColorRole.BASE_TERTIARY
import dev.minios.ocremote.domain.model.ThemeColorRole.ERROR
import dev.minios.ocremote.domain.model.ThemeColorRole.ERROR_CONTAINER
import dev.minios.ocremote.domain.model.ThemeColorRole.INVERSE_ON_SURFACE
import dev.minios.ocremote.domain.model.ThemeColorRole.INVERSE_PRIMARY
import dev.minios.ocremote.domain.model.ThemeColorRole.INVERSE_SURFACE
import dev.minios.ocremote.domain.model.ThemeColorRole.ON_BACKGROUND
import dev.minios.ocremote.domain.model.ThemeColorRole.ON_ERROR
import dev.minios.ocremote.domain.model.ThemeColorRole.ON_ERROR_CONTAINER
import dev.minios.ocremote.domain.model.ThemeColorRole.ON_PRIMARY
import dev.minios.ocremote.domain.model.ThemeColorRole.ON_PRIMARY_CONTAINER
import dev.minios.ocremote.domain.model.ThemeColorRole.ON_SECONDARY
import dev.minios.ocremote.domain.model.ThemeColorRole.ON_SECONDARY_CONTAINER
import dev.minios.ocremote.domain.model.ThemeColorRole.ON_SURFACE
import dev.minios.ocremote.domain.model.ThemeColorRole.ON_SURFACE_VARIANT
import dev.minios.ocremote.domain.model.ThemeColorRole.ON_TERTIARY
import dev.minios.ocremote.domain.model.ThemeColorRole.ON_TERTIARY_CONTAINER
import dev.minios.ocremote.domain.model.ThemeColorRole.OUTGOING
import dev.minios.ocremote.domain.model.ThemeColorRole.OUTGOING_CODE
import dev.minios.ocremote.domain.model.ThemeColorRole.OUTGOING_ERROR
import dev.minios.ocremote.domain.model.ThemeColorRole.OUTGOING_LINK
import dev.minios.ocremote.domain.model.ThemeColorRole.OUTGOING_LINK_STYLE
import dev.minios.ocremote.domain.model.ThemeColorRole.OUTGOING_MENTION
import dev.minios.ocremote.domain.model.ThemeColorRole.OUTGOING_MUTED
import dev.minios.ocremote.domain.model.ThemeColorRole.OUTGOING_TEXT
import dev.minios.ocremote.domain.model.ThemeColorRole.OUTGOING_WARNING
import dev.minios.ocremote.domain.model.ThemeColorRole.OUTLINE
import dev.minios.ocremote.domain.model.ThemeColorRole.OUTLINE_VARIANT
import dev.minios.ocremote.domain.model.ThemeColorRole.PRIMARY
import dev.minios.ocremote.domain.model.ThemeColorRole.PRIMARY_CONTAINER
import dev.minios.ocremote.domain.model.ThemeColorRole.SCRIM
import dev.minios.ocremote.domain.model.ThemeColorRole.SECONDARY
import dev.minios.ocremote.domain.model.ThemeColorRole.SECONDARY_CONTAINER
import dev.minios.ocremote.domain.model.ThemeColorRole.SURFACE
import dev.minios.ocremote.domain.model.ThemeColorRole.SURFACE_BRIGHT
import dev.minios.ocremote.domain.model.ThemeColorRole.SURFACE_CONTAINER
import dev.minios.ocremote.domain.model.ThemeColorRole.SURFACE_CONTAINER_HIGH
import dev.minios.ocremote.domain.model.ThemeColorRole.SURFACE_CONTAINER_HIGHEST
import dev.minios.ocremote.domain.model.ThemeColorRole.SURFACE_CONTAINER_LOW
import dev.minios.ocremote.domain.model.ThemeColorRole.SURFACE_CONTAINER_LOWEST
import dev.minios.ocremote.domain.model.ThemeColorRole.SURFACE_DIM
import dev.minios.ocremote.domain.model.ThemeColorRole.SURFACE_TINT
import dev.minios.ocremote.domain.model.ThemeColorRole.SURFACE_VARIANT
import dev.minios.ocremote.domain.model.ThemeColorRole.TERTIARY
import dev.minios.ocremote.domain.model.ThemeColorRole.TERTIARY_CONTAINER
import dev.minios.ocremote.domain.model.ThemeRgb

/** A snapshot of every variant of an interface palette. */
internal data class ThemeTemplate(
    val light: CustomThemeColors,
    val dark: CustomThemeColors,
    val amoled: CustomThemeColors,
) {
    fun completeTheme(): CustomTheme = CustomTheme(light, dark, amoled)

    fun colors(darkMode: Boolean, amoledMode: Boolean): CustomThemeColors = when {
        !darkMode -> light
        amoledMode -> amoled
        else -> dark
    }
}

internal fun interfaceThemeTemplate(choice: InterfaceColors): ThemeTemplate {
    fun snapshot(dark: Boolean, amoled: Boolean = false): CustomThemeColors {
        val source = choice.customTheme?.colors(dark, amoled)
        val original = source?.let { if (it.isFullPalette) it.legacySourceAccent else it.accent }
        return resolveInterfacePalette(choice, dark, amoled).editableColors().copy(legacySourceAccent = original)
    }
    return ThemeTemplate(
        light = snapshot(false),
        dark = snapshot(true),
        amoled = snapshot(true, true),
    )
}

internal fun wallpaperThemeTemplate(light: ColorScheme, dark: ColorScheme): ThemeTemplate = ThemeTemplate(
    resolveInterfacePalette(InterfaceColors(), false, wallpaper = light).editableColors(),
    resolveInterfacePalette(InterfaceColors(), true, wallpaper = dark).editableColors(),
    resolveInterfacePalette(InterfaceColors(), true, true, wallpaper = dark).editableColors(),
)

/** Snapshot all Material 3 color slots plus the independently used app and message colors. */
internal fun ResolvedInterfacePalette.editableColors(): CustomThemeColors {
    val values = scheme.colorRoles().toMutableMap()
    values[BASE_PRIMARY] = base.primary.toThemeRgb()
    values[BASE_TERTIARY] = base.tertiary.toThemeRgb()
    val outgoing = custom?.outgoing ?: standardBubbleColors(true)
    val assistant = custom?.assistant ?: standardBubbleColors(false)
    values.putAll(outgoing.roles(outgoingRoles))
    values.putAll(assistant.roles(assistantRoles))
    return CustomThemeColors(values.toMap(), legacyChatStyling = outgoing.legacyStyling)
}

internal fun ResolvedInterfacePalette.standardBubbleColors(user: Boolean): CustomBubbleColors {
    val mentionColor = if (user) scheme.onPrimaryContainer else scheme.primary
    return CustomBubbleColors(
        background = scheme.standardBubbleBackground(user, amoled),
        foreground = scheme.standardBubbleForeground(user, amoled),
        muted = null,
        link = if (amoled) scheme.primary else mentionColor,
        warning = scheme.tertiary,
        error = scheme.error,
        mention = mentionColor,
        linkStyle = scheme.primary,
        inlineCode = if (amoled) scheme.onSurface else mentionColor,
        legacyStyling = false,
    )
}

internal fun ColorScheme.standardBubbleForeground(user: Boolean, amoled: Boolean): Color =
    if (user && !amoled) onPrimaryContainer else onSurface

private val outgoingRoles = BubbleRoles(
    OUTGOING, OUTGOING_TEXT, OUTGOING_LINK, OUTGOING_MENTION, OUTGOING_LINK_STYLE,
    OUTGOING_CODE, OUTGOING_WARNING, OUTGOING_ERROR, OUTGOING_MUTED,
)
private val assistantRoles = BubbleRoles(
    ASSISTANT, ASSISTANT_TEXT, ASSISTANT_LINK, ASSISTANT_MENTION, ASSISTANT_LINK_STYLE,
    ASSISTANT_CODE, ASSISTANT_WARNING, ASSISTANT_ERROR, ASSISTANT_MUTED,
)

private data class BubbleRoles(
    val background: ThemeColorRole,
    val foreground: ThemeColorRole,
    val link: ThemeColorRole,
    val mention: ThemeColorRole,
    val linkStyle: ThemeColorRole,
    val inlineCode: ThemeColorRole,
    val warning: ThemeColorRole,
    val error: ThemeColorRole,
    val muted: ThemeColorRole,
)

private fun CustomBubbleColors.roles(roles: BubbleRoles): Map<ThemeColorRole, ThemeRgb> = buildMap {
    put(roles.background, background.toThemeRgb())
    put(roles.foreground, foreground.toThemeRgb())
    put(roles.link, link.toThemeRgb())
    put(roles.mention, mention.toThemeRgb())
    put(roles.linkStyle, linkStyle.toThemeRgb())
    put(roles.inlineCode, inlineCode.toThemeRgb())
    put(roles.warning, warning.toThemeRgb())
    put(roles.error, error.toThemeRgb())
    muted?.let { put(roles.muted, it.toThemeRgb()) }
}

private fun CustomThemeColors.bubble(roles: BubbleRoles) = CustomBubbleColors(
    background = this[roles.background].toColor(),
    foreground = this[roles.foreground].toColor(),
    muted = this.roles[roles.muted]?.toColor(),
    link = this[roles.link].toColor(),
    warning = this[roles.warning].toColor(),
    error = this[roles.error].toColor(),
    mention = this[roles.mention].toColor(),
    linkStyle = this[roles.linkStyle].toColor(),
    inlineCode = this[roles.inlineCode].toColor(),
    legacyStyling = legacyChatStyling,
)

internal fun CustomThemeColors.resolveExplicitPalette(): CustomPaletteColors = CustomPaletteColors(
    scheme = toColorScheme(),
    outgoing = bubble(outgoingRoles),
    assistant = bubble(assistantRoles),
)

internal fun ColorScheme.colorRoles(): Map<ThemeColorRole, ThemeRgb> = mapOf(
    PRIMARY to primary, ON_PRIMARY to onPrimary, PRIMARY_CONTAINER to primaryContainer,
    ON_PRIMARY_CONTAINER to onPrimaryContainer, INVERSE_PRIMARY to inversePrimary,
    SECONDARY to secondary, ON_SECONDARY to onSecondary, SECONDARY_CONTAINER to secondaryContainer,
    ON_SECONDARY_CONTAINER to onSecondaryContainer,
    TERTIARY to tertiary, ON_TERTIARY to onTertiary, TERTIARY_CONTAINER to tertiaryContainer,
    ON_TERTIARY_CONTAINER to onTertiaryContainer,
    BACKGROUND to background, ON_BACKGROUND to onBackground, SURFACE to surface, ON_SURFACE to onSurface,
    SURFACE_VARIANT to surfaceVariant, ON_SURFACE_VARIANT to onSurfaceVariant, SURFACE_TINT to surfaceTint,
    INVERSE_SURFACE to inverseSurface, INVERSE_ON_SURFACE to inverseOnSurface,
    ERROR to error, ON_ERROR to onError, ERROR_CONTAINER to errorContainer, ON_ERROR_CONTAINER to onErrorContainer,
    OUTLINE to outline, OUTLINE_VARIANT to outlineVariant, SCRIM to scrim,
    SURFACE_BRIGHT to surfaceBright, SURFACE_DIM to surfaceDim, SURFACE_CONTAINER to surfaceContainer,
    SURFACE_CONTAINER_HIGH to surfaceContainerHigh, SURFACE_CONTAINER_HIGHEST to surfaceContainerHighest,
    SURFACE_CONTAINER_LOW to surfaceContainerLow, SURFACE_CONTAINER_LOWEST to surfaceContainerLowest,
).mapValues { it.value.toThemeRgb() }

private fun CustomThemeColors.toColorScheme(): ColorScheme {
    fun color(role: ThemeColorRole) = this[role].toColor()
    return lightColorScheme().copy(
        primary = color(PRIMARY), onPrimary = color(ON_PRIMARY), primaryContainer = color(PRIMARY_CONTAINER),
        onPrimaryContainer = color(ON_PRIMARY_CONTAINER), inversePrimary = color(INVERSE_PRIMARY),
        secondary = color(SECONDARY), onSecondary = color(ON_SECONDARY), secondaryContainer = color(SECONDARY_CONTAINER),
        onSecondaryContainer = color(ON_SECONDARY_CONTAINER),
        tertiary = color(TERTIARY), onTertiary = color(ON_TERTIARY), tertiaryContainer = color(TERTIARY_CONTAINER),
        onTertiaryContainer = color(ON_TERTIARY_CONTAINER),
        background = color(BACKGROUND), onBackground = color(ON_BACKGROUND), surface = color(SURFACE),
        onSurface = color(ON_SURFACE), surfaceVariant = color(SURFACE_VARIANT),
        onSurfaceVariant = color(ON_SURFACE_VARIANT), surfaceTint = color(SURFACE_TINT),
        inverseSurface = color(INVERSE_SURFACE), inverseOnSurface = color(INVERSE_ON_SURFACE),
        error = color(ERROR), onError = color(ON_ERROR), errorContainer = color(ERROR_CONTAINER),
        onErrorContainer = color(ON_ERROR_CONTAINER), outline = color(OUTLINE), outlineVariant = color(OUTLINE_VARIANT),
        scrim = color(SCRIM), surfaceBright = color(SURFACE_BRIGHT), surfaceDim = color(SURFACE_DIM),
        surfaceContainer = color(SURFACE_CONTAINER), surfaceContainerHigh = color(SURFACE_CONTAINER_HIGH),
        surfaceContainerHighest = color(SURFACE_CONTAINER_HIGHEST), surfaceContainerLow = color(SURFACE_CONTAINER_LOW),
        surfaceContainerLowest = color(SURFACE_CONTAINER_LOWEST),
    )
}
