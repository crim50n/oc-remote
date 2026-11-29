package dev.minios.ocremote.ui.screens.server

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.data.repository.ServerEventStore
import dev.minios.ocremote.data.repository.ServerRepository
import dev.minios.ocremote.data.voice.VoiceAudioFocus
import dev.minios.ocremote.data.voice.VoiceTranscriptUpdate
import dev.minios.ocremote.data.voice.VoiceEngine
import dev.minios.ocremote.data.voice.VoiceWebRtc
import dev.minios.ocremote.data.voice.VoiceWebSocket
import dev.minios.ocremote.data.voice.VoiceCodingTarget
import dev.minios.ocremote.data.voice.VoiceCredentialSource
import dev.minios.ocremote.data.voice.VoiceDelegationProtocol
import dev.minios.ocremote.data.voice.VoiceDelegationFailure
import dev.minios.ocremote.data.voice.VoiceMediaAttachment
import dev.minios.ocremote.data.voice.VoiceMediaCoordinator
import dev.minios.ocremote.data.voice.V2VoiceDelegationRepository
import dev.minios.ocremote.data.voice.VoiceModel
import dev.minios.ocremote.data.voice.VoiceModels
import dev.minios.ocremote.data.voice.VoiceFailure
import dev.minios.ocremote.data.voice.PhoneVoiceKeyStore
import dev.minios.ocremote.data.voice.VoicePreferences
import dev.minios.ocremote.data.voice.VoicePreferenceSelection
import dev.minios.ocremote.data.voice.forCallStart
import dev.minios.ocremote.data.voice.OpenAiPhoneVoiceApi
import dev.minios.ocremote.data.voice.voiceSession
import dev.minios.ocremote.data.voice.voiceStage
import dev.minios.ocremote.data.voice.VoiceStage
import dev.minios.ocremote.data.voice.VoiceRejectionCapture
import dev.minios.ocremote.data.voice.VoiceMediaPlan
import dev.minios.ocremote.data.voice.VoiceRtcSignaling
import dev.minios.ocremote.data.voice.voiceMediaPlan
import dev.minios.ocremote.data.voice.voiceRealtimeRtcSession
import dev.minios.ocremote.data.voice.dispatch
import dev.minios.ocremote.data.voice.VoiceAssistantScope
import dev.minios.ocremote.data.voice.VoiceAssistantGrant
import dev.minios.ocremote.data.voice.VoiceEmbeddedToolLease
import dev.minios.ocremote.data.voice.VoiceLiveResponsesConfig
import dev.minios.ocremote.data.voice.VoiceAssistantProtocol
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray

