package dev.minios.ocremote.ui.screens.settings

import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.CustomThemeColors
import dev.minios.ocremote.domain.model.ThemeColorRole
import dev.minios.ocremote.ui.theme.contrastAgainst
import dev.minios.ocremote.ui.theme.toColor

internal data class EditableThemeRole(val role: ThemeColorRole, val label: Int)

internal data class ThemeRoleGroup(val label: Int, val roles: List<EditableThemeRole>)

internal val commonThemeRoles = listOf(
    EditableThemeRole(ThemeColorRole.PRIMARY, R.string.settings_accent_color),
    EditableThemeRole(ThemeColorRole.SURFACE, R.string.settings_theme_builder_canvas),
    EditableThemeRole(ThemeColorRole.OUTGOING, R.string.settings_theme_builder_outgoing),
    EditableThemeRole(ThemeColorRole.ASSISTANT, R.string.settings_theme_builder_assistant),
)

private fun group(label: Int, vararg roles: Pair<ThemeColorRole, Int>) =
    ThemeRoleGroup(label, roles.map { (role, title) -> EditableThemeRole(role, title) })

internal val advancedThemeGroups = listOf(
    group(
        R.string.settings_theme_builder_group_surfaces,
        ThemeColorRole.ON_SURFACE to R.string.settings_theme_role_canvas_text,
        ThemeColorRole.BACKGROUND to R.string.settings_theme_role_background,
        ThemeColorRole.ON_BACKGROUND to R.string.settings_theme_role_background_text,
        ThemeColorRole.SURFACE_VARIANT to R.string.settings_theme_role_panel,
        ThemeColorRole.ON_SURFACE_VARIANT to R.string.settings_theme_role_panel_text,
        ThemeColorRole.SURFACE_TINT to R.string.settings_theme_role_tint,
        ThemeColorRole.SURFACE_BRIGHT to R.string.settings_theme_role_bright,
        ThemeColorRole.SURFACE_DIM to R.string.settings_theme_role_dim,
        ThemeColorRole.SURFACE_CONTAINER_LOWEST to R.string.settings_theme_role_lowest,
        ThemeColorRole.SURFACE_CONTAINER_LOW to R.string.settings_theme_role_low,
        ThemeColorRole.SURFACE_CONTAINER to R.string.settings_theme_role_middle,
        ThemeColorRole.SURFACE_CONTAINER_HIGH to R.string.settings_theme_role_high,
        ThemeColorRole.SURFACE_CONTAINER_HIGHEST to R.string.settings_theme_role_highest,
        ThemeColorRole.OUTLINE to R.string.settings_theme_role_outline,
        ThemeColorRole.OUTLINE_VARIANT to R.string.settings_theme_role_outline_variant,
        ThemeColorRole.SCRIM to R.string.settings_theme_role_scrim,
    ),
    group(
        R.string.settings_theme_builder_group_primary,
        ThemeColorRole.ON_PRIMARY to R.string.settings_theme_role_foreground,
        ThemeColorRole.PRIMARY_CONTAINER to R.string.settings_theme_role_container,
        ThemeColorRole.ON_PRIMARY_CONTAINER to R.string.settings_theme_role_container_text,
        ThemeColorRole.INVERSE_SURFACE to R.string.settings_theme_role_inverse_surface,
        ThemeColorRole.INVERSE_ON_SURFACE to R.string.settings_theme_role_inverse_text,
        ThemeColorRole.INVERSE_PRIMARY to R.string.settings_theme_role_inverse_accent,
    ),
    group(
        R.string.settings_theme_builder_group_secondary,
        ThemeColorRole.SECONDARY to R.string.settings_theme_role_main,
        ThemeColorRole.ON_SECONDARY to R.string.settings_theme_role_foreground,
        ThemeColorRole.SECONDARY_CONTAINER to R.string.settings_theme_role_container,
        ThemeColorRole.ON_SECONDARY_CONTAINER to R.string.settings_theme_role_container_text,
    ),
    group(
        R.string.settings_theme_builder_group_tertiary,
        ThemeColorRole.TERTIARY to R.string.settings_theme_role_main,
        ThemeColorRole.ON_TERTIARY to R.string.settings_theme_role_foreground,
        ThemeColorRole.TERTIARY_CONTAINER to R.string.settings_theme_role_container,
        ThemeColorRole.ON_TERTIARY_CONTAINER to R.string.settings_theme_role_container_text,
    ),
    group(
        R.string.settings_theme_builder_group_errors,
        ThemeColorRole.ERROR to R.string.settings_theme_role_main,
        ThemeColorRole.ON_ERROR to R.string.settings_theme_role_foreground,
        ThemeColorRole.ERROR_CONTAINER to R.string.settings_theme_role_container,
        ThemeColorRole.ON_ERROR_CONTAINER to R.string.settings_theme_role_container_text,
    ),
    group(
        R.string.settings_theme_builder_group_semantic,
        ThemeColorRole.BASE_PRIMARY to R.string.settings_theme_role_status_primary,
        ThemeColorRole.BASE_TERTIARY to R.string.settings_theme_role_status_tertiary,
    ),
    group(
        R.string.settings_theme_builder_group_outgoing,
        ThemeColorRole.OUTGOING_TEXT to R.string.settings_theme_role_message_text,
        ThemeColorRole.OUTGOING_LINK to R.string.settings_theme_role_message_link,
        ThemeColorRole.OUTGOING_MENTION to R.string.settings_theme_role_message_mention,
        ThemeColorRole.OUTGOING_LINK_STYLE to R.string.settings_theme_role_message_link_style,
        ThemeColorRole.OUTGOING_CODE to R.string.settings_theme_role_message_code,
        ThemeColorRole.OUTGOING_WARNING to R.string.settings_theme_role_message_warning,
        ThemeColorRole.OUTGOING_ERROR to R.string.settings_theme_role_message_error,
        ThemeColorRole.OUTGOING_MUTED to R.string.settings_theme_role_message_muted,
    ),
    group(
        R.string.settings_theme_builder_group_assistant,
        ThemeColorRole.ASSISTANT_TEXT to R.string.settings_theme_role_message_text,
        ThemeColorRole.ASSISTANT_LINK to R.string.settings_theme_role_message_link,
        ThemeColorRole.ASSISTANT_MENTION to R.string.settings_theme_role_message_mention,
        ThemeColorRole.ASSISTANT_LINK_STYLE to R.string.settings_theme_role_message_link_style,
        ThemeColorRole.ASSISTANT_CODE to R.string.settings_theme_role_message_code,
        ThemeColorRole.ASSISTANT_WARNING to R.string.settings_theme_role_message_warning,
        ThemeColorRole.ASSISTANT_ERROR to R.string.settings_theme_role_message_error,
        ThemeColorRole.ASSISTANT_MUTED to R.string.settings_theme_role_message_muted,
    ),
)

