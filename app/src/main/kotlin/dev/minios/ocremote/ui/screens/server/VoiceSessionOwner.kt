package dev.minios.ocremote.ui.screens.server

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.data.repository.ServerEventStore
import dev.minios.ocremote.data.repository.ServerRepository
import dev.minios.ocremote.data.voice.VoiceApi
import dev.minios.ocremote.data.voice.VoiceAudioFocus
import dev.minios.ocremote.data.voice.VoiceTranscriptUpdate
import dev.minios.ocremote.data.voice.VoiceEngine
import dev.minios.ocremote.data.voice.VoiceWebRtc
import dev.minios.ocremote.data.voice.VoiceWebSocket
import dev.minios.ocremote.data.voice.VoiceCodingTarget
import dev.minios.ocremote.data.voice.VoiceCodingContext
import dev.minios.ocremote.data.voice.VoiceCredentialApi
import dev.minios.ocremote.data.voice.VoiceCredentialRoute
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
import dev.minios.ocremote.data.voice.OpenAiPhoneVoiceApi
import dev.minios.ocremote.data.voice.voiceSession
import dev.minios.ocremote.data.voice.voiceStage
import dev.minios.ocremote.data.voice.VoiceStage
import dev.minios.ocremote.data.voice.VoiceTrace
import dev.minios.ocremote.data.voice.VoiceRejectionCapture
import dev.minios.ocremote.data.voice.voiceFailureLog
import dev.minios.ocremote.data.voice.VoiceMediaPlan
import dev.minios.ocremote.data.voice.VoiceRtcSignaling
import dev.minios.ocremote.data.voice.voiceMediaPlan
import dev.minios.ocremote.data.voice.voiceRealtimeRtcSession
import dev.minios.ocremote.data.voice.dispatch
import dev.minios.ocremote.data.voice.VoiceReasoningSelection
import dev.minios.ocremote.data.voice.VoiceReasoningSource
import dev.minios.ocremote.data.voice.VoiceReasoningLease
import dev.minios.ocremote.data.voice.VoiceAssistantScope
import dev.minios.ocremote.data.voice.VoiceAssistantGrant
import dev.minios.ocremote.data.voice.VoiceReasoningServerScope
import dev.minios.ocremote.data.voice.OpenAiPhoneReasoningApi
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.Json

