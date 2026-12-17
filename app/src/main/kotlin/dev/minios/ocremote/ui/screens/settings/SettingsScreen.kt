package dev.minios.ocremote.ui.screens.settings
import dev.minios.ocremote.ui.components.readableContentWidth
import dev.minios.ocremote.ui.components.AppDropdownMenu
import dev.minios.ocremote.ui.components.AppDropdownMenuItem as DropdownMenuItem

import com.composables.icons.lucide.*
import dev.minios.ocremote.ui.components.backIcon

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.BorderStroke
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import dev.minios.ocremote.R
import dev.minios.ocremote.OpenCodeApp
import dev.minios.ocremote.data.repository.BackgroundDelivery
import dev.minios.ocremote.data.repository.LocalServerManager
import dev.minios.ocremote.domain.model.AppAccentColor
import dev.minios.ocremote.domain.model.AppPalette
import dev.minios.ocremote.domain.model.CustomTheme
import dev.minios.ocremote.domain.model.InterfaceColors
import dev.minios.ocremote.domain.model.SessionCategory
import dev.minios.ocremote.ui.components.AppPrimaryButton
import dev.minios.ocremote.ui.components.AppSettingsDialog
import dev.minios.ocremote.ui.components.AppSettingsDialogLayout
import dev.minios.ocremote.ui.components.AppSettingsPickerDialog
import dev.minios.ocremote.ui.components.WebOpeningPreferenceDialog
import dev.minios.ocremote.ui.components.label
import dev.minios.ocremote.ui.components.AppHaptics
import dev.minios.ocremote.ui.components.AppHapticConfig
import dev.minios.ocremote.ui.components.AppDialogActions
import dev.minios.ocremote.ui.components.AppSecondaryButton
import dev.minios.ocremote.ui.components.isAmoledTheme
import dev.minios.ocremote.ui.components.appPopupBorder
import dev.minios.ocremote.ui.components.appPopupContainerColor
import dev.minios.ocremote.ui.components.SessionCategoryColorKeys
import dev.minios.ocremote.ui.components.SessionCategoryIconKeys
import dev.minios.ocremote.ui.components.sessionCategoryColor
import dev.minios.ocremote.ui.components.sessionCategoryIcon
import dev.minios.ocremote.data.repository.SyncStatus
import dev.minios.ocremote.ui.theme.accentSwatchColor
import dev.minios.ocremote.ui.theme.appThemeUsesDarkColors
import dev.minios.ocremote.ui.theme.paletteSwatchColor
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Settings Screen - global app preferences.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    onNavigateBack: () -> Unit,
    showTopBar: Boolean = true,
    onNavigateToDiagnostics: () -> Unit = {},
    onNavigateToSync: () -> Unit = {},
    viewModel: SettingsViewModel = hiltViewModel(),
    onNavigateToVoice: () -> Unit = {},
) {
    val currentLanguage by viewModel.appLanguage.collectAsState()
    val webOpeningPreference by viewModel.webOpeningPreference.collectAsState()
    val additionalApiFeatures by viewModel.additionalApiFeatures.collectAsState()
    val currentTheme by viewModel.appTheme.collectAsState()
    val dynamicColor by viewModel.dynamicColor.collectAsState()
    val interfaceColors by viewModel.interfaceColors.collectAsState()
    val savedCustomTheme by viewModel.savedCustomTheme.collectAsState()
    val customThemeSaveState by viewModel.customThemeSaveState.collectAsState()
    val usesWallpaper = dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    val chatFontSize by viewModel.chatFontSize.collectAsState()
    val notificationsEnabled by viewModel.notificationsEnabled.collectAsState()

    val initialMessageCount by viewModel.initialMessageCount.collectAsState()
    val messageHistoryResponseLimitMb by viewModel.messageHistoryResponseLimitMb.collectAsState()
    val recentDirectoryCount by viewModel.recentDirectoryCount.collectAsState()
    val codeWordWrap by viewModel.codeWordWrap.collectAsState()
    val confirmBeforeSend by viewModel.confirmBeforeSend.collectAsState()
    val dictationToggleMode by viewModel.dictationToggleMode.collectAsState()
    val amoledDark by viewModel.amoledDark.collectAsState()
    val compactMessages by viewModel.compactMessages.collectAsState()
    val collapseTools by viewModel.collapseTools.collectAsState()
    val hideToolDetails by viewModel.hideToolDetails.collectAsState()
    val expandReasoning by viewModel.expandReasoning.collectAsState()
    val showTurnDividers by viewModel.showTurnDividers.collectAsState()
    val hapticFeedback by viewModel.hapticFeedback.collectAsState()
    val hapticDurationMillis by viewModel.hapticDurationMillis.collectAsState()
    val hapticAmplitude by viewModel.hapticAmplitude.collectAsState()
    val reconnectMode by viewModel.reconnectMode.collectAsState()
    val backgroundWakeLock by viewModel.backgroundWakeLock.collectAsState()
    val keepScreenOn by viewModel.keepScreenOn.collectAsState()
    val readingAutoHide by viewModel.readingAutoHide.collectAsState()
    val sessionFeatures by viewModel.sessionFeatures.collectAsState()
    val readingHideStatus by viewModel.readingHideStatus.collectAsState()
    val readingHideNavigation by viewModel.readingHideNavigation.collectAsState()
    val silentNotifications by viewModel.silentNotifications.collectAsState()
    val compressImageAttachments by viewModel.compressImageAttachments.collectAsState()
    val imageAttachmentMaxLongSide by viewModel.imageAttachmentMaxLongSide.collectAsState()
    val imageAttachmentWebpQuality by viewModel.imageAttachmentWebpQuality.collectAsState()
    val showLocalRuntime by viewModel.showLocalRuntime.collectAsState()
    val terminalFontSize by viewModel.terminalFontSize.collectAsState()
    val showTerminalPanelHint by viewModel.showTerminalPanelHint.collectAsState()
    val syncState by viewModel.syncState.collectAsState()
    val hasSyncConflict = syncState.status == SyncStatus.CONFLICT

    var showLanguageDialog by remember { mutableStateOf(false) }
    var showWebOpeningDialog by remember { mutableStateOf(false) }
    var savingWebOpening by remember { mutableStateOf(false) }
    var webOpeningSaveFailed by remember { mutableStateOf(false) }
    var showThemeDialog by remember { mutableStateOf(false) }
    var showInterfaceColorsDialog by remember(usesWallpaper) { mutableStateOf(false) }
    var interfaceColorsSaveFailed by remember { mutableStateOf(false) }
    var showCustomThemeBuilder by rememberSaveable { mutableStateOf(false) }
    var showFontSizeDialog by remember { mutableStateOf(false) }
    var showMessageCountDialog by remember { mutableStateOf(false) }
    var showMessageHistoryResponseLimitDialog by remember { mutableStateOf(false) }
    var showRecentDirectoryCountDialog by remember { mutableStateOf(false) }
    var showReconnectModeDialog by remember { mutableStateOf(false) }
    var showHapticPatternDialog by remember { mutableStateOf(false) }
    var showTerminalFontSizeDialog by remember { mutableStateOf(false) }
    var showImageMaxSideDialog by remember { mutableStateOf(false) }
    var showImageQualityDialog by remember { mutableStateOf(false) }

    LaunchedEffect(showCustomThemeBuilder, customThemeSaveState) {
        if (showCustomThemeBuilder && customThemeSaveState == CustomThemeSaveState.Saved) {
            showCustomThemeBuilder = false
            viewModel.clearCustomThemeSaveState()
        }
    }

    val isAmoled = isAmoledTheme()
    val settingsView = LocalView.current
    val switchColors = if (isAmoled) {
        SwitchDefaults.colors(
            checkedThumbColor = MaterialTheme.colorScheme.primary,
            checkedTrackColor = Color.Black,
            checkedBorderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.8f),
            uncheckedThumbColor = MaterialTheme.colorScheme.outline,
            uncheckedTrackColor = Color.Black,
            uncheckedBorderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.8f)
        )
    } else {
        SwitchDefaults.colors()
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            if (showTopBar) TopAppBar(
                title = { Text(stringResource(R.string.settings_title)) },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(
                            backIcon(),
                            contentDescription = stringResource(R.string.back)
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.surface)
                .padding(padding)
                .readableContentWidth()
                .verticalScroll(rememberScrollState())
        ) {
            // ======== General ========
            SectionHeader(stringResource(R.string.settings_section_general))

            ListItem(
                headlineContent = { Text(stringResource(R.string.voice_title)) },
                supportingContent = { Text(stringResource(R.string.voice_description)) },
                leadingContent = { Icon(Lucide.Mic, contentDescription = null) },
                modifier = Modifier.clickable(onClick = onNavigateToVoice),
            )

            // Language
            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_language)) },
                supportingContent = { Text(getLanguageDisplayName(currentLanguage)) },
                leadingContent = {
                    Icon(Lucide.Languages, contentDescription = null)
                },
                modifier = Modifier.clickable { showLanguageDialog = true }
            )

            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_web_opening)) },
                supportingContent = { Text(stringResource(webOpeningPreference.label())) },
                leadingContent = { Icon(Lucide.Globe, contentDescription = null) },
                modifier = Modifier.clickable { webOpeningSaveFailed = false; showWebOpeningDialog = true },
            )

            ListItem(
                headlineContent = { Text(stringResource(R.string.sync_title)) },
                supportingContent = {
                    Text(
                        stringResource(
                            if (hasSyncConflict) R.string.sync_conflict_settings_warning
                            else R.string.sync_settings_desc_v2,
                        ),
                        color = if (hasSyncConflict) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                leadingContent = {
                    Icon(
                        if (hasSyncConflict) Lucide.TriangleAlert else Lucide.CloudCog,
                        contentDescription = null,
                        tint = if (hasSyncConflict) MaterialTheme.colorScheme.error
                        else LocalContentColor.current,
                    )
                },
                modifier = Modifier.clickable { onNavigateToSync() },
            )

            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_recent_directories)) },
                supportingContent = {
                    Text(stringResource(R.string.settings_recent_directories_desc, recentDirectoryCount))
                },
                leadingContent = { Icon(Lucide.Folder, contentDescription = null) },
                modifier = Modifier.clickable { showRecentDirectoryCountDialog = true },
            )

            val openFileTransfers = dev.minios.ocremote.ui.components.LocalOpenFileTransfers.current
            ListItem(
                headlineContent = { Text(stringResource(R.string.global_transfers_channel)) },
                supportingContent = { Text(stringResource(R.string.global_transfers_settings_desc)) },
                leadingContent = { Icon(Lucide.FolderDown, contentDescription = null) },
                modifier = Modifier.clickable(onClick = openFileTransfers),
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f))

            // ======== Power consumption ========
            SectionHeader(stringResource(R.string.settings_section_power))

            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_reconnect_mode)) },
                supportingContent = { Text(getReconnectModeDisplayName(reconnectMode)) },
                leadingContent = { Icon(Lucide.RefreshCw, contentDescription = null) },
                modifier = Modifier.clickable { showReconnectModeDialog = true },
            )

            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_background_wake_lock)) },
                supportingContent = { Text(stringResource(R.string.settings_background_wake_lock_desc)) },
                leadingContent = {
                    Icon(Lucide.BatteryCharging, contentDescription = null)
                },
                trailingContent = {
                    Switch(
                        checked = backgroundWakeLock,
                        onCheckedChange = { viewModel.setBackgroundWakeLock(it) },
                        colors = switchColors,
                    )
                },
                modifier = Modifier.clickable {
                    viewModel.setBackgroundWakeLock(!backgroundWakeLock)
                },
            )

            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_keep_screen_on)) },
                supportingContent = { Text(stringResource(R.string.settings_keep_screen_on_desc)) },
                leadingContent = { Icon(Lucide.Smartphone, contentDescription = null) },
                trailingContent = {
                    Switch(
                        checked = keepScreenOn,
                        onCheckedChange = viewModel::setKeepScreenOn,
                        colors = switchColors,
                    )
                },
                modifier = Modifier.clickable { viewModel.setKeepScreenOn(!keepScreenOn) },
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f))

            // ======== Notifications ========
            SectionHeader(stringResource(R.string.settings_section_notifications))

            val delivery by viewModel.backgroundDelivery.collectAsState()
            BackgroundDeliverySetting(delivery, viewModel::setBackgroundDelivery)

            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_notifications)) },
                supportingContent = { Text(stringResource(R.string.settings_notifications_desc)) },
                leadingContent = {
                    Icon(Lucide.Bell, contentDescription = null)
                },
                trailingContent = {
                    Switch(
                        checked = notificationsEnabled,
                        onCheckedChange = { viewModel.setNotificationsEnabled(it) },
                        colors = switchColors
                    )
                },
                modifier = Modifier.clickable { viewModel.setNotificationsEnabled(!notificationsEnabled) }
            )

            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_silent_notifications)) },
                supportingContent = { Text(stringResource(R.string.settings_silent_notifications_desc)) },
                leadingContent = {
                    Icon(Lucide.VolumeX, contentDescription = null)
                },
                trailingContent = {
                    Switch(
                        checked = silentNotifications,
                        onCheckedChange = { viewModel.setSilentNotifications(it) },
                        enabled = notificationsEnabled,
                        colors = switchColors
                    )
                },
                modifier = Modifier.clickable(enabled = notificationsEnabled) {
                    viewModel.setSilentNotifications(!silentNotifications)
                }
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f))

            // ======== Appearance ========
            SectionHeader(stringResource(R.string.settings_section_appearance))

            // Theme
            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_theme)) },
                supportingContent = { Text(getThemeDisplayName(currentTheme)) },
                leadingContent = {
                    Icon(
                        imageVector = when (currentTheme) {
                            "light" -> Lucide.Sun
                            "dark" -> Lucide.Moon
                            else -> Lucide.SunMoon
                        },
                        contentDescription = null,
                    )
                },
                modifier = Modifier.clickable { showThemeDialog = true }
            )

            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_color_palette)) },
                supportingContent = {
                    Column {
                        Text(
                            stringResource(
                                if (usesWallpaper) R.string.settings_dynamic_color_desc else interfaceColors.labelResource(),
                            ),
                        )
                        if (interfaceColorsSaveFailed) {
                            Text(
                                stringResource(R.string.error_unknown),
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                },
                leadingContent = { Icon(Lucide.Palette, contentDescription = null) },
                trailingContent = { ColorSwatch(MaterialTheme.colorScheme.primary) },
                modifier = Modifier.alpha(if (usesWallpaper) 0.55f else 1f)
                    .clickable(enabled = !usesWallpaper, role = Role.Button) {
                        interfaceColorsSaveFailed = false
                        showInterfaceColorsDialog = true
                    },
            )

            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_theme_builder)) },
                supportingContent = { Text(stringResource(R.string.settings_theme_builder_desc)) },
                leadingContent = { Icon(Lucide.SlidersHorizontal, contentDescription = null) },
                modifier = Modifier.clickable(role = Role.Button) {
                    viewModel.clearCustomThemeSaveState()
                    showCustomThemeBuilder = true
                },
            )

            // Dynamic colors (only on Android 12+)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                ListItem(
                    headlineContent = { Text(stringResource(R.string.settings_dynamic_color)) },
                    supportingContent = { Text(stringResource(R.string.settings_dynamic_color_desc)) },
                    leadingContent = {
                        Icon(Lucide.Wallpaper, contentDescription = null)
                    },
                    trailingContent = {
                        Switch(
                            checked = dynamicColor,
                            onCheckedChange = { viewModel.setDynamicColor(it) },
                            colors = switchColors
                        )
                    },
                    modifier = Modifier.clickable { viewModel.setDynamicColor(!dynamicColor) }
                )
            }

            // AMOLED dark mode
            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_amoled_dark)) },
                supportingContent = { Text(stringResource(R.string.settings_amoled_dark_desc)) },
                leadingContent = {
                    Icon(Lucide.Moon, contentDescription = null)
                },
                trailingContent = {
                    Switch(
                        checked = amoledDark,
                        onCheckedChange = { viewModel.setAmoledDark(it) },
                        colors = switchColors
                    )
                },
                modifier = Modifier.clickable { viewModel.setAmoledDark(!amoledDark) }
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f))

            // ======== Chat Display ========
            SectionHeader(stringResource(R.string.settings_section_chat_display))

            // Font size
            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_font_size)) },
                supportingContent = { Text(getFontSizeDisplayName(chatFontSize)) },
                leadingContent = {
                    Icon(Lucide.Type, contentDescription = null)
                },
                modifier = Modifier.clickable { showFontSizeDialog = true }
            )

            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_terminal_font_size)) },
                supportingContent = {
                    Text(stringResource(R.string.settings_terminal_font_size_value, terminalFontSize.roundToInt()))
                },
                leadingContent = {
                    Icon(Lucide.Terminal, contentDescription = null)
                },
                modifier = Modifier.clickable { showTerminalFontSizeDialog = true }
            )

            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_terminal_panel_hint)) },
                supportingContent = { Text(stringResource(R.string.settings_terminal_panel_hint_desc)) },
                leadingContent = { Icon(Lucide.PanelBottomOpen, contentDescription = null) },
                trailingContent = {
                    Switch(
                        checked = showTerminalPanelHint,
                        onCheckedChange = viewModel::setShowTerminalPanelHint,
                        colors = switchColors,
                    )
                },
                modifier = Modifier.clickable {
                    viewModel.setShowTerminalPanelHint(!showTerminalPanelHint)
                },
            )

            // Compact messages
            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_compact_messages)) },
                supportingContent = { Text(stringResource(R.string.settings_compact_messages_desc)) },
                leadingContent = {
                    Icon(Lucide.Rows3, contentDescription = null)
                },
                trailingContent = {
                    Switch(
                        checked = compactMessages,
                        onCheckedChange = { viewModel.setCompactMessages(it) },
                        colors = switchColors
                    )
                },
                modifier = Modifier.clickable { viewModel.setCompactMessages(!compactMessages) }
            )

            // Code word wrap
            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_code_word_wrap)) },
                supportingContent = { Text(stringResource(R.string.settings_code_word_wrap_desc)) },
                leadingContent = {
                    Icon(Lucide.WrapText, contentDescription = null)
                },
                trailingContent = {
                    Switch(
                        checked = codeWordWrap,
                        onCheckedChange = { viewModel.setCodeWordWrap(it) },
                        colors = switchColors
                    )
                },
                modifier = Modifier.clickable { viewModel.setCodeWordWrap(!codeWordWrap) }
            )

            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_hide_tool_details)) },
                supportingContent = { Text(stringResource(R.string.settings_hide_tool_details_desc)) },
                leadingContent = {
                    Icon(Lucide.EyeOff, contentDescription = null)
                },
                trailingContent = {
                    Switch(
                        checked = hideToolDetails,
                        onCheckedChange = viewModel::setHideToolDetails,
                        colors = switchColors,
                    )
                },
                modifier = Modifier.clickable {
                    viewModel.setHideToolDetails(!hideToolDetails)
                },
            )

            // Auto-expand tool results
            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_auto_expand_tools)) },
                supportingContent = { Text(stringResource(R.string.settings_auto_expand_tools_desc)) },
                leadingContent = {
                    Icon(Lucide.UnfoldVertical, contentDescription = null)
                },
                trailingContent = {
                    Switch(
                        checked = collapseTools,
                        onCheckedChange = { viewModel.setCollapseTools(it) },
                        enabled = !hideToolDetails,
                        colors = switchColors
                    )
                },
                modifier = Modifier.clickable(enabled = !hideToolDetails) {
                    viewModel.setCollapseTools(!collapseTools)
                }
            )

            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_expand_reasoning)) },
                supportingContent = { Text(stringResource(R.string.settings_expand_reasoning_desc)) },
                leadingContent = { Icon(Lucide.BrainCircuit, contentDescription = null) },
                trailingContent = {
                    Switch(
                        checked = expandReasoning,
                        onCheckedChange = { viewModel.setExpandReasoning(it) },
                        colors = switchColors,
                    )
                },
                modifier = Modifier.clickable { viewModel.setExpandReasoning(!expandReasoning) },
            )

            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_turn_dividers)) },
                supportingContent = { Text(stringResource(R.string.settings_turn_dividers_desc)) },
                leadingContent = { Icon(Lucide.SeparatorHorizontal, contentDescription = null) },
                trailingContent = {
                    Switch(
                        checked = showTurnDividers,
                        onCheckedChange = { viewModel.setShowTurnDividers(it) },
                        colors = switchColors,
                    )
                },
                modifier = Modifier.clickable { viewModel.setShowTurnDividers(!showTurnDividers) },
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f))

            // ======== Chat Behavior ========
            SectionHeader(stringResource(R.string.settings_section_chat_behavior))

            // Initial message count
            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_initial_messages)) },
                supportingContent = { Text("$initialMessageCount") },
                leadingContent = {
                    Icon(Lucide.History, contentDescription = null)
                },
                modifier = Modifier.clickable { showMessageCountDialog = true }
            )

            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_history_response_limit)) },
                supportingContent = {
                    Text(stringResource(R.string.settings_history_response_limit_value, messageHistoryResponseLimitMb))
                },
                leadingContent = { Icon(Lucide.MemoryStick, contentDescription = null) },
                modifier = Modifier.clickable { showMessageHistoryResponseLimitDialog = true },
            )

            // Confirm before send
            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_confirm_send)) },
                supportingContent = { Text(stringResource(R.string.settings_confirm_send_desc)) },
                leadingContent = {
                    Icon(Lucide.Send, contentDescription = null)
                },
                trailingContent = {
                    Switch(
                        checked = confirmBeforeSend,
                        onCheckedChange = { viewModel.setConfirmBeforeSend(it) },
                        colors = switchColors
                    )
                },
                modifier = Modifier.clickable { viewModel.setConfirmBeforeSend(!confirmBeforeSend) }
            )

            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_dictation_toggle_mode)) },
                supportingContent = { Text(stringResource(R.string.settings_dictation_toggle_mode_desc)) },
                leadingContent = { Icon(Lucide.Mic, contentDescription = null) },
                trailingContent = {
                    Switch(
                        checked = dictationToggleMode,
                        onCheckedChange = viewModel::setDictationToggleMode,
                        colors = switchColors,
                    )
                },
                modifier = Modifier.clickable { viewModel.setDictationToggleMode(!dictationToggleMode) },
            )

            // Haptic feedback
            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_haptic_feedback)) },
                supportingContent = { Text(stringResource(R.string.settings_haptic_feedback_desc)) },
                leadingContent = {
                    Icon(Lucide.Vibrate, contentDescription = null)
                },
                trailingContent = {
                    Switch(
                        checked = hapticFeedback,
                        onCheckedChange = {
                            viewModel.setHapticFeedback(it)
                            AppHaptics.perform(
                                settingsView,
                                AppHapticConfig(it, hapticDurationMillis, hapticAmplitude),
                            )
                        },
                        colors = switchColors
                    )
                },
                modifier = Modifier.clickable {
                    val enabled = !hapticFeedback
                    viewModel.setHapticFeedback(enabled)
                    AppHaptics.perform(
                        settingsView,
                        AppHapticConfig(enabled, hapticDurationMillis, hapticAmplitude),
                    )
                }
            )

            if (hapticFeedback) {
                ListItem(
                    headlineContent = { Text(stringResource(R.string.settings_haptic_pattern)) },
                    supportingContent = {
                        Text(stringResource(R.string.settings_haptic_pattern_value, hapticDurationMillis, hapticAmplitude))
                    },
                    leadingContent = { Icon(Lucide.Vibrate, contentDescription = null) },
                    modifier = Modifier.clickable { showHapticPatternDialog = true },
                )
            }

            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_favorites_enabled)) },
                supportingContent = { Text(stringResource(R.string.settings_favorites_enabled_desc)) },
                leadingContent = { Icon(Lucide.Star, contentDescription = null) },
                trailingContent = { Switch(sessionFeatures.favorites, viewModel::setFavoritesEnabled, colors = switchColors) },
                modifier = Modifier.clickable { viewModel.setFavoritesEnabled(!sessionFeatures.favorites) },
            )
            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_categories_enabled)) },
                supportingContent = { Text(stringResource(R.string.settings_categories_enabled_desc)) },
                leadingContent = { Icon(Lucide.Tag, contentDescription = null) },
                trailingContent = { Switch(sessionFeatures.categories, viewModel::setCategoriesEnabled, colors = switchColors) },
                modifier = Modifier.clickable { viewModel.setCategoriesEnabled(!sessionFeatures.categories) },
            )
            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_tabs_enabled)) },
                supportingContent = { Text(stringResource(R.string.settings_tabs_enabled_desc)) },
                leadingContent = { Icon(Lucide.Layers, contentDescription = null) },
                trailingContent = { Switch(sessionFeatures.tabs, viewModel::setTabsEnabled, colors = switchColors) },
                modifier = Modifier.clickable { viewModel.setTabsEnabled(!sessionFeatures.tabs) },
            )

            // Reading mode
            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_reading_auto_hide)) },
                leadingContent = { Icon(Lucide.PanelsTopLeft, contentDescription = null) },
                supportingContent = { Text(stringResource(R.string.settings_reading_auto_hide_desc)) },
                trailingContent = { Switch(readingAutoHide, viewModel::setReadingAutoHide, colors = switchColors) },
                modifier = Modifier.clickable { viewModel.setReadingAutoHide(!readingAutoHide) },
            )
            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_reading_hide_status)) },
                leadingContent = { Icon(Lucide.PanelTop, contentDescription = null) },
                trailingContent = { Switch(readingHideStatus, viewModel::setReadingHideStatus, colors = switchColors) },
                modifier = Modifier.clickable { viewModel.setReadingHideStatus(!readingHideStatus) },
            )
            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_reading_hide_navigation)) },
                leadingContent = { Icon(Lucide.PanelBottom, contentDescription = null) },
                trailingContent = { Switch(readingHideNavigation, viewModel::setReadingHideNavigation, colors = switchColors) },
                modifier = Modifier.clickable { viewModel.setReadingHideNavigation(!readingHideNavigation) },
            )

            // Optimize image attachments
            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_compress_images)) },
                supportingContent = { Text(stringResource(R.string.settings_compress_images_desc)) },
                leadingContent = {
                    Icon(Lucide.Scaling, contentDescription = null)
                },
                trailingContent = {
                    Switch(
                        checked = compressImageAttachments,
                        onCheckedChange = { viewModel.setCompressImageAttachments(it) },
                        colors = switchColors
                    )
                },
                modifier = Modifier.clickable {
                    viewModel.setCompressImageAttachments(!compressImageAttachments)
                }
            )

            if (compressImageAttachments) {
                ListItem(
                    headlineContent = { Text(stringResource(R.string.settings_compress_images_max_side)) },
                    supportingContent = { Text(getImageMaxSideDisplayName(imageAttachmentMaxLongSide)) },
                    leadingContent = {
                        Spacer(modifier = Modifier.width(24.dp))
                    },
                    modifier = Modifier.clickable { showImageMaxSideDialog = true }
                )

                ListItem(
                    headlineContent = { Text(stringResource(R.string.settings_compress_images_quality)) },
                    supportingContent = {
                        Text(stringResource(R.string.settings_compress_images_quality_value, imageAttachmentWebpQuality))
                    },
                    leadingContent = {
                        Spacer(modifier = Modifier.width(24.dp))
                    },
                    modifier = Modifier.clickable { showImageQualityDialog = true }
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f))

            // ======== Advanced ========
            SectionHeader(stringResource(R.string.settings_section_advanced))

            if (dev.minios.ocremote.distribution.DistributionPolicy.LOCAL_RUNTIME) {
            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_local_runtime)) },
                supportingContent = { Text(stringResource(R.string.settings_local_runtime_desc)) },
                leadingContent = {
                    Icon(Lucide.SquareTerminal, contentDescription = null)
                },
                trailingContent = {
                    Switch(
                        checked = showLocalRuntime,
                        onCheckedChange = { viewModel.setShowLocalRuntime(it) },
                        colors = switchColors,
                    )
                },
                modifier = Modifier.clickable { viewModel.setShowLocalRuntime(!showLocalRuntime) },
            )


            }

            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_additional_api_features)) },
                supportingContent = { Text(stringResource(R.string.settings_additional_api_features_desc)) },
                leadingContent = { Icon(Lucide.SlidersHorizontal, contentDescription = null) },
                trailingContent = {
                    Switch(additionalApiFeatures, viewModel::setAdditionalApiFeatures, colors = switchColors)
                },
                modifier = Modifier.clickable { viewModel.setAdditionalApiFeatures(!additionalApiFeatures) },
            )

            ListItem(
                headlineContent = { Text(stringResource(R.string.diagnostics_title)) },
                supportingContent = { Text(stringResource(R.string.diagnostics_settings_desc)) },
                leadingContent = { Icon(Lucide.Bug, contentDescription = null) },
                modifier = Modifier.clickable(onClick = onNavigateToDiagnostics),
            )
        }

        if (showThemeDialog) {
            ThemePickerDialog(
                currentTheme = currentTheme,
                onThemeSelected = { theme ->
                    viewModel.setTheme(theme)
                    showThemeDialog = false
                },
                onDismiss = { showThemeDialog = false }
            )
        }

        if (showInterfaceColorsDialog && !usesWallpaper) {
            InterfaceColorPickerDialog(
                currentChoice = interfaceColors,
                savedCustomTheme = interfaceColors.customTheme ?: savedCustomTheme,
                amoledDark = amoledDark,
                onSelect = { choice ->
                    showInterfaceColorsDialog = false
                    viewModel.setInterfaceColors(choice.palette, choice.accentColor) { interfaceColorsSaveFailed = true }
                },
                onDismiss = { showInterfaceColorsDialog = false },
            )
        }

        if (showCustomThemeBuilder) {
            CustomThemeBuilderDialog(
                savedTheme = interfaceColors.customTheme ?: savedCustomTheme,
                activeChoice = interfaceColors,
                initiallyDark = appThemeUsesDarkColors(currentTheme),
                wallpaperActive = usesWallpaper,
                amoledEnabled = amoledDark,
                saveState = customThemeSaveState,
                onSave = { viewModel.saveCustomTheme(it, replaceWallpaper = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) },
                onDismiss = {
                    showCustomThemeBuilder = false
                    viewModel.clearCustomThemeSaveState()
                },
            )
        }

        if (showLanguageDialog) {
            LanguagePickerDialog(
                currentLanguage = currentLanguage,
                onLanguageSelected = { languageCode ->
                    viewModel.setLanguage(languageCode)
                    showLanguageDialog = false
                },
                onDismiss = { showLanguageDialog = false }
            )
        }

        if (showFontSizeDialog) {
            FontSizePickerDialog(
                currentSize = chatFontSize,
                onSizeSelected = { size ->
                    viewModel.setChatFontSize(size)
                    showFontSizeDialog = false
                },
                onDismiss = { showFontSizeDialog = false }
            )
        }

        if (showMessageCountDialog) {
            MessageCountPickerDialog(
                currentCount = initialMessageCount,
                onCountSelected = { count ->
                    viewModel.setInitialMessageCount(count)
                    showMessageCountDialog = false
                },
                onDismiss = { showMessageCountDialog = false }
            )
        }

        if (showMessageHistoryResponseLimitDialog) {
            MessageHistoryResponseLimitPickerDialog(
                currentLimitMb = messageHistoryResponseLimitMb,
                onLimitSelected = { limitMb ->
                    viewModel.setMessageHistoryResponseLimitMb(limitMb)
                    showMessageHistoryResponseLimitDialog = false
                },
                onDismiss = { showMessageHistoryResponseLimitDialog = false },
            )
        }

        if (showRecentDirectoryCountDialog) {
            RecentDirectoryCountPickerDialog(
                currentCount = recentDirectoryCount,
                onCountSelected = { count ->
                    viewModel.setRecentDirectoryCount(count)
                    showRecentDirectoryCountDialog = false
                },
                onDismiss = { showRecentDirectoryCountDialog = false },
            )
        }

        if (showReconnectModeDialog) {
            ReconnectModePickerDialog(
                currentMode = reconnectMode,
                onModeSelected = { mode ->
                    viewModel.setReconnectMode(mode)
                    showReconnectModeDialog = false
                },
                onDismiss = { showReconnectModeDialog = false }
            )
        }

        if (showHapticPatternDialog) {
            HapticPatternDialog(
                currentDurationMillis = hapticDurationMillis,
                currentAmplitude = hapticAmplitude,
                onSave = { durationMillis, amplitude ->
                    viewModel.setHapticPattern(durationMillis, amplitude)
                    showHapticPatternDialog = false
                },
                onDismiss = { showHapticPatternDialog = false },
            )
        }

        if (showTerminalFontSizeDialog) {
            TerminalFontSizeDialog(
                currentSize = terminalFontSize,
                onSizeSelected = { size ->
                    viewModel.setTerminalFontSize(size)
                    showTerminalFontSizeDialog = false
                },
                onDismiss = { showTerminalFontSizeDialog = false }
            )
        }

        if (showWebOpeningDialog) {
            WebOpeningPreferenceDialog(
                current = webOpeningPreference,
                onSelected = { preference ->
                    savingWebOpening = true
                    webOpeningSaveFailed = false
                    viewModel.setWebOpeningPreference(preference) { saved ->
                        savingWebOpening = false
                        webOpeningSaveFailed = !saved
                        if (saved) showWebOpeningDialog = false
                    }
                },
                onDismiss = { showWebOpeningDialog = false },
                busy = savingWebOpening,
                failed = webOpeningSaveFailed,
            )
        }

        if (showImageMaxSideDialog) {
            ImageCompressionMaxSideDialog(
                currentMaxSide = imageAttachmentMaxLongSide,
                onSelected = { px ->
                    viewModel.setImageAttachmentMaxLongSide(px)
                    showImageMaxSideDialog = false
                },
                onDismiss = { showImageMaxSideDialog = false }
            )
        }

        if (showImageQualityDialog) {
            ImageCompressionQualityDialog(
                currentQuality = imageAttachmentWebpQuality,
                onSelected = { quality ->
                    viewModel.setImageAttachmentWebpQuality(quality)
                    showImageQualityDialog = false
                },
                onDismiss = { showImageQualityDialog = false }
            )
        }

    }
}

