package dev.minios.ocremote.ui.screens.settings

import android.content.ActivityNotFoundException
import android.content.Intent
import android.util.Log
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalAbsoluteTonalElevation
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.Check
import com.composables.icons.lucide.ChevronDown
import com.composables.icons.lucide.ChevronUp
import com.composables.icons.lucide.Copy
import com.composables.icons.lucide.EllipsisVertical
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.RotateCcw
import com.composables.icons.lucide.Share2
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.AppPalette
import dev.minios.ocremote.domain.model.CustomTheme
import dev.minios.ocremote.domain.model.CustomThemeColors
import dev.minios.ocremote.domain.model.InterfaceColors
import dev.minios.ocremote.domain.model.ThemeColorRole
import dev.minios.ocremote.domain.model.ThemeRgb
import dev.minios.ocremote.ui.components.AppDropdownMenu
import dev.minios.ocremote.ui.components.AppDropdownMenuItem
import dev.minios.ocremote.ui.components.AppPrimaryButton
import dev.minios.ocremote.ui.components.AppSecondaryButton
import dev.minios.ocremote.ui.components.AppSettingsDialog
import dev.minios.ocremote.ui.components.AppSettingsDialogLayout
import dev.minios.ocremote.ui.components.forwardIcon
import dev.minios.ocremote.ui.components.rememberVisibleWindowSize
import dev.minios.ocremote.ui.screens.chat.conversationBubbleShape
import dev.minios.ocremote.ui.theme.CustomBubbleColors
import dev.minios.ocremote.ui.theme.CustomPaletteColors
import dev.minios.ocremote.ui.theme.ThemeTemplate
import dev.minios.ocremote.ui.theme.interfaceThemeTemplate
import dev.minios.ocremote.ui.theme.resolveExplicitPalette
import dev.minios.ocremote.ui.theme.wallpaperColorScheme
import dev.minios.ocremote.ui.theme.wallpaperThemeTemplate
import kotlinx.coroutines.delay

private const val TAG = "CustomThemeBuilder"

private enum class BuilderMode(val label: Int) {
    LIGHT(R.string.settings_theme_light),
    DARK(R.string.settings_theme_dark),
    AMOLED(R.string.settings_theme_builder_amoled_mode);

    fun colors(theme: CustomTheme) = theme.colors(this != LIGHT, this == AMOLED)

    fun replace(theme: CustomTheme, colors: CustomThemeColors) = when (this) {
        LIGHT -> theme.copy(light = colors)
        DARK -> theme.copy(dark = colors)
        AMOLED -> theme.copy(amoled = colors)
    }
}

private val fixedAmoledRoles = setOf(
    ThemeColorRole.SURFACE, ThemeColorRole.BACKGROUND, ThemeColorRole.OUTGOING, ThemeColorRole.ASSISTANT,
)

