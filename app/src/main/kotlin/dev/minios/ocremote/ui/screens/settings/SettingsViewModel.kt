package dev.minios.ocremote.ui.screens.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.minios.ocremote.data.repository.LocalServerManager
import dev.minios.ocremote.data.repository.BackgroundDelivery
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.data.repository.SyncRepository
import dev.minios.ocremote.data.repository.SyncState
import dev.minios.ocremote.domain.model.AppAccentColor
import dev.minios.ocremote.domain.model.AppPalette
import dev.minios.ocremote.domain.model.CustomTheme
import dev.minios.ocremote.domain.model.InterfaceColors
import dev.minios.ocremote.domain.model.WebOpeningPreference
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

internal enum class CustomThemeSaveState { Idle, Saving, Saved, Failed }

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val settingsRepository: SettingsRepository,
    syncRepository: SyncRepository,
) : ViewModel() {
    val webOpeningPreference = settingsRepository.webOpeningPreference.stateIn(
        viewModelScope, SharingStarted.WhileSubscribed(5000), WebOpeningPreference.ASK,
    )

    fun setWebOpeningPreference(preference: WebOpeningPreference, onResult: (Boolean) -> Unit) {
        viewModelScope.launch {
            try {
                settingsRepository.setWebOpeningPreference(preference)
                onResult(true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("SettingsViewModel", "Unable to save web opening preference", e)
                onResult(false)
            }
        }
    }

    val additionalApiFeatures = settingsRepository.additionalApiFeatures.stateIn(
        viewModelScope, SharingStarted.Eagerly, false,
    )
    fun setAdditionalApiFeatures(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setAdditionalApiFeatures(enabled) }
    }

    val sessionFeatures = settingsRepository.sessionFeatures.stateIn(
        viewModelScope, SharingStarted.WhileSubscribed(5000), dev.minios.ocremote.domain.model.SessionFeatures(),
    )
    fun setFavoritesEnabled(enabled: Boolean) { viewModelScope.launch { settingsRepository.setFavoritesEnabled(enabled) } }
    fun setCategoriesEnabled(enabled: Boolean) { viewModelScope.launch { settingsRepository.setCategoriesEnabled(enabled) } }
    fun setTabsEnabled(enabled: Boolean) { viewModelScope.launch { settingsRepository.setTabsEnabled(enabled) } }

    val syncState = syncRepository.state.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = SyncState(),
    )
    
    val appLanguage = settingsRepository.appLanguage.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = ""
    )

    val appTheme = settingsRepository.appTheme.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = "system"
    )

    val dynamicColor = settingsRepository.dynamicColor.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = SettingsRepository.DEFAULT_DYNAMIC_COLOR,
    )

    val interfaceColors = settingsRepository.interfaceColors.stateIn(
        viewModelScope, SharingStarted.WhileSubscribed(5000), InterfaceColors(),
    )

    val savedCustomTheme = settingsRepository.savedCustomTheme.stateIn(
        viewModelScope, SharingStarted.WhileSubscribed(5000), null,
    )

    private val _customThemeSaveState = MutableStateFlow(CustomThemeSaveState.Idle)
    internal val customThemeSaveState = _customThemeSaveState.asStateFlow()

    internal fun clearCustomThemeSaveState() {
        if (_customThemeSaveState.value != CustomThemeSaveState.Saving) {
            _customThemeSaveState.value = CustomThemeSaveState.Idle
        }
    }

    internal fun saveCustomTheme(theme: CustomTheme, replaceWallpaper: Boolean) {
        if (_customThemeSaveState.value == CustomThemeSaveState.Saving) return
        _customThemeSaveState.value = CustomThemeSaveState.Saving
        viewModelScope.launch {
            try {
                settingsRepository.saveCustomTheme(theme, replaceWallpaper)
                _customThemeSaveState.value = CustomThemeSaveState.Saved
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("SettingsViewModel", "Unable to save custom theme", e)
                _customThemeSaveState.value = CustomThemeSaveState.Failed
            }
        }
    }

    fun setInterfaceColors(palette: AppPalette, accentColor: AppAccentColor, onFailure: () -> Unit) {
        viewModelScope.launch {
            try {
                settingsRepository.setInterfaceColors(palette, accentColor)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("SettingsViewModel", "Unable to save interface colors", e)
                onFailure()
            }
        }
    }

    val chatFontSize = settingsRepository.chatFontSize.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = "medium"
    )

    val notificationsEnabled = settingsRepository.notificationsEnabled.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = true
    )

    val backgroundDelivery = settingsRepository.backgroundDelivery.stateIn(
        viewModelScope, SharingStarted.WhileSubscribed(5000), BackgroundDelivery.AUTO,
    )

    fun setBackgroundDelivery(mode: BackgroundDelivery) {
        viewModelScope.launch { settingsRepository.setBackgroundDelivery(mode) }
    }

    val initialMessageCount = settingsRepository.initialMessageCount.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = 50
    )

    val messageHistoryResponseLimitMb = settingsRepository.messageHistoryResponseLimitMb.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = 24,
    )

    val recentDirectoryCount = settingsRepository.recentDirectoryCount.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = 20,
    )

    val codeWordWrap = settingsRepository.codeWordWrap.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = false
    )

    val confirmBeforeSend = settingsRepository.confirmBeforeSend.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = false
    )

    val dictationToggleMode = settingsRepository.dictationToggleMode.stateIn(
        viewModelScope, SharingStarted.WhileSubscribed(5000), false,
    )

    fun setDictationToggleMode(enabled: Boolean) {
        viewModelScope.launch {
            try {
                settingsRepository.setDictationToggleMode(enabled)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("SettingsViewModel", "Unable to save dictation input preference", e)
            }
        }
    }

    val amoledDark = settingsRepository.amoledDark.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = false
    )

    val compactMessages = settingsRepository.compactMessages.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = false
    )

    val collapseTools = settingsRepository.collapseTools.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = false
    )

    val hideToolDetails = settingsRepository.hideToolDetails.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = false,
    )

    val expandReasoning = settingsRepository.expandReasoning.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = false,
    )

    val showTurnDividers = settingsRepository.showTurnDividers.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = true,
    )

    val hapticFeedback = settingsRepository.hapticFeedback.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = true
    )

    val hapticDurationMillis = settingsRepository.hapticDurationMillis.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = 30,
    )

    val hapticAmplitude = settingsRepository.hapticAmplitude.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = 160,
    )

    val reconnectMode = settingsRepository.reconnectMode.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = "normal"
    )

    val backgroundWakeLock = settingsRepository.backgroundWakeLock.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = true,
    )

    val keepScreenOn = settingsRepository.keepScreenOn.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = false
    )

    val compressImageAttachments = settingsRepository.compressImageAttachments.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = true
    )

    val imageAttachmentMaxLongSide = settingsRepository.imageAttachmentMaxLongSide.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = 1440
    )

    val imageAttachmentWebpQuality = settingsRepository.imageAttachmentWebpQuality.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = 60
    )

    val localServerChannel = settingsRepository.localServerChannel.stateIn(
        viewModelScope, SharingStarted.WhileSubscribed(5000), dev.minios.ocremote.domain.model.LocalServerChannel.V1,
    )

    fun setLocalServerChannel(channel: dev.minios.ocremote.domain.model.LocalServerChannel) {
        viewModelScope.launch { settingsRepository.setLocalServerChannel(channel) }
    }

    val showLocalRuntime = settingsRepository.showLocalRuntime.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = true
    )

    val silentNotifications = settingsRepository.silentNotifications.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = false
    )

    val terminalFontSize = settingsRepository.terminalFontSize.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = 13f
    )

    val showTerminalPanelHint = settingsRepository.showTerminalPanelHint.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = true,
    )

    val localProxyEnabled = settingsRepository.localProxyEnabled.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = false,
    )

    val localProxyUrl = settingsRepository.localProxyUrl.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = "",
    )

    val localProxyNoProxy = settingsRepository.localProxyNoProxy.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = LocalServerManager.DEFAULT_NO_PROXY_LIST,
    )

    val localServerAllowLan = settingsRepository.localServerAllowLan.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = false,
    )

    val localServerUsername = settingsRepository.localServerUsername.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = "",
    )

    val localServerPassword = settingsRepository.localServerPassword.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = "",
    )

    val localServerRunInBackground = settingsRepository.localServerRunInBackground.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = true,
    )

    val localServerAutoStart = settingsRepository.localServerAutoStart.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = false,
    )

    val localServerStartupTimeoutSec = settingsRepository.localServerStartupTimeoutSec.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = 30,
    )

    fun setLanguage(languageCode: String) {
        viewModelScope.launch {
            settingsRepository.setAppLanguage(languageCode)
        }
    }

    fun setTheme(theme: String) {
        viewModelScope.launch {
            settingsRepository.setAppTheme(theme)
        }
    }

    fun setDynamicColor(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setDynamicColor(enabled)
        }
    }

    fun setChatFontSize(size: String) {
        viewModelScope.launch {
            settingsRepository.setChatFontSize(size)
        }
    }

    fun setNotificationsEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setNotificationsEnabled(enabled)
        }
    }

    fun setInitialMessageCount(count: Int) {
        viewModelScope.launch {
            settingsRepository.setInitialMessageCount(count)
        }
    }

    fun setMessageHistoryResponseLimitMb(limitMb: Int) {
        viewModelScope.launch {
            settingsRepository.setMessageHistoryResponseLimitMb(limitMb)
        }
    }

    fun setRecentDirectoryCount(count: Int) {
        viewModelScope.launch {
            settingsRepository.setRecentDirectoryCount(count)
        }
    }

    fun setCodeWordWrap(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setCodeWordWrap(enabled)
        }
    }

    fun setConfirmBeforeSend(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setConfirmBeforeSend(enabled)
        }
    }

    fun setAmoledDark(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setAmoledDark(enabled)
        }
    }

    fun setCompactMessages(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setCompactMessages(enabled)
        }
    }

    fun setCollapseTools(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setCollapseTools(enabled)
        }
    }

    fun setHideToolDetails(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setHideToolDetails(enabled)
        }
    }

    fun setExpandReasoning(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setExpandReasoning(enabled) }
    }

    fun setShowTurnDividers(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setShowTurnDividers(enabled) }
    }

    fun setHapticFeedback(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setHapticFeedback(enabled)
        }
    }

    fun setHapticPattern(durationMillis: Int, amplitude: Int) {
        viewModelScope.launch {
            settingsRepository.setHapticPattern(durationMillis, amplitude)
        }
    }

    fun setReconnectMode(mode: String) {
        viewModelScope.launch {
            settingsRepository.setReconnectMode(mode)
        }
    }

    fun setBackgroundWakeLock(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setBackgroundWakeLock(enabled)
        }
    }

    fun setKeepScreenOn(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setKeepScreenOn(enabled)
        }
    }

    val readingAutoHide = settingsRepository.readingAutoHide.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)
    val readingHideStatus = settingsRepository.readingHideStatus.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)
    val readingHideNavigation = settingsRepository.readingHideNavigation.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)
    fun setReadingAutoHide(enabled: Boolean) { viewModelScope.launch { settingsRepository.setReadingAutoHide(enabled) } }
    fun setReadingHideStatus(enabled: Boolean) { viewModelScope.launch { settingsRepository.setReadingHideStatus(enabled) } }
    fun setReadingHideNavigation(enabled: Boolean) { viewModelScope.launch { settingsRepository.setReadingHideNavigation(enabled) } }

    fun setSilentNotifications(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setSilentNotifications(enabled)
        }
    }

    fun setCompressImageAttachments(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setCompressImageAttachments(enabled)
        }
    }

    fun setImageAttachmentMaxLongSide(px: Int) {
        viewModelScope.launch {
            settingsRepository.setImageAttachmentMaxLongSide(px)
        }
    }

    fun setImageAttachmentWebpQuality(quality: Int) {
        viewModelScope.launch {
            settingsRepository.setImageAttachmentWebpQuality(quality)
        }
    }

    fun setShowLocalRuntime(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setShowLocalRuntime(enabled)
        }
    }

    fun setTerminalFontSize(size: Float) {
        viewModelScope.launch {
            settingsRepository.setTerminalFontSize(size)
        }
    }

    fun setShowTerminalPanelHint(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setShowTerminalPanelHint(enabled)
        }
    }

    fun setLocalProxyEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setLocalProxyEnabled(enabled)
        }
    }

    fun setLocalProxyUrl(url: String) {
        viewModelScope.launch {
            settingsRepository.setLocalProxyUrl(url)
        }
    }

    fun setLocalProxyNoProxy(value: String) {
        viewModelScope.launch {
            settingsRepository.setLocalProxyNoProxy(value)
        }
    }

    fun setLocalServerAllowLan(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setLocalServerAllowLan(enabled)
        }
    }

    fun setLocalServerUsername(value: String) {
        viewModelScope.launch {
            settingsRepository.setLocalServerUsername(value)
        }
    }

    fun setLocalServerPassword(value: String) {
        viewModelScope.launch {
            settingsRepository.setLocalServerPassword(value)
        }
    }

    fun setLocalServerRunInBackground(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setLocalServerRunInBackground(enabled)
            if (!enabled) {
                settingsRepository.setLocalServerAutoStart(false)
            }
        }
    }

    fun setLocalServerAutoStart(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setLocalServerAutoStart(enabled)
        }
    }

    fun setLocalServerStartupTimeoutSec(value: Int) {
        viewModelScope.launch {
            settingsRepository.setLocalServerStartupTimeoutSec(value)
        }
    }
}