internal class VoiceSessionOwner(
    private val json: Json,
    private val connections: ServerConnectionStateRepository,
    savedStateHandle: SavedStateHandle,
    private val context: Context,
    private val serverRepository: ServerRepository? = null,
    private val eventStore: ServerEventStore? = null,
    private val preferences: VoicePreferences = VoicePreferences(context),
    private val runtime: dev.minios.ocremote.data.voice.VoiceCallRuntime? = null,
    private val networkProxy: dev.minios.ocremote.data.voice.VoiceProxyRepository? = null,
    private val appLocation: dev.minios.ocremote.data.voice.VoiceAppLocationHub? = null,
    private val appTools: dev.minios.ocremote.data.voice.VoiceAppTools? = null,
) {
    private val viewModelScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    internal val overlayOrbPlacement = VoiceOrbPlacement()
    internal val transcriptOrbPlacement = VoiceOrbPlacement()
    @Volatile private var liveViewSnapshot: dev.minios.ocremote.data.voice.VoiceAppLocation? = null

    private fun voiceViewContext(): dev.minios.ocremote.data.voice.VoiceAppLocation? {
        val raw = appLocation?.state?.value ?: return null
        val grant = pendingGrant ?: voiceSetupGrant()
        val view = dev.minios.ocremote.data.voice.scopedVoiceAppLocation(raw, grant, true)
        return liveViewSnapshot?.takeIf { it.revision == view.revision }
            ?.let { dev.minios.ocremote.data.voice.scopedVoiceAppLocation(it, grant, true) } ?: view
    }

    private val launch = savedStateHandle.get<String>("sessionId")?.takeIf { it.isNotBlank() }?.let { session ->
        VoiceSessionLaunch(
            savedStateHandle.get<String>("serverId").orEmpty(), session,
            savedStateHandle.get<String>("directory").orEmpty(),
            savedStateHandle.get<String>("workspaceId")?.ifBlank { null },
            savedStateHandle.get<Long>("configurationRevision") ?: -1L,
            savedStateHandle.get<Long>("locationRevision") ?: -1L,
            savedStateHandle.get<String>("launchProcess").orEmpty(),
            savedStateHandle.get<Long>("sessionCreatedAt")?.takeIf { it >= 0 },
            savedStateHandle.get<String>("sessionProjectId")?.takeIf { it.isNotBlank() },
        )
    }
    internal val presentationLaunch get() = launch
    private var servers = emptyList<ServerConfig>()
    @Volatile private var mediaRevision = 0L
    private var refreshJob: Job? = null
    private var preferenceWrite: Job? = null
    private var catalogLoadedWithSavedKey = false
    private var pendingGrant: VoiceAssistantGrant? = null
    private val targetGuard = launch?.let(::VoiceSessionGuard)
    private var selection = VoicePreferenceSelection()
    private val _setup = MutableStateFlow(VoiceSetupState(launch = launch))
    val setup = _setup.asStateFlow()
    val connected = MutableStateFlow(true).asStateFlow()
    private val rejectionCapture = VoiceRejectionCapture({ context.noBackupFilesDir }, json)
    private val phoneApi = OpenAiPhoneVoiceApi(json, network = networkProxy)
    private val modelDiscovery = dev.minios.ocremote.data.voice.PhoneModelDiscovery(json, network = networkProxy)
    private val keyStore = PhoneVoiceKeyStore(context)
    private val phone = VoicePhoneAccess(viewModelScope, keyStore::read, keyStore::save, keyStore::delete, ::invalidateRoute)
    val phoneState = phone.state
    private val coding = V2VoiceDelegationRepository(json, connections::connectionSnapshot)
    private val delegationProtocol = VoiceDelegationProtocol(json)
    private val media = VoiceMediaCoordinator(viewModelScope, coding, delegationProtocol)
    val controller: VoiceController = VoiceController(viewModelScope,
        models = { current ->
            val stored = keyStore.read()
            if (stored !is dev.minios.ocremote.data.voice.PhoneVoiceKeyRead.Available)
                VoiceModels(emptyList())
            else stored.key.use { key ->
                val catalog = modelDiscovery.list(key, current = current)
                val supported = catalog.filter { dev.minios.ocremote.data.voice.supportedLivePhoneModel(it.id) }
                    .map { VoiceModel(it.id, "openai", listOf("webrtc"), true,
                        dev.minios.ocremote.data.voice.VoiceCatalogOrigin.IMPLEMENTED_PHONE_ROUTE) }
                if (current()) catalogLoadedWithSavedKey = true
                VoiceModels(supported, default = supported.firstOrNull { it.model == "gpt-live-1.1" }?.model)
            }
        },
        call = { model, transport, instructions, speaker, current, ready, transcript ->
            runIndependentMedia(model, transport, instructions, speaker, current, ready, transcript)
        },
        connected = { true },
        revision = { mediaRevision })
    private val initialization = setupInitialization()
    private val settingsInitialization = setupInitialization()

    private fun setupInitialization() = VoiceForegroundInitialization(viewModelScope,
        awaitReady = {
            setup.first { it.preferencesLoaded }
            controller.state.first { it.phase == VoicePhase.IDLE }
        },
        initialize = {
            if (!controller.hasPendingPermissionRequest()) {
                if (!phone.state.value.busy) phone.inspect(useSaved = true)
                if (!controller.state.value.visible) controller.open()
                else if (!controller.state.value.loaded) controller.refresh()
            }
        })

    fun open() = initialization.open()
    // A settings-only attachment may borrow an owner while the call panel is still mounted.
    // Releasing it must not call foregroundStopped(), which also cancels pending Start/text.
    fun openSettings() = settingsInitialization.open()
    fun closeSettings() = settingsInitialization.close()
    fun startSettings() = settingsInitialization.start()
    fun stopSettings() = settingsInitialization.stop()

    /** Only the independent page owner uses this; never reload a retained call/draft owner. */
    suspend fun reloadIdleSettings() {
        setup.first { it.preferencesLoaded }
        controller.state.first { it.phase == VoicePhase.IDLE }
        if (!canEditCallSetup() || _setup.value.targetLoading) return
        val original = selection
        try {
            preferenceWrite?.join()
            val saved = preferences.read()
            if (!canEditCallSetup() || _setup.value.targetLoading || selection != original) return
            if (saved.phoneModel != original.phoneModel) {
                controller.credentialSource(VoiceCredentialSource.PHONE_OPENAI_KEY, saved.phoneModel)
            }
            selection = saved
            _setup.update { it.copy(preferredModel = saved.phoneModel, voiceOptions = saved.options, preferenceError = false) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("Voice", "Unable to refresh voice preferences", e)
            _setup.update { it.copy(preferenceError = true) }
        }
    }

    fun close() {
        initialization.close()
        foregroundStopped()
        if (!admittedCall()) controller.close()
    }

    internal fun prepareMinimize() {
        // Preserve the painted panel until it shrinks, but don't leave a permission-gated
        // or not-yet-admitted start alive during that visual delay.
        if (!admittedCall() && (controller.hasPendingPermissionRequest() ||
                !controller.state.value.isPreCall)) foregroundStopped()
    }

    fun foregroundStopped() {
        initialization.stop()
        refreshJob?.cancel()
        controller.cancelStartText()
        // Only service-admitted calls survive screen detachment. A pending Start is canceled.
        if (!admittedCall()) {
            catalogLoadedWithSavedKey = false
            controller.stop()
            phone.close()
        }
        _setup.update { it.copy(targetLoading = false) }
    }
    fun foregroundStarted() {
        initialization.start()
    }
    private fun admittedCall(): Boolean {
        val active = runtime?.state?.value ?: return false
        return ownsCall(active) && runtime.isAdmitted(active.id)
    }

    internal fun ownsCall(call: dev.minios.ocremote.data.voice.VoiceCallSnapshot): Boolean =
        call.launch == launch && call.ownerCallId != null &&
            call.ownerCallId == controller.activeCallIdentity()?.id
    fun useKey(input: CharArray) = phone.submit(input)
    fun deleteKey() = phone.remove()

    suspend fun loadProxy(): dev.minios.ocremote.data.voice.VoiceProxyConfiguration =
        networkProxy?.snapshot() ?: dev.minios.ocremote.data.voice.VoiceProxyConfiguration()

    suspend fun saveProxy(config: dev.minios.ocremote.data.voice.VoiceProxyConfiguration): Boolean {
        if (runtime?.state?.value != null ||
            controller.state.value.phase != VoicePhase.IDLE || _setup.value.targetLoading) return false
        return try {
            requireNotNull(networkProxy).save(config)
            true
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { Log.e("Voice", "Unable to save provider proxy settings"); false }
    }

    fun canStart(): Boolean {
        val state = controller.state.value
        return modelReady() && VoiceEngine.of(state.selected.orEmpty()) == VoiceEngine.LIVE &&
            state.capabilities.delegation && state.copy(executionRequested = false).canStart
    }

    fun selectModel(model: String) {
        if (!_setup.value.preferencesLoaded || _setup.value.targetLoading ||
            controller.state.value.phase !in setOf(VoicePhase.IDLE, VoicePhase.LOADING)) return
        controller.select(model)
        if (controller.state.value.selected != model) return
        selection = selection.copy(phoneModel = model)
        _setup.update { it.copy(preferredModel = model) }
        persistPreference { preferences.model(model) }
    }

    fun selectVoice(voice: String) {
        if (dev.minios.ocremote.data.voice.VoiceOptions.supportsVoice(voice))
            updateVoiceOptions(selection.options.copy(voice = voice))
    }

    fun standbyEnabled(enabled: Boolean) = updateVoiceOptions(selection.options.copy(standbyEnabled = enabled))

    private fun updateVoiceOptions(options: dev.minios.ocremote.data.voice.VoiceOptions) {
        if (!_setup.value.preferencesLoaded || _setup.value.targetLoading || !controller.voiceOptionsChanged()) return
        selection = selection.copy(options = options)
        _setup.update { it.copy(voiceOptions = options) }
        persistPreference { preferences.options(options) }
    }

    fun changeSetup() {
        if (!canEditCallSetup()) return
        _setup.update { it.copy(editing = true, targetLoading = false) }
    }

    fun canEditCallSetup() =
        controller.state.value.phase == VoicePhase.IDLE && !controller.hasPendingPermissionRequest()

    fun finishSetup(onFinished: () -> Unit = {}) {
        if (!voiceCanFinishSetup(_setup.value, controller.state.value, phone.state.value)) return
        val model = controller.state.value.selected
        _setup.update { it.copy(targetLoading = true) }
        viewModelScope.launch {
            try {
                preferenceWrite?.join()
                if (model != null) preferences.model(model)
                preferences.options(selection.options)
                selection = selection.copy(phoneModel = model)
                _setup.update { it.copy(editing = false, preferredModel = model, preferenceError = false) }
                onFinished()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                Log.e("Voice", "Unable to save voice preferences", e)
                _setup.update { it.copy(preferenceError = true) }
            } finally { _setup.update { it.copy(targetLoading = false) } }
        }
    }

    /** Wait for pending edits without rewriting the page's snapshot on navigation. */
    suspend fun finishSettings(): Boolean {
        val setup = _setup.value
        val state = controller.state.value
        val catalogDefault = state.selected?.takeIf {
            setup.preferredModel == null && canEditCallSetup() && voiceCanFinishSetup(setup, state, phone.state.value)
        }
        val pendingWrite = preferenceWrite?.takeIf { it.isActive }
        if (catalogDefault == null && pendingWrite == null) return true
        _setup.update { it.copy(targetLoading = true) }
        return try {
            pendingWrite?.join()
            if (_setup.value.preferenceError) return false
            if (catalogDefault != null && preferences.modelIfUnset(catalogDefault) == catalogDefault) {
                selection = selection.copy(phoneModel = catalogDefault)
                _setup.update { it.copy(preferredModel = catalogDefault, preferenceError = false) }
            }
            true
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            Log.e("Voice", "Unable to save initial voice model", e)
            _setup.update { it.copy(preferenceError = true) }
            false
        } finally {
            _setup.update { it.copy(targetLoading = false) }
        }
    }

    fun end() {
        controller.stop()
        _setup.update { it.copy(targetLoading = false) }
    }

    /** Start authorizes the application assistant; tool targets are resolved per request. */
    fun requestStart(sendDraft: Boolean, onPermission: (Long) -> Unit) {
        if (setup.value.targetLoading || !canStart() || controller.hasPendingPermissionRequest()) return
        pendingGrant = voiceSetupGrant()
        controller.executionTarget(null)
        controller.permissionRequest(sendDraft)?.let(onPermission)
    }

    fun permissionResult(token: Long, granted: Boolean) {
        if (pendingGrant != voiceSetupGrant()) controller.stop()
        else controller.permissionResult(token, granted)
    }

    fun modelReady(): Boolean = setup.value.preferencesLoaded && controller.state.value.let { state ->
        state.loaded && state.selected != null &&
            (setup.value.preferredModel == null || setup.value.preferredModel == state.selected)
    }

    /** Return only to the calling session, never create a replacement chat or substitute another target. */
    fun requestSession(): Pair<String, String>? {
        val picked = launch ?: return null
        if (currentTargetProblem() != null) return null
        return picked.serverId to picked.sessionId
    }

    fun requestSessionLaunch(): VoiceSessionLaunch? = launch?.takeIf { requestSession() != null }

    private fun originalSessionAvailable(): Boolean {
        val picked = launch ?: return false
        // An empty reconnect cache is not evidence that the original session was deleted.
        if (eventStore?.forServer(picked.serverId)?.sessions?.value
                ?.none { it.id == picked.sessionId } != false) return false
        return currentTargetProblem() == null
    }

    private fun currentTargetProblem(): VoiceCodingProblem? {
        val picked = launch ?: return null
        val server = servers.singleOrNull { it.id == picked.serverId } ?: return VoiceCodingProblem.UNAVAILABLE
        if (servers.none { it.id == server.id && it.connection() == server.connection() })
            return targetGuard?.retire(VoiceCodingProblem.CHANGED)
        val snapshot = connections.connectionSnapshot(server.id, server.connection())
        if (!snapshot.matchesConfiguration) return targetGuard?.retire(VoiceCodingProblem.CHANGED)
        if (!snapshot.connected) return VoiceCodingProblem.UNAVAILABLE
        val reducer = eventStore?.forServer(picked.serverId) ?: return VoiceCodingProblem.UNAVAILABLE
        return targetGuard?.check(reducer.sessions.value.map { it.copy(serverId = picked.serverId) },
            snapshot.configurationRevision, reducer.sessionLocationRevisions.value[picked.sessionId] ?: 0L)
    }

    private fun persistPreference(write: suspend () -> Unit) {
        val previous = preferenceWrite
        preferenceWrite = viewModelScope.launch {
            previous?.join()
            try { write(); _setup.update { it.copy(preferenceError = false) } }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                Log.e("Voice", "Unable to save voice preferences", e)
                _setup.update { it.copy(preferenceError = true) }
            }
        }
    }

    private fun invalidateRoute() {
        pendingGrant = null
        catalogLoadedWithSavedKey = false
        controller.stop()
        mediaRevision++
        controller.environmentChanged()
        refreshAfterChange()
    }
    private fun refreshAfterChange() {
        refreshJob?.cancel()
        if (!initialization.opened && !settingsInitialization.opened) return
        refreshJob = viewModelScope.launch {
            setup.first { it.preferencesLoaded }
            controller.state.first { it.phase == VoicePhase.IDLE }
            if ((initialization.opened || settingsInitialization.opened) &&
                controller.state.value.visible && !controller.hasPendingPermissionRequest()) controller.refresh()
        }
    }

    private suspend fun runPhoneMedia(
        model: VoiceModel, transport: String, instructions: String, speaker: Boolean,
        current: () -> Boolean, ready: () -> Unit, transcript: (VoiceTranscriptUpdate) -> Unit, attachment: VoiceMediaAttachment?,
        options: dev.minios.ocremote.data.voice.VoiceOptions,
        capturedAudioKey: dev.minios.ocremote.data.voice.PhoneVoiceKey? = null,
        backgroundNotices: kotlinx.coroutines.flow.Flow<dev.minios.ocremote.data.voice.VoiceBackgroundTaskNotice>? = null,
    ) {
        if (!current()) throw CancellationException("Voice configuration changed")
        val identity = controller.activeCallIdentity()
        val callGrant = requireNotNull(pendingGrant)
        val audioSamples = kotlinx.coroutines.flow.MutableStateFlow(dev.minios.ocremote.data.voice.VoiceAudioLevels())
        val visualActivity: (dev.minios.ocremote.data.voice.VoiceAudioLevels) -> Unit = { levels ->
            if (current()) audioSamples.value = levels
        }
        var activityJob: Job? = null
        var meterJob: Job? = null
        var viewContextJob: Job? = null
        var backgroundNoticeJob: Job? = null
        val plan = voiceMediaPlan(VoiceCredentialSource.PHONE_OPENAI_KEY, model.model, transport)
        val privateEvidence = rejectionCapture.start()
        val audioKey = voiceStage(VoiceStage.CREDENTIAL) {
            capturedAudioKey ?: phone.acquireForMedia(current)
        }
        var lease: VoiceAudioFocus? = null
        var mediaTicket: dev.minios.ocremote.data.voice.VoiceTicket? = null
        try {
            if (identity != null) {
                // Main-owned conflated telemetry: no per-sample jobs or stale writes after End.
                meterJob = viewModelScope.launch {
                    audioSamples.collect { if (current()) controller.audioLevels(identity, it) }
                }
                if (attachment != null) activityJob = viewModelScope.launch {
                    attachment.working.collect { if (current()) controller.assistantWorking(identity, it) }
                }
            }
            val engine = requireNotNull(VoiceEngine.of(model.model))
            if (attachment != null && engine == VoiceEngine.LIVE && appLocation != null) {
                viewContextJob = viewModelScope.launch {
                    appLocation.state.collectLatest { observed ->
                        val location = dev.minios.ocremote.data.voice.scopedVoiceAppLocation(observed, callGrant,
                            callGrant.scope != VoiceAssistantScope.SESSION || currentTargetProblem() == null)
                        // A navigation supersedes the previous read. No HTTP mutation or
                        // UI-blocking lookup: verified history comes from the chat's API.
                        val snapshot = try {
                            withContext(Dispatchers.IO) {
                                appTools?.viewedContext(location, callGrant) ?: location
                            }
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            location // Optional passive context must never stop audio.
                        }
                        if (current()) {
                            val originalCurrent = callGrant.scope != VoiceAssistantScope.SESSION || currentTargetProblem() == null
                            val safeSnapshot = dev.minios.ocremote.data.voice.scopedVoiceAppLocation(snapshot, callGrant, originalCurrent)
                            val previous = liveViewSnapshot?.let {
                                dev.minios.ocremote.data.voice.scopedVoiceAppLocation(it, callGrant, originalCurrent)
                            }
                            val from = previous?.visibleSession ?: previous?.lastViewedSession
                            val to = safeSnapshot.visibleSession
                            val moved = from != null && to != null &&
                                (from.serverId != to.serverId || from.sessionId != to.sessionId)
                            val enriched = if (moved && previous?.recentHistoryLoaded == true)
                                safeSnapshot.copy(previousViewedSession = from,
                                    previousTail = previous.recentMessagesNewestFirst.take(2),
                                    navigationReason = "view_changed") else safeSnapshot
                            liveViewSnapshot = enriched
                            attachment.viewedSessionChanged(enriched)
                        }
                    }
                }
            }
            if (attachment != null && engine == VoiceEngine.LIVE && backgroundNotices != null) {
                backgroundNoticeJob = viewModelScope.launch {
                    backgroundNotices.collect { notice ->
                        if (current()) attachment.backgroundTaskNotice(notice)
                    }
                }
            }
            val base = voiceSession(engine, instructions, options).let {
                if (plan is VoiceMediaPlan.Rtc && plan.signaling == VoiceRtcSignaling.OPENAI_REALTIME)
                    voiceRealtimeRtcSession(it) else it
            }
            // Live carries native tools and dynamic app context in its embedded Responses configuration.
            val session = if (attachment != null && engine == VoiceEngine.LIVE)
                attachment.session(base)
            else base
            voiceStage(VoiceStage.AUDIO_FOCUS) {
                lease = VoiceAudioFocus(context, controller.audioRoutes, current) { controllerStop(current) }
                if (!current()) throw CancellationException("Voice configuration changed")
                requireNotNull(lease).acquire(speaker)
                requireNotNull(lease).awaitInitialRoute()
            }
            if (!current()) throw CancellationException("Voice configuration changed")
            plan.dispatch(
                rtc = { signaling -> VoiceWebRtc(context, json).run(engine, session,
                    { offer -> phoneApi.session(audioKey, model.model, session, transport, offer, current).also { mediaTicket = it } },
                    current, ready, transcript, attachment, controller.microphoneMuted, privateEvidence,
                    signaling = signaling, model = model.model, audioActivity = visualActivity,
                    inferenceState = { value -> if (current() && identity != null) controller.liveInferenceState(identity, value) }) },
                socket = {
                    val ticket = phoneApi.session(audioKey, model.model, session, transport, current = current).also { mediaTicket = it }
                    VoiceWebSocket(json, networkProxy).run(engine, model.model, session, ticket, current, ready, transcript,
                        attachment, controller.microphoneMuted,
                        playbackLimited = { if (current()) controller.playbackLimited() }, audioActivity = visualActivity)
                })
        } finally {
            withContext(NonCancellable) {
                try {
                    withContext(Dispatchers.Main.immediate) {
                        activityJob?.cancel(); meterJob?.cancel(); viewContextJob?.cancel()
                        liveViewSnapshot = null
                        backgroundNoticeJob?.cancel()
                        attachment?.close()
                        if (identity != null) {
                            controller.audioLevels(identity, dev.minios.ocremote.data.voice.VoiceAudioLevels())
                            controller.assistantWorking(identity, false)
                        }
                        // Release local audio immediately; remote closure may need a bounded retry.
                        lease?.close()
                    }
                } finally {
                    try { mediaTicket?.close() }
                    finally {
                        // The original API credential stays alive through the final hangup attempt.
                        audioKey.close()
                        phone.endCall()
                    }
                }
            }
        }
    }

    private fun controllerStop(current: () -> Boolean) { viewModelScope.launch { if (current()) controller.stop() } }

    /** App/server calls own their scope; a session is optional and never fabricated for routing. */
    private suspend fun runIndependentMedia(
        model: VoiceModel, transport: String, instructions: String, speaker: Boolean,
        current: () -> Boolean, ready: () -> Unit, transcript: (VoiceTranscriptUpdate) -> Unit,
    ): Unit = try {
        val identity = requireNotNull(controller.activeCallIdentity())
        val options = selection.options.forCallStart(sendDraft = controller.hasStartText(identity))
        val service = runtime ?: throw VoiceFailure(VoiceFailure.Reason.BACKGROUND_UNAVAILABLE)
        val grant = requireNotNull(pendingGrant)
        val picked = launch?.takeIf { grant.allowsSession(it.serverId, it.sessionId) }
        val defaultServer = picked?.serverId
        val originalServer = picked?.let { selected -> servers.singleOrNull { it.id == selected.serverId } }
        suspend fun resolveOriginal(): VoiceCodingTarget {
            val original = picked ?: throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.UNSUPPORTED)
            val server = originalServer ?: throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.TARGET_CHANGED)
            if (currentTargetProblem() != null)
                throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.TARGET_CHANGED)
            return coding.select(server.id, server.connection(), original.directory, original.sessionId).also {
                if (requireNotNull(targetGuard).checkSelected(it) != null)
                    throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.TARGET_CHANGED)
            }
        }
        val resolver: (suspend () -> VoiceCodingTarget)? = if (picked != null) ::resolveOriginal else null
        service.run(launch, controller.state.map {
            dev.minios.ocremote.data.voice.VoiceCallStatus(
                when (it.phase) {
                    VoicePhase.ACTIVE -> dev.minios.ocremote.data.voice.VoiceCallPhase.ACTIVE
                    VoicePhase.STOPPING -> dev.minios.ocremote.data.voice.VoiceCallPhase.STOPPING
                    else -> dev.minios.ocremote.data.voice.VoiceCallPhase.CONNECTING
                }, it.muted, standby = it.liveStandby)
        }, onEnd = controller::stop, onMute = { desired ->
            if (controller.state.value.muted != desired) controller.mute()
            controller.state.value.muted
        }, ownerCallId = identity.id) { serviceCurrent ->
            fun live() = serviceCurrent() && current()
            val tools = VoiceEmbeddedToolLease.open(
                target = null, repository = coding, json = json, current = ::live,
                resolveTarget = resolver, codingCurrent = { picked != null && currentTargetProblem() == null },
                appLocation = ::voiceViewContext, appTools = appTools,
                defaultServerId = defaultServer, callIdentity = identity, originalSessionId = picked?.sessionId,
                grant = grant, endCall = { if (live()) { controllerStop(::live); true } else false })
            try {
                val bound = media.attach(identity, null, VoiceEngine.LIVE, transport, ::live,
                    input = { event -> controller.executionResult(identity,
                        dev.minios.ocremote.data.voice.VoiceDelegationOutcome.NeedsInput(event.requests)) },
                    end = { controllerStop(::live) },
                    embeddedResponses = VoiceLiveResponsesConfig(
                        instructions = tools::instructions, tools = JsonArray(VoiceAssistantProtocol.tools),
                        execute = tools::execute),
                    resolveTarget = resolver?.let { resolve ->
                        suspend { resolve().also { coding.preflight(it, requireIdle = false) } }
                    }, codingCurrent = { picked != null && currentTargetProblem() == null },
                    textResult = { result -> viewModelScope.launch { controller.textResult(identity, result) } },
                    backendModelLabel = "GPT-6.1-Sol",
                    backendAnswer = { answer -> controller.backendAnswer(identity, answer) })
                runPhoneMedia(model, transport, instructions, speaker, ::live, ready, transcript, bound, options,
                    backgroundNotices = tools.backgroundNotices)
            } finally { media.close(); tools.close() }
        }
    } catch (error: dev.minios.ocremote.data.voice.VoiceCallStartFailure) {
        throw VoiceFailure(if (error.reason ==
            dev.minios.ocremote.data.voice.VoiceCallStartFailure.Reason.NOTIFICATION_UNAVAILABLE)
            VoiceFailure.Reason.NOTIFICATIONS_REQUIRED else VoiceFailure.Reason.BACKGROUND_UNAVAILABLE)
    }

    init {
        controller.textSender = { identity, id, text -> media.submitText(identity, id, text) }
        controller.onStartTextSubmitted = { identity ->
            // Show the just-submitted prompt even if Compose never drew the CONNECTING state.
            transcriptOrbPlacement.bind(identity.id)
            transcriptOrbPlacement.reveal.floatValue = 1f
        }
        networkProxy?.let { proxy ->
            viewModelScope.launch { proxy.inspect() }
            runtime?.let { calls -> viewModelScope.launch {
                calls.state.collect { call -> _setup.update { it.copy(proxyEditable = call == null) } }
            } }
            viewModelScope.launch { proxy.state.collect { status -> _setup.update { it.copy(proxy = status) } } }
        }
        // Entry context never narrows the assistant's application-wide authorization.
        controller.executionMode(false)
        viewModelScope.launch {
            try {
                selection = preferences.read()
                controller.credentialSource(VoiceCredentialSource.PHONE_OPENAI_KEY, selection.phoneModel)
                _setup.update { it.copy(preferredModel = selection.phoneModel, voiceOptions = selection.options, preferencesLoaded = true) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                Log.e("Voice", "Unable to read voice preferences", e)
                _setup.update { it.copy(preferencesLoaded = true, preferenceError = true) }
            }
        }
        viewModelScope.launch {
            var lastReady: Boolean? = null
            phone.state.collect { state ->
                controller.credentialReady(state.ready)
                // A saved-key GET and key inspection run independently. Readiness also
                // toggles during re-inspection; it is not another catalog request if this
                // foreground already loaded one with the key.
                if (state.ready && lastReady != true && !catalogLoadedWithSavedKey &&
                    controller.state.value.phase == VoicePhase.IDLE) controller.refresh()
                lastReady = state.ready
            }
        }
        viewModelScope.launch { media.state.collect { state ->
            state.requests.lastOrNull { it.outcome != null }?.let { controller.executionResult(it.call, requireNotNull(it.outcome)) }
        } }
        serverRepository?.let { repository ->
            viewModelScope.launch { repository.observedServers.collect { values ->
                servers = values
                _setup.update { it.copy(mediaServerName = launch?.let { selected ->
                    values.singleOrNull { server -> server.id == selected.serverId }?.voiceName()
                }) }
            } }
        }
        viewModelScope.launch {
            while (isActive) {
                controller.environmentChanged()
                val originalSession = launch?.let { picked ->
                    eventStore?.forServer(picked.serverId)?.sessions?.value
                        ?.singleOrNull { it.id == picked.sessionId }
                }
                _setup.update { it.copy(sessionTitle = originalSession?.title,
                    sessionNavigationAvailable = originalSessionAvailable()) }
                delay(200)
            }
        }
    }

    fun dispose() {
        controller.stop(); initialization.close(); settingsInitialization.close(); refreshJob?.cancel(); phone.close()
        media.close(); coding.close(); phoneApi.close(); modelDiscovery.close()
        viewModelScope.cancel()
    }

    val retainingCall: Boolean get() = runtime?.state?.value?.let(::ownsCall) == true ||
        controller.state.value.phase in setOf(
            VoicePhase.CONNECTING, VoicePhase.ACTIVE, VoicePhase.STOPPING)
}

private fun ServerConfig.connection() = ServerConnection.from(url, username, password)
private fun ServerConfig.voiceName() = name?.takeIf { it.isNotBlank() } ?: host