private val contrastPairs = listOf(
    ThemeColorRole.PRIMARY to ThemeColorRole.ON_PRIMARY,
    ThemeColorRole.PRIMARY_CONTAINER to ThemeColorRole.ON_PRIMARY_CONTAINER,
    ThemeColorRole.SECONDARY to ThemeColorRole.ON_SECONDARY,
    ThemeColorRole.SECONDARY_CONTAINER to ThemeColorRole.ON_SECONDARY_CONTAINER,
    ThemeColorRole.TERTIARY to ThemeColorRole.ON_TERTIARY,
    ThemeColorRole.TERTIARY_CONTAINER to ThemeColorRole.ON_TERTIARY_CONTAINER,
    ThemeColorRole.ERROR to ThemeColorRole.ON_ERROR,
    ThemeColorRole.ERROR_CONTAINER to ThemeColorRole.ON_ERROR_CONTAINER,
    ThemeColorRole.SURFACE to ThemeColorRole.ON_SURFACE,
    ThemeColorRole.BACKGROUND to ThemeColorRole.ON_BACKGROUND,
    ThemeColorRole.SURFACE_VARIANT to ThemeColorRole.ON_SURFACE_VARIANT,
    ThemeColorRole.INVERSE_SURFACE to ThemeColorRole.INVERSE_ON_SURFACE,
    ThemeColorRole.INVERSE_SURFACE to ThemeColorRole.INVERSE_PRIMARY,
    ThemeColorRole.OUTGOING to ThemeColorRole.OUTGOING_TEXT,
    ThemeColorRole.OUTGOING to ThemeColorRole.OUTGOING_LINK,
    ThemeColorRole.OUTGOING to ThemeColorRole.OUTGOING_CODE,
    ThemeColorRole.ASSISTANT to ThemeColorRole.ASSISTANT_TEXT,
    ThemeColorRole.ASSISTANT to ThemeColorRole.ASSISTANT_LINK,
    ThemeColorRole.ASSISTANT to ThemeColorRole.ASSISTANT_CODE,
)

internal fun CustomThemeColors.hasLowContrast(role: ThemeColorRole? = null): Boolean =
    contrastPairs.any { (background, foreground) ->
        (role == null || role == background || role == foreground) &&
            this[foreground].toColor().contrastAgainst(this[background].toColor()) < 4.5f
    }
