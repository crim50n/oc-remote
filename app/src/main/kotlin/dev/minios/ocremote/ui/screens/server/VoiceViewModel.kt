package dev.minios.ocremote.ui.screens.server

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.data.repository.ServerEventStore
import dev.minios.ocremote.data.repository.ServerRepository
import dev.minios.ocremote.data.voice.VoiceCallSnapshot
import dev.minios.ocremote.data.voice.VoicePreferences
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import javax.inject.Inject

/** UI attachment only. Production call/controller/media/key lifetime belongs to the retained owner. */
@HiltViewModel
class VoiceViewModel @Inject constructor(
    json: Json,
    connections: ServerConnectionStateRepository,
    savedStateHandle: SavedStateHandle,
    @ApplicationContext context: Context,
    serverRepository: ServerRepository? = null,
    eventStore: ServerEventStore? = null,
    preferences: VoicePreferences = VoicePreferences(context),
    private val owners: VoiceSessionOwners? = null,
    private val settings: dev.minios.ocremote.data.repository.SettingsRepository? = null,
) : ViewModel() {
    private val owner = owners?.attach(savedStateHandle)
        ?: VoiceSessionOwner(json, connections, savedStateHandle, context, serverRepository, eventStore, preferences)
    val readingAutoHide = settings?.readingAutoHide ?: kotlinx.coroutines.flow.flowOf(true)
    val readingHideStatus = settings?.readingHideStatus ?: kotlinx.coroutines.flow.flowOf(true)
    val readingHideNavigation = settings?.readingHideNavigation ?: kotlinx.coroutines.flow.flowOf(false)
    val chatFontSize = settings?.chatFontSize ?: kotlinx.coroutines.flow.flowOf("medium")
    val compactMessages = settings?.compactMessages ?: kotlinx.coroutines.flow.flowOf(false)
    val showVoiceBackendAnswers = settings?.showVoiceBackendAnswers ?: kotlinx.coroutines.flow.flowOf(false)
    val setup = owner.setup
    val controller = owner.controller
    val connected = owner.connected
    val phoneState = owner.phoneState
    internal val transcriptOrbPlacement = owner.transcriptOrbPlacement
    internal val setupOwner get() = owner
    internal val settingsActiveCall get() = owners?.activeCall
    internal val settingsIdlePresentation get() = owners?.idlePresentation
    internal fun settingsOwner(active: VoiceCallSnapshot?, idle: VoiceIdleInAppPresentation?) =
        owners?.settingsOwner(active, idle) ?: owner
    fun setShowVoiceBackendAnswers(enabled: Boolean) {
        viewModelScope.launch { settings?.setShowVoiceBackendAnswers(enabled) }
    }
    fun open() {
        owners?.showPresentation(owner)
        owner.open()
    }
    fun collapsePresentation() {
        owners?.showPresentation(owner)
        owner.close()
    }

    internal fun prepareMinimize() {
        owners?.showPresentation(owner)
        owner.prepareMinimize()
    }

    internal val overlayOrbPlacement get() = owner.overlayOrbPlacement
    fun closePresentation() {
        owners?.dismissPresentation(owner)
        owner.close()
    }
    fun close() = owner.close()
    fun foregroundStarted() = owner.foregroundStarted()
    fun foregroundStopped() = owner.foregroundStopped()
    fun canStart() = owner.canStart()
    fun selectModel(model: String) = owner.selectModel(model)
    fun selectVoice(voice: String) = owner.selectVoice(voice)
    fun standbyEnabled(enabled: Boolean) = owner.standbyEnabled(enabled)
    fun useKey(input: CharArray) = owner.useKey(input)
    fun deleteKey() = owner.deleteKey()
    suspend fun loadProxy() = owner.loadProxy()
    suspend fun saveProxy(config: dev.minios.ocremote.data.voice.VoiceProxyConfiguration) = owner.saveProxy(config)
    internal fun canEditCallSetup() = owner.canEditCallSetup()
    fun changeSetup() = owner.changeSetup()
    fun finishSetup(onFinished: () -> Unit = {}) = owner.finishSetup(onFinished = onFinished)
    fun end() = owner.end()
    fun requestStart(onPermission: (Long) -> Unit) = owner.requestStart(sendDraft = false, onPermission = onPermission)
    internal fun requestStartWithText(onPermission: (Long) -> Unit) =
        owner.requestStart(sendDraft = true, onPermission = onPermission)
    fun permissionResult(token: Long, granted: Boolean) = owner.permissionResult(token, granted)
    fun notificationsDenied(token: Long) = owner.controller.notificationsDenied(token)
    fun modelReady() = owner.modelReady()
    fun requestSession() = owner.requestSession()
    fun requestSessionLaunch() = owner.requestSessionLaunch()
    override fun onCleared() {
        if (owners != null) owners.detach(owner) else owner.dispose()
    }
}