@Composable
internal fun SessionCategoriesDialog(
    categories: List<SessionCategory>,
    onSave: (String?, String, String, String) -> Unit,
    onDelete: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var editingId by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    var color by remember { mutableStateOf(SessionCategoryColorKeys.first()) }
    var icon by remember { mutableStateOf(SessionCategoryIconKeys.first()) }

    fun edit(category: SessionCategory?) {
        editingId = category?.id
        name = category?.name.orEmpty()
        color = category?.color ?: SessionCategoryColorKeys.first()
        icon = category?.icon ?: SessionCategoryIconKeys.first()
        editing = true
    }
    val saveCategory = {
        if (editing && name.isNotBlank()) {
            editing = false
            onSave(editingId, name, color, icon)
        }
    }
    val back = { if (editing) editing = false else onDismiss() }

    AppSettingsDialogLayout(
        title = stringResource(if (editing) R.string.settings_category_edit else R.string.settings_session_categories),
        onDismissRequest = back,
        modalClose = onDismiss.takeUnless { editing },
        actions = {
            if (editing) {
                AppDialogActions(
                    dismissText = stringResource(R.string.cancel),
                    confirmText = stringResource(R.string.settings_category_save),
                    onDismiss = back,
                    onConfirm = saveCategory,
                    confirmEnabled = name.isNotBlank(),
                )
            } else {
                AppPrimaryButton(onClick = { edit(null) }) {
                    Text(stringResource(R.string.settings_category_add))
                }
            }
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .verticalScroll(key(editing) { rememberScrollState() })
                .padding(horizontal = 24.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (editing) {
                dev.minios.ocremote.ui.components.HardwareSubmitTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.settings_category_name)) },
                    submitEnabled = name.isNotBlank(),
                    onSubmit = saveCategory,
                    modifier = Modifier.fillMaxWidth(),
                )

                Text(stringResource(R.string.settings_category_color), style = MaterialTheme.typography.labelLarge)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    SessionCategoryColorKeys.forEach { key ->
                        val selected = key == color
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(CircleShape)
                                .background(sessionCategoryColor(key))
                                .then(
                                    if (selected) Modifier.border(3.dp, MaterialTheme.colorScheme.onSurface, CircleShape)
                                    else Modifier
                                )
                                .clickable { color = key },
                            contentAlignment = Alignment.Center,
                        ) {
                            if (selected) {
                                Icon(
                                    Lucide.Check,
                                    contentDescription = null,
                                    tint = Color.White,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }
                }

                Text(stringResource(R.string.settings_category_icon), style = MaterialTheme.typography.labelLarge)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SessionCategoryIconKeys.forEach { key ->
                        val selected = key == icon
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = when {
                                selected && !isAmoledTheme() -> sessionCategoryColor(color).copy(alpha = 0.18f)
                                else -> Color.Transparent
                            },
                            border = if (selected) BorderStroke(1.dp, sessionCategoryColor(color)) else null,
                            modifier = Modifier.clickable { icon = key },
                        ) {
                            Icon(
                                imageVector = sessionCategoryIcon(key),
                                contentDescription = null,
                                tint = if (selected) sessionCategoryColor(color) else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(10.dp).size(22.dp),
                            )
                        }
                    }
                }
            } else {
                if (categories.isEmpty()) {
                    Text(
                        text = stringResource(R.string.settings_categories_empty),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 12.dp),
                    )
                } else {
                    categories.forEach { category ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable { edit(category) }
                                .padding(start = 12.dp, top = 8.dp, bottom = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = sessionCategoryIcon(category.icon),
                                contentDescription = null,
                                tint = sessionCategoryColor(category.color),
                            )
                            Text(
                                text = category.name,
                                modifier = Modifier.weight(1f).padding(horizontal = 12.dp),
                                style = MaterialTheme.typography.bodyLarge,
                            )
                            IconButton(onClick = { onDelete(category.id) }) {
                                Icon(
                                    Lucide.Trash2,
                                    contentDescription = stringResource(R.string.settings_category_delete),
                                    tint = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionHeader(title: String) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface)
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp)
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LocalServerLaunchOptionsDialog(
    enabled: Boolean,
    v2: Boolean = false,
    proxyUrl: String,
    noProxyList: String,
    allowLanAccess: Boolean,
    serverUsername: String,
    serverPassword: String,
    runInBackground: Boolean,
    autoStart: Boolean,
    startupTimeoutSec: Int,
    onDismiss: () -> Unit,
    onSave: (
        enabled: Boolean,
        proxyUrl: String,
        noProxyList: String,
        allowLanAccess: Boolean,
        serverUsername: String,
        serverPassword: String,
        runInBackground: Boolean,
        autoStart: Boolean,
        startupTimeoutSec: Int,
    ) -> Unit,
) {
    val isAmoled = isAmoledTheme()
    var localEnabled by remember(enabled) { mutableStateOf(enabled) }
    var localProxyUrl by remember(proxyUrl) { mutableStateOf(proxyUrl) }
    var localNoProxyList by remember(noProxyList) { mutableStateOf(noProxyList) }
    var localAllowLanAccess by remember(allowLanAccess) { mutableStateOf(allowLanAccess) }
    var localServerUsername by remember(serverUsername) { mutableStateOf(serverUsername) }
    var localServerPassword by remember(serverPassword) { mutableStateOf(serverPassword) }
    var localRunInBackground by remember(runInBackground) { mutableStateOf(runInBackground) }
    var localAutoStart by remember(autoStart) { mutableStateOf(autoStart) }
    var localStartupTimeoutSec by remember(startupTimeoutSec) { mutableIntStateOf(startupTimeoutSec) }
    var maskProxyUrl by remember { mutableStateOf(true) }
    var maskServerPassword by remember { mutableStateOf(true) }
    var timeoutExpanded by remember { mutableStateOf(false) }
    val timeoutOptions = listOf(15, 30, 45, 60, 90, 120)
    val trimmedProxyUrl = localProxyUrl.trim()
    val trimmedNoProxy = localNoProxyList.trim()
    val trimmedServerPassword = localServerPassword.trim()
    val canSave = !localEnabled || trimmedProxyUrl.isNotBlank()
    var submitted by remember { mutableStateOf(false) }
    val save = {
        if (canSave && !submitted) {
            submitted = true
            onSave(localEnabled, trimmedProxyUrl, trimmedNoProxy, localAllowLanAccess,
                localServerUsername.trim(), trimmedServerPassword, localRunInBackground,
                localAutoStart && localRunInBackground, localStartupTimeoutSec)
        }
    }
    val switchColors = if (isAmoled) {
        SwitchDefaults.colors(
            checkedThumbColor = MaterialTheme.colorScheme.primary,
            checkedTrackColor = Color.Black,
            checkedBorderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.8f),
            uncheckedThumbColor = MaterialTheme.colorScheme.outline,
            uncheckedTrackColor = Color.Black,
            uncheckedBorderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.8f),
        )
    } else {
        SwitchDefaults.colors()
    }

    AppSettingsDialog(
        title = stringResource(R.string.home_local_launch_options),
        onDismissRequest = onDismiss,
        actions = {
            AppDialogActions(
                dismissText = stringResource(R.string.cancel),
                confirmText = stringResource(R.string.server_save),
                onDismiss = onDismiss,
                onConfirm = save,
                confirmEnabled = canSave && !submitted,
            )
        },
    ) {
        LaunchOptionsSectionLabel(R.string.home_local_network_section)
        LaunchOptionsSwitch(
            title = stringResource(R.string.home_local_allow_lan_access),
            description = stringResource(R.string.home_local_allow_lan_access_desc),
            checked = localAllowLanAccess,
            onCheckedChange = { localAllowLanAccess = it },
            colors = switchColors,
        )

        LaunchOptionsSectionLabel(R.string.home_local_security_section)
        if (v2) {
            Text(stringResource(R.string.local_runtime_v2_auth_hint),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            dev.minios.ocremote.ui.components.HardwareSubmitTextField(
                value = localServerUsername,
                onValueChange = { localServerUsername = it },
                modifier = Modifier.fillMaxWidth(),
                submitEnabled = canSave && !submitted,
                onSubmit = save,
                label = { Text(stringResource(R.string.home_local_server_username_label)) },
                placeholder = { Text(stringResource(R.string.home_local_server_username_placeholder)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
            )
        }

        dev.minios.ocremote.ui.components.HardwareSubmitTextField(
            value = localServerPassword,
            onValueChange = { localServerPassword = it },
            modifier = Modifier.fillMaxWidth(),
            submitEnabled = canSave && !submitted,
            onSubmit = save,
            label = { Text(stringResource(R.string.home_local_server_password_label)) },
            placeholder = {
                Text(stringResource(if (v2) R.string.local_runtime_v2_password_placeholder
                    else R.string.home_local_server_password_placeholder))
            },
            trailingIcon = {
                IconButton(onClick = { maskServerPassword = !maskServerPassword }) {
                    Icon(
                        imageVector = if (maskServerPassword) Lucide.Eye else Lucide.EyeOff,
                        contentDescription = null,
                    )
                }
            },
            visualTransformation = if (maskServerPassword) FullStringMaskTransformation else VisualTransformation.None,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        )

        if (!v2 && localAllowLanAccess && trimmedServerPassword.isBlank()) {
            Text(
                text = stringResource(R.string.home_local_lan_password_warning),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }

        LaunchOptionsSectionLabel(R.string.home_local_proxy_section)
        LaunchOptionsSwitch(
            title = stringResource(R.string.home_local_proxy_enable),
            description = stringResource(R.string.home_local_proxy_url_label),
            checked = localEnabled,
            onCheckedChange = { localEnabled = it },
            colors = switchColors,
        )
        if (localEnabled) {
            dev.minios.ocremote.ui.components.HardwareSubmitTextField(
                value = localProxyUrl,
                onValueChange = { localProxyUrl = it },
                modifier = Modifier.fillMaxWidth(),
                submitEnabled = canSave && !submitted,
                onSubmit = save,
                label = { Text(stringResource(R.string.home_local_proxy_url_label)) },
                placeholder = { Text("http://127.0.0.1:8080") },
                trailingIcon = {
                    IconButton(onClick = { maskProxyUrl = !maskProxyUrl }) {
                        Icon(
                            imageVector = if (maskProxyUrl) Lucide.Eye else Lucide.EyeOff,
                            contentDescription = null,
                        )
                    }
                },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                isError = trimmedProxyUrl.isBlank(),
                visualTransformation = if (maskProxyUrl) FullStringMaskTransformation else VisualTransformation.None,
            )

            OutlinedTextField(
                value = localNoProxyList,
                onValueChange = { localNoProxyList = it },
                modifier = Modifier.fillMaxWidth(),
                minLines = 2,
                maxLines = 4,
                label = { Text(stringResource(R.string.home_local_proxy_no_proxy_label)) },
                placeholder = { Text(LocalServerManager.DEFAULT_NO_PROXY_LIST) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
            )

            Text(
                text = stringResource(R.string.home_local_proxy_no_proxy_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        LaunchOptionsSectionLabel(R.string.home_local_autostart_section)
        LaunchOptionsSwitch(
            title = stringResource(R.string.home_local_run_background_label),
            description = stringResource(R.string.home_local_run_background_desc),
            checked = localRunInBackground,
            onCheckedChange = {
                localRunInBackground = it
                if (!it) localAutoStart = false
            },
            colors = switchColors,
        )
        LaunchOptionsSwitch(
            title = stringResource(R.string.home_local_auto_start_label),
            description = stringResource(if (localRunInBackground) R.string.home_local_auto_start_desc
                else R.string.home_local_auto_start_requires_background),
            checked = localAutoStart,
            onCheckedChange = { localAutoStart = it },
            enabled = localRunInBackground,
            colors = switchColors,
        )

        ExposedDropdownMenuBox(
            expanded = timeoutExpanded,
            onExpandedChange = { timeoutExpanded = !timeoutExpanded },
        ) {
            OutlinedTextField(
                value = stringResource(R.string.home_local_startup_timeout_value, localStartupTimeoutSec),
                onValueChange = {},
                readOnly = true,
                modifier = Modifier.menuAnchor().fillMaxWidth(),
                label = { Text(stringResource(R.string.home_local_startup_timeout_label)) },
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = timeoutExpanded) },
            )
            AppDropdownMenu(
                expanded = timeoutExpanded,
                onDismissRequest = { timeoutExpanded = false },
                modifier = Modifier.exposedDropdownSize().appPopupBorder(),
                containerColor = appPopupContainerColor(),
            ) {
                timeoutOptions.forEach { value ->
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.home_local_startup_timeout_value, value)) },
                        onClick = {
                            localStartupTimeoutSec = value
                            timeoutExpanded = false
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun LaunchOptionsSectionLabel(label: Int) {
    Text(
        text = stringResource(label),
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun LaunchOptionsSwitch(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    colors: SwitchColors,
    enabled: Boolean = true,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(description, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled, colors = colors)
    }
}

private object FullStringMaskTransformation : VisualTransformation {
    override fun filter(text: androidx.compose.ui.text.AnnotatedString): androidx.compose.ui.text.input.TransformedText {
        val raw = text.text
        if (raw.isEmpty()) {
            return androidx.compose.ui.text.input.TransformedText(text, androidx.compose.ui.text.input.OffsetMapping.Identity)
        }
        val masked = "\u2022".repeat(raw.length)
        return androidx.compose.ui.text.input.TransformedText(
            androidx.compose.ui.text.AnnotatedString(masked),
            androidx.compose.ui.text.input.OffsetMapping.Identity,
        )
    }
}

/**
 * Reusable single-selection picker dialog styled to match
 * the ModelPickerDialog visual language: selected item gets a
 * rounded background highlight and a check icon.
 *
 * @param title       Dialog title string.
 * @param options     List of key-label pairs to display.
 * @param selectedKey The currently selected key.
 * @param onSelect    Called with the key when an option is tapped.
 * @param onDismiss   Called when the dialog should close.
 * @param maxHeight   Maximum dialog height in dp (useful for long lists).
 * @param leadingContent Optional decorative content before the option label.
 */
@Composable
internal fun <K> SettingsPickerDialog(
    title: String,
    options: List<Pair<K, String>>,
    selectedKey: K,
    onSelect: (K) -> Unit,
    onDismiss: () -> Unit,
    maxHeight: Int = 480,
    leadingContent: (@Composable (K) -> Unit)? = null,
) {
    AppSettingsPickerDialog(
        title = title,
        options = options,
        selectedKey = selectedKey,
        onSelect = onSelect,
        onDismiss = onDismiss,
        maxHeight = maxHeight,
        leadingContent = leadingContent,
    )
}

@Composable
private fun BackgroundDeliverySetting(mode: BackgroundDelivery, onChange: (BackgroundDelivery) -> Unit) {
    val transport = (LocalContext.current.applicationContext as? OpenCodeApp)?.pushTransport
    val status = transport?.status?.collectAsState()?.value
    val configured = transport?.configured == true
    var picking by rememberSaveable { mutableStateOf(false) }
    val labels = mapOf(
        BackgroundDelivery.AUTO to stringResource(R.string.delivery_auto),
        BackgroundDelivery.PUSH to stringResource(R.string.delivery_push),
        BackgroundDelivery.PERSISTENT to stringResource(R.string.delivery_persistent),
    )
    val description = when {
        mode == BackgroundDelivery.PERSISTENT -> R.string.delivery_persistent_desc
        !configured -> R.string.delivery_no_config
        mode == BackgroundDelivery.PUSH -> R.string.delivery_push_desc
        else -> R.string.delivery_auto_desc
    }
    ListItem(
        headlineContent = { Text(stringResource(R.string.settings_delivery)) },
        leadingContent = { Icon(Lucide.Radio, contentDescription = null) },
        supportingContent = {
            Column {
                Text(labels.getValue(mode), color = MaterialTheme.colorScheme.primary)
                Text(stringResource(description))
                if (configured && mode != BackgroundDelivery.PERSISTENT && status != null && status.total > 0) {
                    Text(stringResource(R.string.delivery_status, status.registered, status.total))
                }
            }
        },
        modifier = Modifier.clickable { picking = true },
    )
    if (picking) SettingsPickerDialog(
        title = stringResource(R.string.settings_delivery),
        options = labels.filterKeys { configured || it != BackgroundDelivery.PUSH }.toList(),
        selectedKey = mode,
        onSelect = { picking = false; onChange(it) },
        onDismiss = { picking = false },
    )
}

private fun AppAccentColor.labelResource(): Int = when (this) {
    AppAccentColor.DEFAULT -> R.string.settings_palette_classic
    AppAccentColor.BLUE -> R.string.settings_accent_blue
    AppAccentColor.TEAL -> R.string.settings_accent_teal
    AppAccentColor.ROSE -> R.string.settings_accent_rose
    AppAccentColor.AMBER -> R.string.settings_accent_amber
    AppAccentColor.PURPLE -> R.string.settings_accent_purple
    AppAccentColor.GREEN -> R.string.settings_accent_green
}

private fun AppPalette.labelResource(): Int = when (this) {
    AppPalette.OC_MINT -> R.string.settings_palette_oc_mint
    AppPalette.OC_MINT_MONO -> R.string.settings_palette_oc_mint_mono
    AppPalette.CUSTOM -> R.string.settings_palette_custom
    AppPalette.CLASSIC -> R.string.settings_palette_classic
    AppPalette.CATPPUCCIN_LATTE -> R.string.settings_palette_latte
    AppPalette.CATPPUCCIN_FRAPPE -> R.string.settings_palette_frappe
    AppPalette.CATPPUCCIN_MACCHIATO -> R.string.settings_palette_macchiato
    AppPalette.CATPPUCCIN_MOCHA -> R.string.settings_palette_mocha
    AppPalette.DRACULA -> R.string.settings_palette_dracula
    AppPalette.NORD -> R.string.settings_palette_nord
    AppPalette.SOLARIZED_LIGHT, AppPalette.SOLARIZED_DARK -> R.string.settings_palette_solarized
    AppPalette.GRUVBOX_DARK -> R.string.settings_palette_gruvbox
}

@Composable
private fun ColorSwatch(color: Color) {
    Box(
        Modifier
            .size(20.dp)
            .background(color, CircleShape)
            .border(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f), CircleShape),
    )
}

internal fun InterfaceColors.labelResource(): Int =
    if (accentColor != AppAccentColor.DEFAULT) accentColor.labelResource() else palette.labelResource()

internal fun interfaceColorChoices(
    savedTheme: CustomTheme?,
    selectedPalette: AppPalette = AppPalette.DEFAULT,
): List<InterfaceColors> = buildList {
    for (palette in AppPalette.entries) {
        if (palette != palette.representative) continue
        when (palette) {
            AppPalette.CUSTOM -> {
                if (savedTheme != null) add(InterfaceColors(palette, customTheme = savedTheme))
            }
            AppPalette.CLASSIC -> AppAccentColor.entries.forEach { add(InterfaceColors(palette, it)) }
            // Reflect an existing selection by its exact saved ID even if its colors share a row.
            else -> add(InterfaceColors(if (selectedPalette.representative == palette) selectedPalette else palette))
        }
    }
}

@Composable
private fun InterfaceColorPickerDialog(
    currentChoice: InterfaceColors,
    savedCustomTheme: CustomTheme?,
    amoledDark: Boolean,
    onSelect: (InterfaceColors) -> Unit,
    onDismiss: () -> Unit,
) {
    val choices = interfaceColorChoices(savedCustomTheme, currentChoice.palette)
    SettingsPickerDialog(
        title = stringResource(R.string.settings_color_palette),
        options = choices.map { it to stringResource(it.labelResource()) },
        selectedKey = currentChoice,
        onSelect = onSelect,
        onDismiss = onDismiss,
        leadingContent = {
            ColorSwatch(
                if (it.accentColor == AppAccentColor.DEFAULT) paletteSwatchColor(it.palette, it.customTheme, amoledDark)
                else accentSwatchColor(it.accentColor),
            )
        },
    )
}

@Composable
private fun ThemePickerDialog(
    currentTheme: String,
    onThemeSelected: (String) -> Unit,
    onDismiss: () -> Unit
) {
    SettingsPickerDialog(
        title = stringResource(R.string.dialog_select_theme),
        options = listOf(
            "system" to stringResource(R.string.settings_theme_system),
            "light" to stringResource(R.string.settings_theme_light),
            "dark" to stringResource(R.string.settings_theme_dark)
        ),
        selectedKey = currentTheme,
        onSelect = onThemeSelected,
        onDismiss = onDismiss
    )
}

@Composable
private fun LanguagePickerDialog(
    currentLanguage: String,
    onLanguageSelected: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val systemDefault = stringResource(R.string.settings_language_system)

    SettingsPickerDialog(
        title = stringResource(R.string.dialog_select_language),
        options = listOf(
            "" to systemDefault,
            "en" to "English",
            "ar" to "العربية",
            "de" to "Deutsch",
            "es" to "Español",
            "fr" to "Français",
            "id" to "Bahasa Indonesia",
            "it" to "Italiano",
            "ja" to "日本語",
            "ko" to "한국어",
            "pl" to "Polski",
            "pt-BR" to "Português (Brasil)",
            "ru" to "Русский",
            "tr" to "Türkçe",
            "uk" to "Українська",
            "zh-CN" to "简体中文"
        ),
        selectedKey = currentLanguage,
        onSelect = onLanguageSelected,
        onDismiss = onDismiss,
        maxHeight = 520
    )
}

@Composable
private fun FontSizePickerDialog(
    currentSize: String,
    onSizeSelected: (String) -> Unit,
    onDismiss: () -> Unit
) {
    SettingsPickerDialog(
        title = stringResource(R.string.settings_font_size),
        options = listOf(
            "small" to stringResource(R.string.settings_font_size_small),
            "medium" to stringResource(R.string.settings_font_size_medium),
            "large" to stringResource(R.string.settings_font_size_large)
        ),
        selectedKey = currentSize,
        onSelect = onSizeSelected,
        onDismiss = onDismiss
    )
}

@Composable
private fun MessageCountPickerDialog(
    currentCount: Int,
    onCountSelected: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    SettingsPickerDialog(
        title = stringResource(R.string.settings_initial_messages),
        options = listOf(25, 50, 100, 200).map { it to "$it" },
        selectedKey = currentCount,
        onSelect = onCountSelected,
        onDismiss = onDismiss
    )
}

@Composable
private fun MessageHistoryResponseLimitPickerDialog(
    currentLimitMb: Int,
    onLimitSelected: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    SettingsPickerDialog(
        title = stringResource(R.string.settings_history_response_limit),
        options = listOf(8, 16, 24, 32, 48, 64, 96, 128).map {
            it to stringResource(R.string.settings_history_response_limit_value, it)
        },
        selectedKey = currentLimitMb,
        onSelect = onLimitSelected,
        onDismiss = onDismiss,
    )
}

@Composable
private fun RecentDirectoryCountPickerDialog(
    currentCount: Int,
    onCountSelected: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    SettingsPickerDialog(
        title = stringResource(R.string.settings_recent_directories),
        options = listOf(5, 10, 15, 20, 30, 50).map { it to "$it" },
        selectedKey = currentCount,
        onSelect = onCountSelected,
        onDismiss = onDismiss,
    )
}

@Composable
private fun ReconnectModePickerDialog(
    currentMode: String,
    onModeSelected: (String) -> Unit,
    onDismiss: () -> Unit
) {
    SettingsPickerDialog(
        title = stringResource(R.string.dialog_select_reconnect_mode),
        options = listOf(
            "aggressive" to stringResource(R.string.settings_reconnect_aggressive),
            "normal" to stringResource(R.string.settings_reconnect_normal),
            "conservative" to stringResource(R.string.settings_reconnect_conservative)
        ),
        selectedKey = currentMode,
        onSelect = onModeSelected,
        onDismiss = onDismiss
    )
}

@Composable
private fun HapticPatternDialog(
    currentDurationMillis: Int,
    currentAmplitude: Int,
    onSave: (durationMillis: Int, amplitude: Int) -> Unit,
    onDismiss: () -> Unit,
) {
    var durationMillis by remember(currentDurationMillis) {
        mutableFloatStateOf(currentDurationMillis.coerceIn(5, 100).toFloat())
    }
    var amplitude by remember(currentAmplitude) {
        mutableFloatStateOf(currentAmplitude.coerceIn(1, 255).toFloat())
    }
    val view = LocalView.current

    AppSettingsDialog(
        title = stringResource(R.string.settings_haptic_pattern),
        onDismissRequest = onDismiss,
        actions = {
            AppDialogActions(
                dismissText = stringResource(R.string.cancel),
                confirmText = stringResource(R.string.server_save),
                onDismiss = onDismiss,
                onConfirm = { onSave(durationMillis.roundToInt(), amplitude.roundToInt()) },
            )
        },
    ) {
        Text(
            stringResource(R.string.settings_haptic_duration_value, durationMillis.roundToInt()),
            style = MaterialTheme.typography.bodyLarge,
        )
        Slider(
            value = durationMillis,
            onValueChange = { durationMillis = it },
            valueRange = 5f..100f,
        )
        Text(
            stringResource(R.string.settings_haptic_amplitude_value, amplitude.roundToInt()),
            style = MaterialTheme.typography.bodyLarge,
        )
        Slider(
            value = amplitude,
            onValueChange = { amplitude = it },
            valueRange = 1f..255f,
        )
        AppSecondaryButton(
            onClick = {
                AppHaptics.perform(
                    view,
                    AppHapticConfig(
                        enabled = true,
                        durationMillis = durationMillis.roundToInt(),
                        amplitude = amplitude.roundToInt(),
                    ),
                )
            },
            modifier = Modifier.fillMaxWidth(),
            outlined = true,
        ) {
            Text(stringResource(R.string.settings_haptic_test))
        }
    }
}

@Composable
private fun TerminalFontSizeDialog(
    currentSize: Float,
    onSizeSelected: (Float) -> Unit,
    onDismiss: () -> Unit
) {
    var selected by remember(currentSize) { mutableFloatStateOf(currentSize.coerceIn(6f, 20f)) }

    AppSettingsDialog(
        title = stringResource(R.string.settings_terminal_font_size),
        onDismissRequest = onDismiss,
        actions = {
            AppDialogActions(
                dismissText = stringResource(R.string.cancel),
                confirmText = stringResource(R.string.ok),
                onDismiss = onDismiss,
                onConfirm = { onSizeSelected(selected.roundToInt().toFloat()) },
            )
        },
    ) {
        Text(
            text = stringResource(R.string.settings_terminal_font_size_value, selected.roundToInt()),
            style = MaterialTheme.typography.bodyLarge,
        )
        Slider(
            value = selected,
            onValueChange = { selected = it },
            valueRange = 6f..20f,
            steps = 13,
        )
    }
}

@Composable
private fun ImageCompressionMaxSideDialog(
    currentMaxSide: Int,
    onSelected: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    val options = listOf(0, 720, 960, 1080, 1440, 1920, 2560)
    SettingsPickerDialog(
        title = stringResource(R.string.settings_compress_images_max_side),
        options = options.map { it to getImageMaxSideDisplayName(it) },
        selectedKey = currentMaxSide,
        onSelect = onSelected,
        onDismiss = onDismiss
    )
}

@Composable
private fun ImageCompressionQualityDialog(
    currentQuality: Int,
    onSelected: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    val options = listOf(40, 50, 60, 70, 80)
    SettingsPickerDialog(
        title = stringResource(R.string.settings_compress_images_quality),
        options = options.map {
            it to stringResource(R.string.settings_compress_images_quality_value, it)
        },
        selectedKey = currentQuality,
        onSelect = onSelected,
        onDismiss = onDismiss
    )
}

@Composable
private fun getThemeDisplayName(theme: String): String {
    return when (theme) {
        "system" -> stringResource(R.string.settings_theme_system)
        "light" -> stringResource(R.string.settings_theme_light)
        "dark" -> stringResource(R.string.settings_theme_dark)
        else -> theme
    }
}

@Composable
private fun getFontSizeDisplayName(size: String): String {
    return when (size) {
        "small" -> stringResource(R.string.settings_font_size_small)
        "medium" -> stringResource(R.string.settings_font_size_medium)
        "large" -> stringResource(R.string.settings_font_size_large)
        else -> size
    }
}

@Composable
private fun getLanguageDisplayName(code: String): String {
    val systemDefault = stringResource(R.string.settings_language_system)
    
    if (code.isEmpty()) return systemDefault
    
    // Parse the language tag and get native display name
    val locale = if (code.contains("-")) {
        val parts = code.split("-")
        if (parts.size >= 2) {
            Locale(parts[0], parts[1].uppercase())
        } else {
            Locale(parts[0])
        }
    } else {
        Locale(code)
    }
    
    return locale.getDisplayName(locale).replaceFirstChar { 
        if (it.isLowerCase()) it.titlecase(locale) else it.toString() 
    }
}

@Composable
private fun getReconnectModeDisplayName(mode: String): String {
    return when (mode) {
        "aggressive" -> stringResource(R.string.settings_reconnect_aggressive)
        "normal" -> stringResource(R.string.settings_reconnect_normal)
        "conservative" -> stringResource(R.string.settings_reconnect_conservative)
        else -> mode
    }
}

@Composable
private fun getImageMaxSideDisplayName(px: Int): String {
    if (px <= 0) {
        return stringResource(R.string.settings_compress_images_max_side_keep_original)
    }
    return stringResource(R.string.settings_compress_images_max_side_value, px)
}
