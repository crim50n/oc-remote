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
    private class Entry(val owner: VoiceSessionOwner, var screens: Int = 0, var observation: Job? = null)
    private val entries = linkedMapOf<List<Any?>, Entry>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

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
                        if (entry.screens == 0 && !entry.owner.retainingCall && entries[key] === entry) {
                            entries.remove(key)
                            entry.owner.dispose()
                            this.cancel()
                        }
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
            if (!owner.retainingCall) {
                entries.remove(match.key)
                entry.observation?.cancel()
                owner.dispose()
            }
        }
    }
}
