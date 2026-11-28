package dev.minios.ocremote.ui.screens.server

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.data.repository.ServerEventStore
import dev.minios.ocremote.data.repository.ServerRepository
import dev.minios.ocremote.data.voice.VoiceCallRuntime
import dev.minios.ocremote.data.voice.VoicePreferences
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

/** Never let a retired call's matching launch accidentally borrow another call's overlay. */
internal fun sameActiveVoiceCall(
    expected: dev.minios.ocremote.data.voice.VoiceCallSnapshot,
    actual: dev.minios.ocremote.data.voice.VoiceCallSnapshot?,
): Boolean = actual?.id == expected.id && actual.launch == expected.launch &&
    actual.ownerCallId == expected.ownerCallId

/** Read-only projection for an in-app call overlay. The owner still controls audio and credentials. */
internal data class VoiceInAppPresentation(
    val state: StateFlow<VoiceUiState>,
    val audioLevels: StateFlow<dev.minios.ocremote.data.voice.VoiceAudioLevels>,
    val orbPlacement: VoiceOrbPlacement,
)

/** A retained UI entry, not a call or permission to use the microphone. */
internal data class VoiceIdleInAppPresentation(
    val id: String,
    val launch: VoiceSessionLaunch?,
    val presentation: VoiceInAppPresentation,
)

/** Process-only owner registry. Never persists keys, calls, recording intent or a "last session". */
@Singleton
class VoiceSessionOwners @Inject constructor(
    private val json: Json,
    private val connections: ServerConnectionStateRepository,
    @ApplicationContext private val context: Context,
    private val servers: ServerRepository,
    private val events: ServerEventStore,
    private val preferences: VoicePreferences,
    private val runtime: VoiceCallRuntime,
    private val appLocation: dev.minios.ocremote.data.voice.VoiceAppLocationHub,
    private val appTools: dev.minios.ocremote.data.voice.VoiceAppTools,
    private val proxy: dev.minios.ocremote.data.voice.VoiceProxyRepository? = null,
) {
    private class Entry(val owner: VoiceSessionOwner, var screens: Int = 0, var observation: Job? = null) {
        val presentationId = java.util.UUID.randomUUID().toString()
        var keepPresentation = false
    }
    private val entries = linkedMapOf<List<Any?>, Entry>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _idlePresentation = MutableStateFlow<VoiceIdleInAppPresentation?>(null)
    internal val idlePresentation = _idlePresentation.asStateFlow()
    internal val activeCall = runtime.state

    /** Borrow the existing configuration without changing its call or presentation lifetime. */
    internal fun settingsOwner(
        active: dev.minios.ocremote.data.voice.VoiceCallSnapshot?,
        idle: VoiceIdleInAppPresentation?,
    ): VoiceSessionOwner? = when {
        active != null -> if (!sameActiveVoiceCall(active, runtime.state.value)) null
            else entries.values.firstOrNull { it.owner.ownsCall(active) }?.owner
        idle != null && isCurrent(idle) -> entries.values.firstOrNull { it.presentationId == idle.id }?.owner
        else -> null
    }

    /** Opening/collapsing a panel retains only presentation. Settings alone never call this. */
    internal fun showPresentation(owner: VoiceSessionOwner) {
        val entry = entries.values.singleOrNull { it.owner === owner } ?: return
        for ((key, previous) in entries.toMap()) {
            if (previous === entry || !previous.keepPresentation) continue
            previous.keepPresentation = false
            if (previous.screens == 0 && !previous.owner.retainingCall) retire(key, previous)
        }
        entry.keepPresentation = true
        _idlePresentation.value = VoiceIdleInAppPresentation(entry.presentationId, owner.presentationLaunch,
            VoiceInAppPresentation(owner.controller.state, owner.controller.audioLevels, owner.overlayOrbPlacement))
    }

    internal fun isCurrent(presentation: VoiceIdleInAppPresentation): Boolean =
        _idlePresentation.value?.id == presentation.id && entries.values.any {
            it.presentationId == presentation.id && it.keepPresentation
        }

    internal fun dismissPresentation(owner: VoiceSessionOwner) {
        val match = entries.entries.singleOrNull { it.value.owner === owner } ?: return
        val entry = match.value
        entry.keepPresentation = false
        if (_idlePresentation.value?.id == entry.presentationId) _idlePresentation.value = null
        if (entry.screens == 0 && !owner.retainingCall) retire(match.key, entry)
    }

    private fun retire(key: List<Any?>, entry: Entry) {
        if (entries[key] !== entry) return
        entries.remove(key)
        if (_idlePresentation.value?.id == entry.presentationId) _idlePresentation.value = null
        entry.observation?.cancel()
        entry.owner.dispose()
    }

    /**
     * Get the already-running call's presentation without attaching another screen, recreating
     * the owner, or taking ownership of media. A stale call ID cannot borrow another owner's UI.
     */
    internal fun presentation(snapshot: dev.minios.ocremote.data.voice.VoiceCallSnapshot): VoiceInAppPresentation? {
        if (!sameActiveVoiceCall(snapshot, runtime.state.value)) return null
        return entries.values.firstOrNull { entry ->
            entry.owner.ownsCall(snapshot) && entry.owner.retainingCall
        }?.owner?.let { owner ->
            VoiceInAppPresentation(owner.controller.state, owner.controller.audioLevels, owner.overlayOrbPlacement)
        }
    }

    /** Same active FGS call as the notification controls; stale UI cannot affect a newer call. */
    internal fun toggleMute(snapshot: dev.minios.ocremote.data.voice.VoiceCallSnapshot): Boolean =
        sameActiveVoiceCall(snapshot, runtime.state.value) &&
            runtime.toggleMute(snapshot.id, expectedMuted = snapshot.status.muted)

    internal fun end(snapshot: dev.minios.ocremote.data.voice.VoiceCallSnapshot): Boolean =
        sameActiveVoiceCall(snapshot, runtime.state.value) && runtime.end(snapshot.id)

    internal fun attach(handle: SavedStateHandle): VoiceSessionOwner {
        val key = listOf("serverId", "sessionId", "directory", "workspaceId", "configurationRevision",
            "locationRevision", "launchProcess", "sessionCreatedAt", "sessionProjectId").map { handle.get<Any?>(it) }
        val entry = entries.getOrPut(key) {
            Entry(VoiceSessionOwner(json, connections, handle, context, servers, events, preferences,
                runtime, proxy, appLocation, appTools)).also { entry ->
                entry.observation = scope.launch {
                    combine(entry.owner.controller.state, runtime.state) { controller, call -> controller to call }.collect {
                        if (entry.screens == 0 && !entry.keepPresentation && !entry.owner.retainingCall && entries[key] === entry)
                            retire(key, entry)
                    }
                }
            }
        }
        entry.screens++
        return entry.owner
    }

    internal fun detach(owner: VoiceSessionOwner) {
        val match = entries.entries.singleOrNull { it.value.owner === owner } ?: return
        val entry = match.value
        entry.screens = (entry.screens - 1).coerceAtLeast(0)
        if (entry.screens == 0) {
            owner.foregroundStopped()
            if (!entry.keepPresentation && !owner.retainingCall) retire(match.key, entry)
        }
    }
}
