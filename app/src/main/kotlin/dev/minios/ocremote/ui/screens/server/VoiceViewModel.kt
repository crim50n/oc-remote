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
import dev.minios.ocremote.data.voice.VoiceCredentialSource
import dev.minios.ocremote.data.voice.VoicePreferences
import dev.minios.ocremote.data.voice.VoiceReasoningSelection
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
    val reasoningPhoneState = owner.reasoningPhoneState
    fun setShowVoiceBackendAnswers(enabled: Boolean) {
        viewModelScope.launch { settings?.setShowVoiceBackendAnswers(enabled) }
    }
    fun open() = owner.open()
    fun close() = owner.close()
    fun foregroundStarted() = owner.foregroundStarted()
    fun foregroundStopped() = owner.foregroundStopped()
    fun source(value: VoiceCredentialSource) = owner.source(value)
    fun scope(value: dev.minios.ocremote.data.voice.VoiceAssistantScope) = owner.scope(value)
    fun scopeServer(id: String) = owner.scopeServer(id)
    fun scopeDirectory(directory: String) = owner.scopeDirectory(directory)
    fun refreshProjects() = owner.refreshProjects()
    fun canStart() = owner.canStart()
    fun selectModel(model: String) = owner.selectModel(model)
    fun useKey(input: CharArray) = owner.useKey(input)
    fun deleteKey() = owner.deleteKey()
    fun reasoning(value: VoiceReasoningSelection) = owner.reasoning(value)
    fun useReasoningKey(input: CharArray) = owner.useReasoningKey(input)
    fun deleteReasoningKey() = owner.deleteReasoningKey()
    fun refreshReasoningModels() = owner.refreshReasoningModels()
    suspend fun loadProxy() = owner.loadProxy()
    suspend fun saveProxy(config: dev.minios.ocremote.data.voice.VoiceProxyConfiguration) = owner.saveProxy(config)
    fun subscriptionSignIn(key: String?) = owner.subscriptionSignIn(key)
    fun subscriptionCancelSignIn() = owner.subscriptionCancelSignIn()
    fun subscriptionSignOut(key: String) = owner.subscriptionSignOut(key)
    fun subscriptionWelcomeDismissed(key: String) = owner.subscriptionWelcomeDismissed(key)
    fun changeSetup() = owner.changeSetup()
    fun finishSetup(onFinished: () -> Unit = {}) = owner.finishSetup(onFinished)
    fun end() = owner.end()
    fun requestStart(onPermission: (Long) -> Unit) = owner.requestStart(onPermission)
    fun permissionResult(token: Long, granted: Boolean) = owner.permissionResult(token, granted)
    fun notificationsDenied(token: Long) = owner.controller.notificationsDenied(token)
    fun modelReady() = owner.modelReady()
    fun requestSession() = owner.requestSession()
    fun requestSessionLaunch() = owner.requestSessionLaunch()
    override fun onCleared() {
        if (owners != null) owners.detach(owner) else owner.dispose()
    }
}