private enum class DraftConfirmation(val message: Int, val action: Int) {
    DISCARD(R.string.settings_theme_editor_discard_confirm, R.string.details_ux_discard),
    REPLACE(R.string.settings_theme_editor_replace_confirm, R.string.settings_theme_builder_start_from),
    RESET(R.string.settings_theme_editor_reset_confirm, R.string.settings_theme_builder_reset),
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CustomThemeBuilderDialog(
    savedTheme: CustomTheme?,
    activeChoice: InterfaceColors,
    initiallyDark: Boolean,
    wallpaperActive: Boolean,
    amoledEnabled: Boolean,
    saveState: CustomThemeSaveState,
    onSave: (CustomTheme) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val wallpaper = remember(context, configuration) {
        val light = wallpaperColorScheme(context, false)
        val dark = wallpaperColorScheme(context, true)
        if (light == null || dark == null) null else wallpaperThemeTemplate(light, dark)
    }
    val initialValue = rememberSaveable {
        val template = when {
            savedTheme != null -> interfaceThemeTemplate(InterfaceColors(AppPalette.CUSTOM, customTheme = savedTheme))
            wallpaperActive && wallpaper != null -> wallpaper
            else -> interfaceThemeTemplate(activeChoice)
        }
        template.completeTheme().toStoredValue()
    }
    var draftValue by rememberSaveable { mutableStateOf(initialValue) }
    val original = remember(initialValue) { checkNotNull(CustomTheme.fromStoredValue(initialValue)) }
    val draft = remember(draftValue) { checkNotNull(CustomTheme.fromStoredValue(draftValue)) }
    var mode by rememberSaveable {
        mutableStateOf(when {
            !initiallyDark -> BuilderMode.LIGHT
            amoledEnabled -> BuilderMode.AMOLED
            else -> BuilderMode.DARK
        })
    }
    var chooser by rememberSaveable { mutableStateOf(false) }
    var editing by rememberSaveable { mutableStateOf<ThemeColorRole?>(null) }
    var showAdvanced by rememberSaveable { mutableStateOf(false) }
    var expandedGroup by rememberSaveable { mutableStateOf<Int?>(null) }
    var showPreview by rememberSaveable { mutableStateOf(false) }
    var confirmation by rememberSaveable { mutableStateOf<DraftConfirmation?>(null) }
    var pendingReplacement by rememberSaveable { mutableStateOf<String?>(null) }
    var menuOpen by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<Int?>(null) }
    var feedbackCount by remember { mutableIntStateOf(0) }
    val builderScroll = rememberScrollState()
    val modeColors = mode.colors(draft)
    val saving = saveState == CustomThemeSaveState.Saving
    val dirty = draftValue != initialValue
    val amoled = mode == BuilderMode.AMOLED
    val clipboard = LocalClipboardManager.current
    val accessibility = LocalAccessibilityManager.current
    val paletteShareLabel = stringResource(R.string.settings_theme_editor_share)
    val visibleSize = rememberVisibleWindowSize()
    // Keep room for the scrollable roles when font scaling makes the chrome wrap.
    val pinModes = visibleSize.height >= 480.dp && LocalDensity.current.fontScale < 1.5f

    LaunchedEffect(feedbackCount, feedback) {
        if (feedback == null) return@LaunchedEffect
        delay(accessibility?.calculateRecommendedTimeoutMillis(2_000L, containsText = true) ?: 2_000L)
        feedback = null
    }

    fun reportFeedback(message: Int) {
        feedback = message
        feedbackCount++
    }

    fun requestDismiss() {
        if (saving) return
        if (dirty) confirmation = DraftConfirmation.DISCARD else onDismiss()
    }

    fun replaceDraft(value: String) {
        draftValue = value
        feedback = null
    }

    fun stageTemplateReplacement(theme: CustomTheme) {
        chooser = false
        val value = theme.toStoredValue()
        if (value == draftValue) return
        val replacesEdits = BuilderMode.entries.any { variant ->
            val edited = variant.colors(draft)
            edited != variant.colors(original) && edited != variant.colors(theme)
        }
        if (replacesEdits) {
            pendingReplacement = value
            confirmation = DraftConfirmation.REPLACE
        } else {
            replaceDraft(value)
        }
    }

    if (chooser) {
        ThemeTemplatePicker(savedTheme, wallpaper, mode, onDismiss = { chooser = false }) { seed ->
            stageTemplateReplacement(seed.completeTheme())
        }
        return
    }

    if (showPreview) {
        ThemeEditorPreview(mode, mode.colors(original), modeColors, onDismiss = { showPreview = false })
        return
    }