internal class VoiceSessionOwner(
    private val json: Json,
    private val connections: ServerConnectionStateRepository,
    savedStateHandle: SavedStateHandle,
    private val context: Context,
    private val serverRepository: ServerRepository? = null,
    private val eventStore: ServerEventStore? = null,
    private val preferences: VoicePreferences = VoicePreferences(context),
    private val runtime: dev.minios.ocremote.data.voice.VoiceCallRuntime? = null,
    private val subscriptionRepository: dev.minios.ocremote.data.voice.PhoneSubscriptionRepository? = null,
    private val networkProxy: dev.minios.ocremote.data.voice.VoiceProxyRepository? = null,
    private val appLocation: dev.minios.ocremote.data.voice.VoiceAppLocationHub? = null,
    private val appTools: dev.minios.ocremote.data.voice.VoiceAppTools? = null,
) {
    private val viewModelScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    @Volatile private var liveViewSnapshot: dev.minios.ocremote.data.voice.VoiceAppLocation? = null

    private fun voiceViewContext(): dev.minios.ocremote.data.voice.VoiceAppLocation? {
        val raw = appLocation?.state?.value ?: return null
        val grant = pendingGrant ?: voiceSetupGrant(_setup.value) ?: return null
        val originalCurrent = grant.scope != VoiceAssistantScope.SESSION || currentTargetProblem() == null
        val view = dev.minios.ocremote.data.voice.scopedVoiceAppLocation(raw, grant, originalCurrent)
        return liveViewSnapshot?.takeIf { it.revision == view.revision }
            ?.let { dev.minios.ocremote.data.voice.scopedVoiceAppLocation(it, grant, originalCurrent) } ?: view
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
    private var servers = emptyList<ServerConfig>()
    private var brokerServer: ServerConfig? = null
    @Volatile private var source = VoiceCredentialSource.SERVER_BROKER
    @Volatile private var mediaRevision = 0L
    private var observedBroker: dev.minios.ocremote.data.repository.ServerConnectionSnapshot? = null
    private var target: VoiceCodingTarget? = null
    private var targetGeneration = 0L
    private var targetJob: Job? = null
    private var refreshJob: Job? = null
    private var projectsJob: Job? = null
    private var pendingGrant: VoiceAssistantGrant? = null
    private var pendingServerScope: VoiceReasoningServerScope? = null
    private val targetGuard = launch?.let(::VoiceSessionGuard)
    private var selection = VoicePreferenceSelection()
    private var uiForeground = true
    private val _setup = MutableStateFlow(VoiceSetupState(launch = launch, editing = launch == null))
    val setup = _setup.asStateFlow()
    private val _connected = MutableStateFlow(mediaConnected())
    val connected = _connected.asStateFlow()
    private val api = VoiceApi(json)
    private val rejectionCapture = VoiceRejectionCapture({ context.noBackupFilesDir }, json)
    private val phoneApi = OpenAiPhoneVoiceApi(json, network = networkProxy)
    private val modelDiscovery = dev.minios.ocremote.data.voice.PhoneModelDiscovery(json, network = networkProxy)
    private val credentials = VoiceCredentialApi(api, phoneApi)
    private val keyStore = PhoneVoiceKeyStore(context)
    private val phone = VoicePhoneAccess(viewModelScope, keyStore::read, keyStore::save, keyStore::delete, ::invalidateRoute)
    val phoneState = phone.state
    private fun reasoningKeyStore(): PhoneVoiceKeyStore {
        val choice = _setup.value.reasoning
        return if (choice.phoneEndpoint == "https://api.openai.com/v1" &&
            choice.phoneProtocol == dev.minios.ocremote.data.voice.VoiceTextProtocol.RESPONSES)
            PhoneVoiceKeyStore(context, reasoning = true)
        else PhoneVoiceKeyStore(context, choice.phoneEndpoint, choice.phoneProtocol)
    }
    private val reasoningPhone = VoicePhoneAccess(viewModelScope, { reasoningKeyStore().read() },
        { key -> reasoningKeyStore().save(key) }, { reasoningKeyStore().delete() }, ::invalidateRoute)
    val reasoningPhoneState = reasoningPhone.state
    private val reasoningApi = OpenAiPhoneReasoningApi(json, network = networkProxy)
    private val subscriptionApi = dev.minios.ocremote.data.voice.PhoneSubscriptionReasoningApi(json, network = networkProxy)
    private val subscriptionAccess by lazy { subscriptionRepository?.let { repository ->
        VoiceSubscriptionAccess(viewModelScope, repository, context,
            selectedAccount = { _setup.value.reasoning.subscriptionAccount }, invalidateCall = { controller.stop() })
    } }
    private val coding = V2VoiceDelegationRepository(json, connections::connectionSnapshot)
    private val reasoningModels = VoiceReasoningModelsController(viewModelScope,
        load = {
            val choice = _setup.value.reasoning
            if (choice.source == VoiceReasoningSource.PHONE_RESPONSES) {
                val stored = reasoningKeyStore().read()
                require(stored is dev.minios.ocremote.data.voice.PhoneVoiceKeyRead.Available)
                stored.key.use { key ->
                    val catalog = modelDiscovery.list(key, choice.phoneEndpoint) {
                        reasoningCatalogCurrent() && _setup.value.reasoning == choice
                    }
                    VoiceReasoningModels(phoneReasoningProviders(catalog, choice.phoneEndpoint))
                }
            } else if (_setup.value.scope == VoiceAssistantScope.SESSION) {
                val picked = requireNotNull(launch)
                val server = requireNotNull(brokerServer)
                val selected = coding.select(server.id, server.connection(), picked.directory, picked.sessionId)
                if (requireNotNull(targetGuard).checkSelected(selected) != null)
                    throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.TARGET_CHANGED)
                val providers = coding.reasoningProviders(selected)
                VoiceReasoningModels(providers, sessionReasoningModel(providers, selected.identity.model))
            } else {
                val setup = _setup.value
                val scope = requireNotNull(appTools?.reasoningServerScope(
                    requireNotNull(setup.scopeServerId), requireNotNull(setup.scopeDirectory)))
                VoiceReasoningModels(coding.reasoningProviders(scope))
            }
        },
        current = ::reasoningCatalogCurrent)
    private val delegationProtocol = VoiceDelegationProtocol(json)
    private val media = VoiceMediaCoordinator(viewModelScope, coding, delegationProtocol)
    val controller: VoiceController = VoiceController(viewModelScope,
        models = { current ->
            if (source != VoiceCredentialSource.PHONE_OPENAI_KEY)
                api.models(requireNotNull(brokerServer).connection(), current)
            else {
                val stored = keyStore.read()
                if (stored !is dev.minios.ocremote.data.voice.PhoneVoiceKeyRead.Available)
                    VoiceModels(emptyList())
                else stored.key.use { key ->
                    val catalog = modelDiscovery.list(key, current = current)
                    VoiceModels(catalog.filter { dev.minios.ocremote.data.voice.supportedPhoneVoiceModel(it.id) }
                        .map { VoiceModel(it.id, "openai", listOf("webrtc"), true,
                            dev.minios.ocremote.data.voice.VoiceCatalogOrigin.IMPLEMENTED_PHONE_ROUTE) })
                }
            }
        },
        call = { model, transport, instructions, speaker, current, ready, transcript ->
            if (unlinkedAssistant()) runIndependentMedia(model, transport, instructions, speaker, current, ready, transcript)
            else runSourceMedia(model, transport, instructions, speaker, current, ready, transcript, null)
        },
        connected = ::mediaConnected,
        revision = { mediaRevision })
    private val initialization = VoiceForegroundInitialization(viewModelScope,
        awaitReady = {
            setup.first { it.preferencesLoaded }
            controller.state.first { it.phase == VoicePhase.IDLE }
        },
        initialize = {
            if (source == VoiceCredentialSource.PHONE_OPENAI_KEY) phone.inspect(useSaved = true)
            restoreVoiceReasoningAccess(_setup.value.reasoning.source, reasoningPhone)
            if (!controller.state.value.visible) controller.open()
            else if (!controller.state.value.loaded) controller.refresh()
            refreshReasoningModels()
        })

    fun open() = initialization.open()
    fun close() {
        initialization.close()
        foregroundStopped()
        if (!admittedCall()) controller.close()
    }
    fun foregroundStopped() {
        uiForeground = false
        reasoningModels.cancel()
        initialization.stop()
        refreshJob?.cancel()
        targetGeneration++; targetJob?.cancel()
        // Only service-admitted calls survive screen detachment. A pending Start is canceled.
        if (!admittedCall()) {
            controller.stop()
            phone.close()
            reasoningPhone.close()
        }
        projectsJob?.cancel()
        _setup.update { it.copy(targetLoading = false, projectsLoading = false) }
    }
    fun foregroundStarted() {
        uiForeground = true
        initialization.start()
    }
    private fun admittedCall(): Boolean {
        val active = runtime?.state?.value ?: return false
        return ownsCall(active) && runtime.isAdmitted(active.id)
    }

    internal fun ownsCall(call: dev.minios.ocremote.data.voice.VoiceCallSnapshot): Boolean =
        call.launch == launch && call.ownerCallId != null &&
            call.ownerCallId == controller.activeCallIdentity()?.id
    private fun reasoningCatalogCurrent() = uiForeground && _setup.value.preferencesLoaded &&
        controller.state.value.phase == VoicePhase.IDLE &&
        when (_setup.value.reasoning.source) {
            VoiceReasoningSource.PHONE_RESPONSES -> reasoningPhone.state.value.ready
            VoiceReasoningSource.SERVER_MODEL ->
                _setup.value.scope != VoiceAssistantScope.APPLICATION &&
                    VoiceEngine.of(controller.state.value.selected.orEmpty()) == VoiceEngine.LIVE &&
                    voiceScopeReasoningReady(_setup.value) &&
                    (if (_setup.value.scope == VoiceAssistantScope.SESSION) currentTargetProblem() == null
                    else brokerServer?.let { connections.connectionSnapshot(it.id, it.connection()).connected } == true)
            else -> false
        }
    private fun scopeEditable() = _setup.value.preferencesLoaded && !_setup.value.targetLoading &&
        controller.state.value.phase == VoicePhase.IDLE && !_setup.value.subscription.busy

    fun scope(value: VoiceAssistantScope) {
        if (!scopeEditable() || value == _setup.value.scope ||
            value == VoiceAssistantScope.SESSION && launch == null) return
        _setup.update { it.copy(scope = value,
            scopeServerId = if (value == VoiceAssistantScope.SESSION) launch?.serverId else it.scopeServerId,
            scopeDirectory = if (value == VoiceAssistantScope.SESSION) launch?.directory else it.scopeDirectory) }
        brokerServer = servers.singleOrNull { it.id == _setup.value.scopeServerId }
        observedBroker = brokerServer?.let { connections.connectionSnapshot(it.id, it.connection()) }
        _setup.update { it.copy(mediaServerName = brokerServer?.voiceName(), targetProblem = null) }
        reasoningModels.cancel()
        controller.executionMode(!unlinkedAssistant() && launch != null)
        invalidateRoute()
        refreshProjects()
        refreshReasoningModels()
    }

    fun scopeServer(id: String) {
        if (!scopeEditable() || _setup.value.scope == VoiceAssistantScope.SESSION ||
            servers.none { it.id == id } || id == _setup.value.scopeServerId) return
        _setup.update { it.copy(scopeServerId = id, scopeDirectory = null, availableProjects = emptyList()) }
        brokerServer = servers.single { it.id == id }
        observedBroker = connections.connectionSnapshot(id, requireNotNull(brokerServer).connection())
        _setup.update { it.copy(mediaServerName = brokerServer?.voiceName()) }
        reasoningModels.cancel()
        invalidateRoute()
        refreshProjects()
        refreshReasoningModels()
    }

    fun scopeDirectory(directory: String) {
        if (!scopeEditable() || _setup.value.availableProjects.none { it.directory == directory } ||
            directory == _setup.value.scopeDirectory) return
        _setup.update { it.copy(scopeDirectory = directory) }
        reasoningModels.cancel()
        invalidateRoute()
        refreshReasoningModels()
    }

    fun refreshProjects() {
        projectsJob?.cancel()
        val id = _setup.value.scopeServerId ?: return
        if (_setup.value.scope != VoiceAssistantScope.SERVER) return
        _setup.update { it.copy(projectsLoading = true, projectsFailed = false) }
        projectsJob = viewModelScope.launch {
            try {
                val projects = requireNotNull(appTools).reasoningProjects(id).filter { !it.isArchived }
                    .mapNotNull { project ->
                        val directory = (project.directory ?: project.worktree).takeIf { it.isNotBlank() }
                            ?: return@mapNotNull null
                        VoiceScopeProject(directory, project.displayName)
                    }.distinctBy { it.directory }
                if (_setup.value.scopeServerId == id && _setup.value.scope == VoiceAssistantScope.SERVER) {
                    _setup.update { it.copy(availableProjects = projects, projectsFailed = false) }
                    refreshReasoningModels()
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) {
                if (_setup.value.scopeServerId == id)
                    _setup.update { it.copy(availableProjects = emptyList(), projectsFailed = true) }
            } finally {
                if (_setup.value.scopeServerId == id) _setup.update { it.copy(projectsLoading = false) }
            }
        }
    }

    fun source(value: VoiceCredentialSource) {
        if (!_setup.value.preferencesLoaded || _setup.value.targetLoading) return
        if (source == value && !selection.requiresSourceChoice) return
        targetGeneration++; targetJob?.cancel()
        _setup.update { it.copy(targetLoading = false) }
        controller.stop()
        phone.close()
        source = value
        selection = selection.copy(source = value, requiresSourceChoice = false)
        _setup.update { it.copy(preferredModel = selection.model(value)) }
        mediaRevision++
        controller.credentialSource(value, selection.model(value))
        _connected.value = mediaConnected()
        controller.environmentChanged()
        if (value == VoiceCredentialSource.PHONE_OPENAI_KEY) phone.inspect(useSaved = true)
        persistPreference { preferences.source(value) }
        refreshAfterChange()
    }
    fun useKey(input: CharArray) = phone.submit(input)
    fun deleteKey() = phone.remove()

    fun reasoning(value: VoiceReasoningSelection) {
        if (!_setup.value.preferencesLoaded || _setup.value.targetLoading ||
            controller.state.value.phase != VoicePhase.IDLE) return
        if (runCatching { dev.minios.ocremote.data.voice.normalizedVoiceTextEndpoint(value.phoneEndpoint) == value.phoneEndpoint }.getOrDefault(false).not()) return
        if (value.serverProvider.length > 256 || value.serverModel.length > 256 || value.phoneModel.length > 256) return
        val changed = _setup.value.reasoning.source != value.source ||
            _setup.value.reasoning.phoneEndpoint != value.phoneEndpoint || _setup.value.reasoning.phoneProtocol != value.phoneProtocol
        val previous = _setup.value.reasoning
        if ((value.serverProvider != previous.serverProvider || value.serverModel != previous.serverModel) &&
            reasoningModel(reasoningModels.state.value.providers, value.serverProvider, value.serverModel) == null) return
        if (value.phoneModel != previous.phoneModel && value.phoneModel.isNotEmpty() &&
            reasoningModel(reasoningModels.state.value.providers, "openai", value.phoneModel) == null) return
        if (value.subscriptionAccount != previous.subscriptionAccount &&
            _setup.value.subscription.accounts.none { it.key == value.subscriptionAccount }) return
        if (value.subscriptionModels != previous.subscriptionModels &&
            (value.subscriptionModels.keys != previous.subscriptionModels.keys + value.subscriptionAccount ||
                value.subscriptionModels.any { (key, model) ->
                    key != value.subscriptionAccount && previous.subscriptionModels[key] != model
                } || !_setup.value.subscription.models.any { it.slug == value.subscriptionModel })) return
        if (value != previous) {
            pendingGrant = null
            pendingServerScope = null
            controller.stop()
        }
        _setup.update { it.copy(reasoning = value, reasoningLoaded = true) }
        if (changed) {
            controller.executionMode(launch != null && !unlinkedAssistant())
            reasoningPhone.close()
            restoreVoiceReasoningAccess(value.source, reasoningPhone)
            refreshReasoningModels()
        }
        if (!changed && value.source == VoiceReasoningSource.PHONE_SUBSCRIPTION &&
            value.subscriptionAccount != previous.subscriptionAccount) subscriptionAccess?.refresh()
        persistPreference { preferences.reasoning(value) }
    }
    fun useReasoningKey(input: CharArray) = reasoningPhone.submit(input)
    fun deleteReasoningKey() = reasoningPhone.remove()

    fun refreshReasoningModels() {
        if (_setup.value.reasoning.source == VoiceReasoningSource.PHONE_SUBSCRIPTION) {
            reasoningModels.cancel()
            subscriptionAccess?.refresh()
            return
        }
        val source = _setup.value.reasoning.source
        if (reasoningCatalogCurrent() &&
            (source == VoiceReasoningSource.PHONE_RESPONSES ||
                source == VoiceReasoningSource.SERVER_MODEL))
            reasoningModels.refresh()
        else reasoningModels.cancel()
    }
    suspend fun loadProxy(): dev.minios.ocremote.data.voice.VoiceProxyConfiguration =
        networkProxy?.snapshot() ?: dev.minios.ocremote.data.voice.VoiceProxyConfiguration()

    suspend fun saveProxy(config: dev.minios.ocremote.data.voice.VoiceProxyConfiguration): Boolean {
        if (runtime?.state?.value != null || subscriptionRepository?.state?.value?.busy == true ||
            controller.state.value.phase != VoicePhase.IDLE || _setup.value.targetLoading) return false
        return try {
            requireNotNull(networkProxy).save(config)
            refreshReasoningModels()
            true
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { Log.e("Voice", "Unable to save provider proxy settings"); false }
    }

    fun subscriptionSignIn(key: String?) = subscriptionAccess?.signIn(key)
    fun subscriptionCancelSignIn() = subscriptionAccess?.cancelSignIn()
    fun subscriptionSignOut(key: String) = subscriptionAccess?.signOut(key)
    fun subscriptionWelcomeDismissed(key: String) = subscriptionAccess?.dismissWelcome(key)
    private fun independentPhoneReasoning() =
        _setup.value.reasoning.source in setOf(VoiceReasoningSource.PHONE_SUBSCRIPTION, VoiceReasoningSource.PHONE_RESPONSES) &&
            VoiceEngine.of(controller.state.value.selected.orEmpty()) == VoiceEngine.LIVE

    private fun unlinkedAssistant() = VoiceEngine.of(controller.state.value.selected.orEmpty()) == VoiceEngine.LIVE &&
        (independentPhoneReasoning() || _setup.value.scope != VoiceAssistantScope.SESSION)

    fun canStart(): Boolean {
        val state = controller.state.value
        return modelReady() && mediaConnected() && voiceScopeReasoningReady(_setup.value) &&
            (_setup.value.scope != VoiceAssistantScope.SESSION || unlinkedAssistant() ||
                currentTargetProblem() == null) &&
            (_setup.value.scope == VoiceAssistantScope.SESSION || VoiceEngine.of(state.selected.orEmpty()) == VoiceEngine.LIVE) &&
            (VoiceEngine.of(state.selected.orEmpty()) != VoiceEngine.LIVE || reasoningReady()) &&
            state.capabilities.delegation && state.copy(executionRequested = false).canStart
    }

    fun selectModel(model: String) {
        if (!_setup.value.preferencesLoaded || _setup.value.targetLoading ||
            controller.state.value.phase !in setOf(VoicePhase.IDLE, VoicePhase.LOADING)) return
        controller.select(model)
        if (controller.state.value.selected != model) return
        selection = if (source == VoiceCredentialSource.PHONE_OPENAI_KEY) selection.copy(phoneModel = model)
            else selection.copy(serverModel = model)
        _setup.update { it.copy(preferredModel = model) }
        controller.executionMode(launch != null && !unlinkedAssistant())
        val selectedSource = source
        persistPreference { preferences.model(selectedSource, model) }
    }

    fun changeSetup() {
        targetGeneration++; targetJob?.cancel()
        controller.stop()
        _setup.update { it.copy(editing = true, targetLoading = false) }
        refreshReasoningModels()
    }

    fun finishSetup(onFinished: () -> Unit = {}) {
        if (!voiceCanFinishSetup(_setup.value, controller.state.value, phone.state.value, reasoningPhone.state.value)) return
        val selectedSource = source
        val model = controller.state.value.selected
        _setup.update { it.copy(targetLoading = true) }
        viewModelScope.launch {
            try {
                preferences.source(selectedSource)
                if (model != null) preferences.model(selectedSource, model)
                selection = if (selectedSource == VoiceCredentialSource.PHONE_OPENAI_KEY)
                    selection.copy(phoneModel = model) else selection.copy(serverModel = model)
                selection = selection.copy(requiresSourceChoice = false)
                _setup.update { it.copy(editing = false, preferredModel = model, preferenceError = false) }
                onFinished()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                Log.e("Voice", "Unable to save voice preferences", e)
                _setup.update { it.copy(preferenceError = true) }
            } finally { _setup.update { it.copy(targetLoading = false) } }
        }
    }

    fun end() {
        targetGeneration++; targetJob?.cancel()
        controller.stop()
        _setup.update { it.copy(targetLoading = false) }
    }

    /** Only the Start button performs authoritative preflight; it cannot fall back to a conversation. */
    fun requestStart(onPermission: (Long) -> Unit) {
        if (setup.value.targetLoading || !canStart()) return
        val grant = voiceSetupGrant(_setup.value) ?: return
        pendingGrant = grant
        pendingServerScope = null
        if (unlinkedAssistant()) {
            if (!reasoningReady()) { _setup.update { it.copy(editing = true) }; return }
            controller.executionTarget(null)
            if (_setup.value.reasoning.source != VoiceReasoningSource.SERVER_MODEL) {
                controller.permissionRequest()?.let(onPermission)
                return
            }
            val token = ++targetGeneration
            val captured = _setup.value
            _setup.update { it.copy(targetLoading = true) }
            targetJob = viewModelScope.launch {
                try {
                    val scope = requireNotNull(appTools?.reasoningServerScope(
                        requireNotNull(captured.scopeServerId), requireNotNull(captured.scopeDirectory)))
                    if (token != targetGeneration || voiceSetupGrant(_setup.value) != grant || !coding.isCurrent(scope))
                        return@launch
                    pendingServerScope = scope
                    controller.permissionRequest()?.let(onPermission)
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) {
                    if (token == targetGeneration) _setup.update { it.copy(targetProblem = VoiceCodingProblem.UNAVAILABLE) }
                } finally {
                    if (token == targetGeneration) _setup.update { it.copy(targetLoading = false) }
                }
            }
            return
        }
        val launch = launch ?: return
        val problem = currentTargetProblem()
        if (problem != null) { _setup.update { it.copy(targetProblem = problem) }; return }
        val server = brokerServer ?: return
        val state = controller.state.value
        if (VoiceEngine.of(state.selected.orEmpty()) == VoiceEngine.LIVE && !reasoningReady()) {
            _setup.update { it.copy(editing = true) }
            return
        }
        if (!state.copy(executionRequested = false).canStart) return
        if (!state.capabilities.delegation) {
            controller.executionProblem(VoiceCodingProblem.UNSUPPORTED)
            return
        }
        // An eligible explicit Start also clears prior evidence if target preflight later fails.
        rejectionCapture.start()
        val token = ++targetGeneration
        val revision = mediaRevision
        _setup.update { it.copy(targetLoading = true, targetProblem = null) }
        targetJob = viewModelScope.launch {
            try {
                val captured = voiceStage(VoiceStage.DELEGATION_PREFLIGHT) {
                    coding.select(server.id, server.connection(), launch.directory, launch.sessionId).also {
                        if (requireNotNull(targetGuard).checkSelected(it) != null)
                            throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.TARGET_CHANGED)
                        coding.preflight(it, requireIdle = false)
                    }
                }
                ensureActive()
                if (token != targetGeneration || revision != mediaRevision || currentTargetProblem() != null) return@launch
                target = captured
                _setup.update { state -> state.copy(reasoningModels = state.reasoningModels.copy(
                    sessionModel = sessionReasoningModel(state.reasoningModels.providers, captured.identity.model))) }
                controller.executionTarget(captured)
                controller.executionLabel(_setup.value.sessionTitle ?: launch.sessionId)
                controller.permissionRequest()?.let(onPermission)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                val problem = (e as? VoiceDelegationFailure)?.reason?.codingProblem() ?: VoiceCodingProblem.UNAVAILABLE
                Log.e("Voice", voiceFailureLog(e, VoiceTrace(VoiceStage.DELEGATION_PREFLIGHT),
                    java.util.UUID.randomUUID().toString(), source, null, "", true))
                if (token == targetGeneration) {
                    targetGuard?.retire(problem)
                    controller.executionProblem(problem)
                    _setup.update { it.copy(targetProblem = problem) }
                }
            } finally { if (token == targetGeneration) _setup.update { it.copy(targetLoading = false) } }
        }
    }

    fun permissionResult(token: Long, granted: Boolean) {
        if (pendingGrant == null || pendingGrant != voiceSetupGrant(_setup.value) ||
            pendingServerScope?.let { !coding.isCurrent(it) } == true) {
            controller.stop()
            return
        }
        val problem = if (unlinkedAssistant()) null else currentTargetProblem()
        if (problem != null) {
            controller.stop()
            _setup.update { it.copy(targetProblem = problem) }
        } else controller.permissionResult(token, granted)
    }

    fun modelReady(): Boolean = setup.value.preferencesLoaded && controller.state.value.let { state ->
        state.loaded && state.selected != null &&
            (setup.value.preferredModel == null || setup.value.preferredModel == state.selected)
    }

    private fun reasoningReady(): Boolean {
        val setup = _setup.value
        if (!setup.reasoningLoaded || !voiceScopeReasoningReady(setup)) return false
        return voiceReasoningSelectionReady(setup.reasoning, setup.reasoningModels, reasoningPhone.state.value, setup.subscription)
    }

    /** Return only to the calling session, never create a replacement chat or substitute another target. */
    fun requestSession(): Pair<String, String>? {
        val picked = launch ?: return null
        if (currentTargetProblem() != null) return null
        return picked.serverId to picked.sessionId
    }

    fun requestSessionLaunch(): VoiceSessionLaunch? = launch?.takeIf { requestSession() != null }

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
        viewModelScope.launch {
            try { write(); _setup.update { it.copy(preferenceError = false) } }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                Log.e("Voice", "Unable to save voice preferences", e)
                _setup.update { it.copy(preferenceError = true) }
            }
        }
    }

    private fun mediaConnected() = source == VoiceCredentialSource.PHONE_OPENAI_KEY ||
        brokerServer?.let { connections.connectionSnapshot(it.id, it.connection()).let { s -> s.connected && s.matchesConfiguration } } == true

    private fun invalidateRoute() {
        pendingGrant = null
        pendingServerScope = null
        controller.stop()
        targetGeneration++; targetJob?.cancel()
        mediaRevision++
        _connected.value = mediaConnected()
        controller.environmentChanged()
        refreshAfterChange()
    }
    private fun refreshAfterChange() {
        refreshJob?.cancel()
        if (!initialization.opened) return
        refreshJob = viewModelScope.launch {
            setup.first { it.preferencesLoaded }
            controller.state.first { it.phase == VoicePhase.IDLE }
            if (initialization.opened && controller.state.value.visible) controller.refresh()
        }
    }

    private suspend fun runSourceMedia(
        model: VoiceModel, transport: String, instructions: String, speaker: Boolean,
        current: () -> Boolean, ready: () -> Unit, transcript: (VoiceTranscriptUpdate) -> Unit, attachment: VoiceMediaAttachment?,
        codingContext: VoiceCodingContext? = null,
        selectedSource: VoiceCredentialSource = source,
        selectedBroker: ServerConnection? = brokerServer?.connection(),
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
        val plan = voiceMediaPlan(selectedSource, model.model, transport)
        val privateEvidence = rejectionCapture.start()
        val route = voiceStage(VoiceStage.CREDENTIAL) { if (selectedSource == VoiceCredentialSource.PHONE_OPENAI_KEY) {
            VoiceCredentialRoute.PhoneOpenAi(capturedAudioKey ?: phone.acquireForMedia(current))
        } else VoiceCredentialRoute.ServerBroker(selectedBroker ?: throw VoiceFailure(VoiceFailure.Reason.UNAVAILABLE)) }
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
            val base = voiceSession(engine, instructions).let {
                if (plan is VoiceMediaPlan.Rtc && plan.signaling == VoiceRtcSignaling.OPENAI_REALTIME)
                    voiceRealtimeRtcSession(it) else it
            }
            // The four-argument helper owns both context and tools. Do NOT also invoke the
            // attachment's legacy tool-only builder, which would inject the tools twice.
            val session = if (attachment != null && codingContext != null)
                delegationProtocol.session(engine, base, codingContext, coding::isCurrent)
            else if (attachment != null && engine == VoiceEngine.LIVE)
                delegationProtocol.phoneReasoningSession(base)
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
                    { offer -> credentials.session(route, model.model, session, transport, offer, current).also { mediaTicket = it } },
                    current, ready, transcript, attachment, controller.microphoneMuted, privateEvidence,
                    signaling = signaling, model = model.model, audioActivity = visualActivity) },
                socket = {
                    val ticket = credentials.session(route, model.model, session, transport, current = current)
                    VoiceWebSocket(json, networkProxy).run(engine, model.model, session, ticket, current, ready, transcript,
                        attachment, controller.microphoneMuted,
                        playbackLimited = { if (current()) controller.playbackLimited() }, audioActivity = visualActivity)
                })
        } finally {
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                activityJob?.cancel(); meterJob?.cancel(); viewContextJob?.cancel()
                liveViewSnapshot = null
                backgroundNoticeJob?.cancel()
                if (identity != null) {
                    controller.audioLevels(identity, dev.minios.ocremote.data.voice.VoiceAudioLevels())
                    controller.assistantWorking(identity, false)
                }
            }
            mediaTicket?.close()
            if (route is VoiceCredentialRoute.PhoneOpenAi) route.key.close()
            phone.endCall()
            attachment?.close()
            withContext(NonCancellable + Dispatchers.Main.immediate) { lease?.close() }
        }
    }

    private fun controllerStop(current: () -> Boolean) { viewModelScope.launch { if (current()) controller.stop() } }

    /** Resolve once from the frozen choice; a later catalog/account change cannot relabel an answer. */
    private fun backendModelLabel(selection: VoiceReasoningSelection): String {
        val setup = _setup.value
        return when (selection.source) {
            VoiceReasoningSource.SERVER_MODEL ->
                reasoningModel(setup.reasoningModels.providers, selection.serverProvider, selection.serverModel)
                    ?.modelName ?: selection.serverModel
            VoiceReasoningSource.PHONE_RESPONSES ->
                reasoningModel(setup.reasoningModels.providers, "openai", selection.phoneModel)
                    ?.modelName ?: selection.phoneModel
            VoiceReasoningSource.PHONE_SUBSCRIPTION ->
                setup.subscription.takeIf { it.catalogAccount == selection.subscriptionAccount }?.models
                    ?.singleOrNull { it.slug == selection.subscriptionModel }?.displayName?.takeIf { it.isNotBlank() }
                    ?: selection.subscriptionModel
            VoiceReasoningSource.UNSELECTED -> ""
        }
    }

    /** App/server calls own their scope; a session is optional and never fabricated for routing. */
    private suspend fun runIndependentMedia(
        model: VoiceModel, transport: String, instructions: String, speaker: Boolean,
        current: () -> Boolean, ready: () -> Unit, transcript: (VoiceTranscriptUpdate) -> Unit,
    ): Unit = try {
        val service = runtime ?: throw VoiceFailure(VoiceFailure.Reason.BACKGROUND_UNAVAILABLE)
        val grant = requireNotNull(pendingGrant)
        val picked = launch?.takeIf { grant.allowsSession(it.serverId, it.sessionId) }
        val selection = _setup.value.reasoning
        val modelLabel = backendModelLabel(selection)
        val serverScope = pendingServerScope
        val defaultServer = grant.serverId ?: picked?.serverId ?: _setup.value.scopeServerId
        val originalServer = picked?.let { selected -> servers.singleOrNull { it.id == selected.serverId } }
        val selectedSource = source
        val selectedBroker = brokerServer?.connection()
        val identity = requireNotNull(controller.activeCallIdentity())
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
                if (it.phase == VoicePhase.ACTIVE) dev.minios.ocremote.data.voice.VoiceCallPhase.ACTIVE
                else dev.minios.ocremote.data.voice.VoiceCallPhase.CONNECTING, it.muted)
        }, onEnd = controller::stop, onMute = { desired ->
            if (controller.state.value.muted != desired) controller.mute()
            controller.state.value.muted
        }, ownerCallId = identity.id) { serviceCurrent ->
            fun live() = serviceCurrent() && current()
            val reasoner = VoiceReasoningLease.open(selection, null, coding, reasoningApi, json,
                acquireKey = { reasoningPhone.acquire(::live) }, current = ::live,
                subscription = subscriptionRepository, subscriptionApi = subscriptionApi,
                resolveTarget = resolver, codingCurrent = { picked != null && currentTargetProblem() == null },
                appLocation = ::voiceViewContext, appTools = appTools,
                defaultServerId = defaultServer, callIdentity = identity, originalSessionId = picked?.sessionId,
                grant = grant, serverScope = serverScope,
                endCall = { if (live()) { controllerStop(::live); true } else false })
            try {
                val bound = media.attach(identity, null, VoiceEngine.LIVE, transport, ::live,
                    input = { event -> controller.executionResult(identity,
                        dev.minios.ocremote.data.voice.VoiceDelegationOutcome.NeedsInput(event.requests)) },
                    end = { controllerStop(::live) }, reasoning = reasoner.agent,
                    resolveTarget = resolver?.let { resolve ->
                        suspend { resolve().also { coding.preflight(it, requireIdle = false) } }
                    }, codingCurrent = { picked != null && currentTargetProblem() == null },
                    textResult = { result -> viewModelScope.launch { controller.textResult(identity, result) } },
                    backendModelLabel = modelLabel,
                    backendAnswer = { answer -> controller.backendAnswer(identity, answer) })
                runSourceMedia(model, transport, instructions, speaker, ::live, ready, transcript, bound,
                    selectedSource = selectedSource, selectedBroker = selectedBroker,
                    backgroundNotices = reasoner.backgroundNotices)
            } finally { media.close(); reasoner.close(); reasoningPhone.endCall() }
        }
    } catch (error: dev.minios.ocremote.data.voice.VoiceCallStartFailure) {
        throw VoiceFailure(if (error.reason ==
            dev.minios.ocremote.data.voice.VoiceCallStartFailure.Reason.NOTIFICATION_UNAVAILABLE)
            VoiceFailure.Reason.NOTIFICATIONS_REQUIRED else VoiceFailure.Reason.BACKGROUND_UNAVAILABLE)
    }

    /** Runs only after microphone-FGS acknowledgement. Every secret lease stays in this owner. */
    private suspend fun runLinkedMedia(
        call: VoiceExecutionCall,
        selectedSource: VoiceCredentialSource,
        selectedBroker: ServerConnection?,
        reasoningChoice: VoiceReasoningSelection,
        serviceCurrent: () -> Boolean,
    ) {
        fun currentCall() = serviceCurrent() && call.current()
        val engine = requireNotNull(VoiceEngine.of(call.model.model))
        val modelLabel = backendModelLabel(reasoningChoice)
        var audioKey: dev.minios.ocremote.data.voice.PhoneVoiceKey? = null
        var reasoningKey: dev.minios.ocremote.data.voice.PhoneVoiceKey? = null
        var reasoner: VoiceReasoningLease? = null
        var attachment: VoiceMediaAttachment? = null
        try {
            // Snapshot the explicitly chosen keys before any network/model work. Saved keys are
            // copied into owned leases, so edits from another settings screen cannot retarget a call.
            if (selectedSource == VoiceCredentialSource.PHONE_OPENAI_KEY) audioKey = phone.acquireForMedia(::currentCall)
            if (engine == VoiceEngine.LIVE && reasoningChoice.source == VoiceReasoningSource.PHONE_RESPONSES)
                reasoningKey = reasoningPhone.acquire(::currentCall)
            voiceStage(VoiceStage.DELEGATION_PREFLIGHT) { coding.preflight(call.target, requireIdle = false) }
            // Live's chosen assistant reads fresh history through its tool, not an eager audio snapshot.
            val codingContext = if (engine == VoiceEngine.REALTIME)
                voiceStage(VoiceStage.DELEGATION_PREFLIGHT) { coding.context(call.target) } else null
            if (engine == VoiceEngine.LIVE) reasoner = VoiceReasoningLease.open(
                reasoningChoice, call.target, coding, reasoningApi, json,
                acquireKey = { requireNotNull(reasoningKey) }, current = ::currentCall,
                codingCurrent = { currentTargetProblem() == null },
                appLocation = ::voiceViewContext,
                appTools = appTools, defaultServerId = call.target.serverId,
                callIdentity = call.identity, originalSessionId = call.target.sessionId,
                grant = requireNotNull(pendingGrant),
                endCall = { if (currentCall()) { controllerStop(::currentCall); true } else false })
            val bound = voiceStage(VoiceStage.DELEGATION_MEDIA) {
                media.attach(call.identity, call.target, engine, call.transport, ::currentCall, call.input, call.end,
                    reasoning = reasoner?.agent,
                    textResult = { result -> viewModelScope.launch { controller.textResult(call.identity, result) } },
                    backendModelLabel = modelLabel,
                    backendAnswer = { answer -> controller.backendAnswer(call.identity, answer) })
            }
            attachment = bound
            fun current() = currentCall() && currentTargetProblem() == null && bound.isCurrent
            runSourceMedia(call.model, call.transport, call.instructions, call.speaker, ::current,
                call.ready, call.transcript, bound, codingContext, selectedSource, selectedBroker, audioKey,
                reasoner?.backgroundNotices)
        } finally {
            attachment?.close()
            reasoner?.close()
            reasoningKey?.close()
            audioKey?.close()
            reasoningPhone.endCall()
            phone.endCall()
        }
    }

    init {
        controller.textSender = { identity, id, text -> media.submitText(identity, id, text) }
        controller.executionRunner(object : VoiceExecutionRunner {
            override fun isCurrent(target: VoiceCodingTarget) = currentTargetProblem() == null && media.isCurrent(target)
            override fun invalidate() { media.close(); phone.endCall() }
            override suspend fun run(call: VoiceExecutionCall) {
                val service = runtime ?: throw VoiceFailure(VoiceFailure.Reason.BACKGROUND_UNAVAILABLE)
                val capturedLaunch = requireNotNull(launch)
                val capturedSource = source
                val capturedBroker = brokerServer?.connection()
                val reasoningChoice = _setup.value.reasoning
                try {
                    service.run(capturedLaunch,
                        controller.state.map {
                            dev.minios.ocremote.data.voice.VoiceCallStatus(
                                when (it.phase) {
                                    VoicePhase.ACTIVE -> dev.minios.ocremote.data.voice.VoiceCallPhase.ACTIVE
                                    VoicePhase.STOPPING -> dev.minios.ocremote.data.voice.VoiceCallPhase.STOPPING
                                    else -> dev.minios.ocremote.data.voice.VoiceCallPhase.CONNECTING
                                }, it.muted)
                        },
                        onEnd = controller::stop,
                        onMute = { desired ->
                            if (controller.state.value.muted != desired) controller.mute()
                            controller.state.value.muted
                        }, ownerCallId = call.identity.id) { serviceCurrent ->
                        runLinkedMedia(call, capturedSource, capturedBroker, reasoningChoice, serviceCurrent)
                    }
                } catch (e: dev.minios.ocremote.data.voice.VoiceCallStartFailure) {
                    throw VoiceFailure(if (e.reason ==
                        dev.minios.ocremote.data.voice.VoiceCallStartFailure.Reason.NOTIFICATION_UNAVAILABLE)
                        VoiceFailure.Reason.NOTIFICATIONS_REQUIRED else VoiceFailure.Reason.BACKGROUND_UNAVAILABLE)
                }
            }
        })
        networkProxy?.let { proxy ->
            viewModelScope.launch { proxy.inspect() }
            runtime?.let { calls -> viewModelScope.launch {
                calls.state.collect { call -> _setup.update { it.copy(proxyEditable = call == null) } }
            } }
            viewModelScope.launch { proxy.state.collect { status -> _setup.update { it.copy(proxy = status) } } }
        }
        // Entering Voice control in this session menu is the explicit coding authorization.
        controller.executionMode(launch != null)
        viewModelScope.launch {
            try {
                selection = preferences.read()
                val reasoning = preferences.reasoning()
                source = selection.source
                controller.credentialSource(source, selection.model(source))
                _setup.update { it.copy(preferredModel = selection.model(source), preferencesLoaded = true,
                    editing = it.editing || selection.requiresSourceChoice, reasoning = reasoning, reasoningLoaded = true) }
                if (unlinkedAssistant() || launch == null) controller.executionMode(false)
                if (reasoning.source == VoiceReasoningSource.PHONE_RESPONSES) reasoningPhone.inspect(useSaved = true)
                _connected.value = mediaConnected()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                Log.e("Voice", "Unable to read voice preferences", e)
                _setup.update { it.copy(preferencesLoaded = true, preferenceError = true) }
            }
        }
        viewModelScope.launch {
            var lastReady: Boolean? = null
            phone.state.collect { state ->
                controller.credentialReady(source != VoiceCredentialSource.PHONE_OPENAI_KEY || state.ready)
                if (source == VoiceCredentialSource.PHONE_OPENAI_KEY && state.ready && lastReady != true &&
                    controller.state.value.phase == VoicePhase.IDLE) controller.refresh()
                lastReady = state.ready
            }
        }
        viewModelScope.launch {
            var lastReady: Boolean? = null
            reasoningPhone.state.collect { state ->
                if (_setup.value.reasoning.source == VoiceReasoningSource.PHONE_RESPONSES &&
                    lastReady != state.ready) refreshReasoningModels()
                lastReady = state.ready
            }
        }
        subscriptionAccess?.let { access ->
            viewModelScope.launch { access.state.collect { status -> _setup.update { it.copy(subscription = status) } } }
        }
        viewModelScope.launch { reasoningModels.state.collect { models ->
            _setup.update { it.copy(reasoningModels = models) }
        } }
        viewModelScope.launch {
            controller.state.map { it.selected to it.phase }.distinctUntilChanged().collect { (_, phase) ->
                if (phase == VoicePhase.IDLE) refreshReasoningModels()
            }
        }
        viewModelScope.launch { media.state.collect { state ->
            state.requests.lastOrNull { it.outcome != null }?.let { controller.executionResult(it.call, requireNotNull(it.outcome)) }
        } }
        serverRepository?.let { repository ->
            viewModelScope.launch { repository.servers.collect { values ->
                servers = values
                _setup.update { it.copy(availableServers = values.map { server ->
                    VoiceScopeServer(server.id, server.voiceName(),
                        connections.connectionSnapshot(server.id, server.connection()).connected)
                }) }
                // Only the explicit scope/audio server may initialize the broker.
                if (brokerServer == null && _setup.value.scopeServerId != null) {
                    brokerServer = values.firstOrNull { it.id == _setup.value.scopeServerId }
                    observedBroker = brokerServer?.let { connections.connectionSnapshot(it.id, it.connection()) }
                    _setup.update { it.copy(mediaServerName = brokerServer?.voiceName()) }
                    if (brokerServer != null) { invalidateRoute(); refreshProjects() }
                }
            } }
        }
        viewModelScope.launch {
            var previousProblem: VoiceCodingProblem? = null
            var observedReasoningModel: dev.minios.ocremote.domain.model.Session.Model? = null
            while (isActive) {
                val snapshot = brokerServer?.let { connections.connectionSnapshot(it.id, it.connection()) }
                if (source == VoiceCredentialSource.SERVER_BROKER && snapshot != observedBroker) mediaRevision++
                observedBroker = snapshot
                _connected.value = mediaConnected()
                _setup.update { it.copy(availableServers = servers.map { server ->
                    VoiceScopeServer(server.id, server.voiceName(),
                        connections.connectionSnapshot(server.id, server.connection()).connected)
                }) }
                controller.environmentChanged()
                val problem = if (_setup.value.scope == VoiceAssistantScope.SESSION) currentTargetProblem() else null
                if (problem != previousProblem) {
                    if (problem != null) {
                        reasoningModels.cancel()
                        targetGeneration++; targetJob?.cancel()
                        if (!unlinkedAssistant()) {
                            controller.stop()
                            controller.executionProblem(problem)
                        } else if (problem in setOf(VoiceCodingProblem.CHANGED, VoiceCodingProblem.DELETED)) {
                            media.retireCoding()
                        }
                    } else controller.executionProblem(null)
                    _setup.update { it.copy(targetProblem = problem, targetLoading = false) }
                    previousProblem = problem
                }
                val originalSession = launch?.let { picked ->
                    eventStore?.forServer(picked.serverId)?.sessions?.value
                        ?.singleOrNull { it.id == picked.sessionId }
                }
                if (originalSession?.model != observedReasoningModel) {
                    observedReasoningModel = originalSession?.model
                    if (uiForeground && controller.state.value.phase == VoicePhase.IDLE) refreshReasoningModels()
                }
                _setup.update { it.copy(sessionTitle = originalSession?.title) }
                delay(200)
            }
        }
    }

    fun dispose() {
        reasoningModels.cancel()
        controller.stop(); initialization.close(); refreshJob?.cancel(); projectsJob?.cancel(); targetJob?.cancel(); phone.close()
        media.close(); coding.close(); api.close(); phoneApi.close(); modelDiscovery.close()
        reasoningPhone.close(); reasoningApi.close(); subscriptionAccess?.close(); subscriptionApi.close()
        viewModelScope.cancel()
    }

    val retainingCall: Boolean get() = runtime?.state?.value?.let(::ownsCall) == true ||
        controller.state.value.phase in setOf(
            VoicePhase.CONNECTING, VoicePhase.ACTIVE, VoicePhase.STOPPING)
}

private fun ServerConfig.connection() = ServerConnection.from(url, username, password)
private fun ServerConfig.voiceName() = name?.takeIf { it.isNotBlank() } ?: host