    val role = editing
    if (role != null) {
        val group = advancedThemeGroups.firstOrNull { it.roles.any { item -> item.role == role } }
        val item = commonThemeRoles.firstOrNull { it.role == role } ?: group!!.roles.first { it.role == role }
        val label = stringResource(item.label)
        val title = if (group == null) label else {
            stringResource(R.string.settings_theme_role_qualified, stringResource(group.label), label)
        }
        key(role) {
            ThemeColorPicker(
                title = title,
                original = modeColors.roles[role] ?: modeColors[inheritedRole(role)],
                onChoose = {
                    if (modeColors.roles[role] != it) {
                        replaceDraft(mode.replace(draft, modeColors.withColor(role, it)).toStoredValue())
                    }
                    editing = null
                },
                onDismiss = { editing = null },
            ) { selected ->
                val previewColors = remember(selected, modeColors) { modeColors.withColor(role, selected) }
                CustomThemePreview(remember(previewColors) { previewColors.resolveExplicitPalette() }, amoled)
                if (previewColors.hasLowContrast(role)) {
                    Text(stringResource(R.string.settings_theme_builder_role_contrast), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        return
    }

    AppSettingsDialogLayout(
        title = stringResource(R.string.settings_theme_builder),
        onDismissRequest = ::requestDismiss,
        actions = {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = { showPreview = true }, enabled = !saving, modifier = Modifier.weight(1f, fill = false)) {
                    Text(stringResource(R.string.settings_theme_builder_preview))
                }
                Box {
                    IconButton(onClick = { menuOpen = true }, enabled = !saving) {
                        Icon(Lucide.EllipsisVertical, stringResource(R.string.more_options))
                    }
                    AppDropdownMenu(menuOpen, onDismissRequest = { menuOpen = false }) {
                        AppDropdownMenuItem(
                            text = { Text(stringResource(R.string.settings_theme_builder_copy)) },
                            leadingIcon = { Icon(Lucide.Copy, null) },
                            onClick = {
                                clipboard.setText(AnnotatedString(draft.paletteSpec()))
                                reportFeedback(R.string.settings_theme_builder_copied)
                            },
                        )
                        AppDropdownMenuItem(
                            text = { Text(paletteShareLabel) },
                            leadingIcon = { Icon(Lucide.Share2, null) },
                            onClick = {
                                val send = Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(Intent.EXTRA_TEXT, draft.paletteSpec())
                                }
                                try {
                                    context.startActivity(Intent.createChooser(send, paletteShareLabel))
                                } catch (e: ActivityNotFoundException) {
                                    Log.e(TAG, "Could not open palette share sheet", e)
                                    reportFeedback(R.string.settings_theme_editor_share_failed)
                                }
                            },
                        )
                        AppDropdownMenuItem(
                            text = { Text(stringResource(R.string.settings_theme_builder_reset)) },
                            leadingIcon = { Icon(Lucide.RotateCcw, null) },
                            enabled = dirty,
                            onClick = { confirmation = DraftConfirmation.RESET },
                        )
                    }
                }
            }
            feedback?.let {
                Text(
                    stringResource(it),
                    modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (saveState == CustomThemeSaveState.Failed) {
                Text(
                    stringResource(R.string.settings_theme_builder_save_failed),
                    modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
                    color = MaterialTheme.colorScheme.error,
                )
            }
            AppSecondaryButton(onClick = ::requestDismiss, enabled = !saving) { Text(stringResource(R.string.cancel)) }
            AppPrimaryButton(onClick = { onSave(draft) }, enabled = !saving) {
                Text(stringResource(R.string.settings_theme_builder_apply))
            }
        },
    ) {
        if (pinModes) {
            BuilderModeChips(mode, !saving, { mode = it }, Modifier.padding(horizontal = 24.dp))
        }
        Column(
            Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(builderScroll)
                .padding(horizontal = 24.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (!pinModes) BuilderModeChips(mode, !saving, { mode = it })
            BuilderActionRow(stringResource(R.string.settings_theme_builder_start_from), enabled = !saving) { chooser = true }
            if (wallpaperActive) {
                Text(stringResource(R.string.settings_theme_builder_wallpaper_notice), style = MaterialTheme.typography.bodySmall)
            }
            if (amoled) Text(stringResource(R.string.settings_theme_builder_amoled), style = MaterialTheme.typography.bodySmall)
            if (modeColors.hasLowContrast()) {
                Text(stringResource(R.string.settings_theme_builder_low_contrast), style = MaterialTheme.typography.bodySmall)
            }
            commonThemeRoles.forEach { item ->
                ThemeRoleSwatch(item, modeColors, !saving && (!amoled || item.role !in fixedAmoledRoles)) {
                    editing = item.role
                }
            }
            BuilderActionRow(
                stringResource(R.string.settings_theme_builder_advanced), enabled = !saving, expanded = showAdvanced,
            ) { showAdvanced = !showAdvanced }
            if (showAdvanced) {
                advancedThemeGroups.forEach { group ->
                    val expanded = expandedGroup == group.label
                    BuilderActionRow(stringResource(group.label), enabled = !saving, expanded = expanded) {
                        expandedGroup = if (expanded) null else group.label
                    }
                    if (expanded) {
                        Column(Modifier.padding(start = 12.dp)) {
                            group.roles.forEach { item ->
                                ThemeRoleSwatch(item, modeColors, !saving && (!amoled || item.role !in fixedAmoledRoles)) {
                                    editing = item.role
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    confirmation?.let { request ->
        ThemeEditorConfirmation(
            message = request.message,
            action = request.action,
            onDismiss = { confirmation = null; pendingReplacement = null },
        ) {
            val replacement = pendingReplacement
            confirmation = null
            pendingReplacement = null
            when (request) {
                DraftConfirmation.DISCARD -> onDismiss()
                DraftConfirmation.REPLACE -> replacement?.let(::replaceDraft)
                DraftConfirmation.RESET -> replaceDraft(initialValue)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BuilderModeChips(
    mode: BuilderMode,
    enabled: Boolean,
    onSelect: (BuilderMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    FlowRow(modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        BuilderMode.entries.forEach { option ->
            EditorChoiceChip(
                label = stringResource(option.label),
                selected = mode == option,
                onClick = { onSelect(option) },
                enabled = enabled,
            )
        }
    }
}

@Composable
private fun EditorChoiceChip(label: String, selected: Boolean, onClick: () -> Unit, enabled: Boolean = true) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        enabled = enabled,
        label = { Text(label) },
        leadingIcon = if (selected) {
            { Icon(Lucide.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
        } else null,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ThemeEditorPreview(
    mode: BuilderMode,
    original: CustomThemeColors,
    draft: CustomThemeColors,
    onDismiss: () -> Unit,
) {
    var showOriginal by rememberSaveable { mutableStateOf(false) }
    val palette = if (showOriginal) original else draft
    AppSettingsDialog(
        title = stringResource(R.string.settings_theme_builder_preview),
        onDismissRequest = onDismiss,
        actions = { AppSecondaryButton(onClick = onDismiss) { Text(stringResource(R.string.close)) } },
    ) {
        Text(stringResource(mode.label), style = MaterialTheme.typography.labelLarge)
        FlowRow(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            EditorChoiceChip(
                label = stringResource(R.string.session_tabs_draft),
                selected = !showOriginal,
                onClick = { showOriginal = false },
            )
            EditorChoiceChip(
                label = stringResource(R.string.settings_theme_editor_preview_original),
                selected = showOriginal,
                onClick = { showOriginal = true },
            )
        }
        CustomThemePreview(remember(palette) { palette.resolveExplicitPalette() }, mode == BuilderMode.AMOLED, showHeading = false)
        if (palette.hasLowContrast()) {
            Text(stringResource(R.string.settings_theme_builder_low_contrast), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
internal fun ThemeEditorConfirmation(message: Int, action: Int, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AppSettingsDialog(
        title = stringResource(action),
        onDismissRequest = onDismiss,
        actions = {
            AppSecondaryButton(onClick = onDismiss) { Text(stringResource(R.string.schedule_keep_draft)) }
            AppPrimaryButton(
                onClick = onConfirm,
                modifier = Modifier.testTag("theme_editor_confirm"),
                destructive = true,
            ) { Text(stringResource(action)) }
        },
    ) {
        Text(stringResource(message), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun ThemeRoleSwatch(item: EditableThemeRole, palette: CustomThemeColors, enabled: Boolean, onClick: () -> Unit) {
    val color = palette.roles[item.role]
    val value = color?.toHex() ?: stringResource(R.string.settings_theme_role_inherited)
    BuilderActionRow(
        title = stringResource(item.label),
        enabled = enabled,
        color = color ?: palette[inheritedRole(item.role)],
        state = value,
        onClick = onClick,
    )
}

private fun inheritedRole(role: ThemeColorRole): ThemeColorRole = when (role) {
    ThemeColorRole.OUTGOING_MUTED -> ThemeColorRole.OUTGOING_TEXT
    ThemeColorRole.ASSISTANT_MUTED -> ThemeColorRole.ASSISTANT_TEXT
    else -> role
}

@Composable
private fun BuilderActionRow(
    title: String,
    enabled: Boolean,
    expanded: Boolean? = null,
    color: ThemeRgb? = null,
    state: String? = null,
    onClick: () -> Unit,
) {
    val expandedStatus = expanded?.let {
        stringResource(if (it) R.string.settings_theme_builder_fine_expanded else R.string.settings_theme_builder_fine_collapsed)
    }
    Row(
        modifier = Modifier.fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics {
                (state ?: expandedStatus)?.let { stateDescription = it }
            }
            .heightIn(min = 48.dp).padding(horizontal = 4.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (color != null) ThemeColorSample(color, Modifier.size(26.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            if (state != null) {
                Text(
                    state,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.clearAndSetSemantics {},
                )
            }
        }
        if (enabled) Icon(
            imageVector = when (expanded) {
                true -> Lucide.ChevronUp
                false -> Lucide.ChevronDown
                null -> forwardIcon()
            },
            contentDescription = null,
            modifier = Modifier.size(18.dp),
        )
    }
}

private data class TemplateOption(val label: Int, val template: ThemeTemplate) {
    // The Settings picker keys its rows by toString(); don't use the full color snapshot as a list key.
    override fun toString(): String = label.toString()
}

@Composable
private fun ThemeTemplatePicker(
    savedTheme: CustomTheme?,
    wallpaper: ThemeTemplate?,
    mode: BuilderMode,
    onDismiss: () -> Unit,
    onSelect: (ThemeTemplate) -> Unit,
) {
    val options = remember(savedTheme, wallpaper) {
        interfaceColorChoices(savedTheme).map { TemplateOption(it.labelResource(), interfaceThemeTemplate(it)) } +
            listOfNotNull(wallpaper?.let { TemplateOption(R.string.settings_dynamic_color, it) })
    }
    SettingsPickerDialog<TemplateOption?>(
        title = stringResource(R.string.settings_theme_builder_start_from),
        options = options.map { it to stringResource(it.label) },
        selectedKey = null,
        onSelect = { it?.let { onSelect(it.template) } },
        onDismiss = onDismiss,
        leadingContent = {
            it?.let {
                val colors = it.template.colors(mode != BuilderMode.LIGHT, mode == BuilderMode.AMOLED)
                ThemeColorSample(colors.accent, Modifier.size(20.dp))
            }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CustomThemePreview(colors: CustomPaletteColors, amoled: Boolean, showHeading: Boolean = true) {
    CompositionLocalProvider(LocalAbsoluteTonalElevation provides 0.dp) {
        Surface(
            modifier = Modifier.fillMaxWidth().testTag("theme_builder_chat_preview"),
            color = colors.scheme.surface,
            contentColor = colors.scheme.onSurface,
            border = BorderStroke(1.dp, colors.scheme.outline),
            shape = RoundedCornerShape(14.dp),
        ) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (showHeading) Text(
                        stringResource(R.string.settings_theme_builder_preview),
                        style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.padding(vertical = 3.dp).semantics { heading() },
                    )
                    Surface(color = colors.scheme.primary, contentColor = colors.scheme.onPrimary, shape = CircleShape) {
                        Text(
                            stringResource(R.string.settings_accent_color),
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
                ThemePreviewMessage(colors.outgoing, true,
                    if (amoled) colors.scheme.primary.copy(alpha = 0.55f) else null, Modifier.align(Alignment.End))
                ThemePreviewMessage(colors.assistant, false,
                    if (amoled) colors.scheme.outlineVariant.copy(alpha = 0.75f) else null, Modifier.align(Alignment.Start))
            }
        }
    }
}

@Composable
private fun ThemePreviewMessage(colors: CustomBubbleColors, user: Boolean, border: Color?, modifier: Modifier) {
    Surface(
        modifier = modifier,
        shape = conversationBubbleShape(user),
        color = colors.background,
        contentColor = colors.foreground,
        border = border?.let { BorderStroke(1.dp, it) },
    ) {
        Text(
            stringResource(if (user) R.string.settings_theme_builder_outgoing else R.string.settings_theme_builder_assistant),
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}
