package dev.minios.ocremote.ui.screens.server

import dev.minios.ocremote.data.voice.VoiceTranscriptUpdate
import dev.minios.ocremote.data.voice.VoiceEngine
import dev.minios.ocremote.data.voice.VoiceFailure
import dev.minios.ocremote.data.voice.VoiceModel
import dev.minios.ocremote.data.voice.VoiceModels
import dev.minios.ocremote.data.voice.VoiceCodingTarget
import dev.minios.ocremote.data.voice.VoiceCallIdentity
import dev.minios.ocremote.data.voice.VoiceDelegationInputEvent
import dev.minios.ocremote.data.voice.VoiceCredentialSource
import dev.minios.ocremote.data.voice.VoiceDelegationFailure
import dev.minios.ocremote.data.voice.voiceRouteCapabilities
import dev.minios.ocremote.data.voice.VoiceTrace
import dev.minios.ocremote.data.voice.VoiceStage
import dev.minios.ocremote.data.voice.VoiceFault
import dev.minios.ocremote.data.voice.VoiceDiagnostic
import dev.minios.ocremote.data.voice.VoiceAudioOutput
import dev.minios.ocremote.data.voice.VoiceAudioRouteControl
import dev.minios.ocremote.data.voice.VoiceLiveClientProtocol
import dev.minios.ocremote.data.voice.VoiceTextProblem
import dev.minios.ocremote.data.voice.validVoiceText
import dev.minios.ocremote.data.voice.voiceFailure
import dev.minios.ocremote.data.voice.voiceFailureLog
import dev.minios.ocremote.data.api.PermissionRequest
import dev.minios.ocremote.data.api.QuestionRequest
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update

enum class VoicePhase { IDLE, LOADING, CONNECTING, ACTIVE, STOPPING }
enum class VoiceCodingProblem { BUSY, DELETED, CHANGED, UNAVAILABLE, UNSUPPORTED, TIMEOUT, UNCERTAIN, REPLY_UNCERTAIN, FAILED }
data class VoiceUiState(
    val visible: Boolean = false,
    val models: List<VoiceModel> = emptyList(),
    val modelCallStatus: Map<String, VoiceModelCallStatus> = emptyMap(),
    val loaded: Boolean = false,
    val selected: String? = null,
    val transport: String = "webrtc",
    val instructions: String = "",
    val speaker: Boolean = false,
    val phase: VoicePhase = VoicePhase.IDLE,
    val transcript: List<dev.minios.ocremote.data.voice.VoiceTranscriptMessage> = emptyList(),
    val backendAnswers: List<dev.minios.ocremote.data.voice.VoiceBackendAnswerDisplay> = emptyList(),
    val permissionDenied: Boolean = false,
    val error: VoiceFailure.Reason? = null,
    val executionRequested: Boolean = false,
    val codingServerId: String? = null,
    val codingSessionId: String? = null,
    val pendingPermissions: List<PermissionRequest> = emptyList(),
    val pendingQuestions: List<QuestionRequest> = emptyList(),
    val credentialSource: VoiceCredentialSource = VoiceCredentialSource.PHONE_OPENAI_KEY,
    val credentialReady: Boolean = false,
    val muted: Boolean = false,
    val codingTitle: String? = null,
    val codingDirectory: String? = null,
    val codingProblem: VoiceCodingProblem? = null,
    val speakerAvailable: Boolean = false,
    val headphones: Boolean = false,
    val playbackLimited: Boolean = false,
    val textDraft: String = "",
    val textSending: Boolean = false,
    val textProblem: dev.minios.ocremote.data.voice.VoiceTextProblem? = null,
    val textSentCount: Long = 0,
    val callGeneration: Long = 0,
    val assistantWorking: Boolean = false,
    val liveStandby: Boolean = false,
    val liveCommandsReady: Boolean = true,
    val startTextPending: Boolean = false,
    val liveResponsesUnavailable: Boolean = false,
) {
    internal val isPreCall get() = phase == VoicePhase.IDLE || phase == VoicePhase.LOADING
    val canToggleMute get() = isPreCall || phase == VoicePhase.ACTIVE
    // Before a call this is a local preference; in an active call only an observed route is shown.
    val canToggleSpeaker get() = isPreCall || phase == VoicePhase.ACTIVE && speakerAvailable
    internal val canEditText get() = phase == VoicePhase.IDLE ||
        phase == VoicePhase.ACTIVE && !liveResponsesUnavailable &&
            (liveCommandsReady || liveStandby) && !startTextPending
    internal val canSubmitActiveText get() = phase == VoicePhase.ACTIVE && liveCommandsReady &&
        !liveResponsesUnavailable && !startTextPending && !textSending
    val capabilities get() = voiceRouteCapabilities(VoiceEngine.of(selected.orEmpty()), transport)
    val transports: List<String> get() {
        val model = models.firstOrNull { it.model == selected && it.available && !modelCallStatus[it.model].blocked() } ?: return emptyList()
        return model.transports.filter { it in VoiceEngine.of(model.model)?.transports.orEmpty() }
    }
    val canStart get() = loaded && phase == VoicePhase.IDLE && transport in transports && credentialReady &&
        (!executionRequested || codingSessionId != null && capabilities.delegation &&
            codingProblem !in setOf(VoiceCodingProblem.CHANGED, VoiceCodingProblem.DELETED))
}

/** All commands run on Main; callbacks use atomic flows and generation/revision checks. No credentials in state. */
class VoiceController(
    private val scope: CoroutineScope,
    private val models: suspend (() -> Boolean) -> VoiceModels,
    private val call: suspend (VoiceModel, String, String, Boolean, () -> Boolean, () -> Unit, (VoiceTranscriptUpdate) -> Unit) -> Unit,
    private val connected: () -> Boolean,
    private val revision: () -> Long,
    private val reportFailure: (String) -> Unit = { Log.e("Voice", it) },
) {
    private val _state = MutableStateFlow(VoiceUiState())
    val state = _state.asStateFlow()
    @Volatile private var generation = 0L
    private var job: Job? = null
    private var catalogRevision: Long? = null
    private var observedRevision = revision()
    private class PendingPermission(val token: Long, val revision: Long, val text: String?)
    private var pendingPermission: PendingPermission? = null
    private class StartText(val call: VoiceCallIdentity, val text: String)
    private var startText: StartText? = null
    private var codingTarget: VoiceCodingTarget? = null
    private var execution: VoiceExecutionRunner? = null
    @Volatile private var activeIdentity: VoiceCallIdentity? = null
    internal fun activeCallIdentity() = activeIdentity
    private val _audioLevels = MutableStateFlow(dev.minios.ocremote.data.voice.VoiceAudioLevels())
    internal val audioLevels = _audioLevels.asStateFlow()
    private val _muted = MutableStateFlow(false)
    internal val microphoneMuted = _muted.asStateFlow()
    internal val audioRoutes = VoiceAudioRouteControl()
    // Live controls and route observations must not overwrite explicit next-call choices.
    private var preCallMuted = false
    private var preCallSpeaker = false
    internal var textSender: ((VoiceCallIdentity, String, String) -> Boolean)? = null
    internal var onStartTextSubmitted: ((VoiceCallIdentity) -> Unit)? = null
    private var textRequestId: String? = null
    private var appendTranscript: ((VoiceTranscriptUpdate) -> Unit)? = null
    @Volatile private var appendBackend: Pair<VoiceCallIdentity, (dev.minios.ocremote.data.voice.VoiceBackendAnswer) -> Unit>? = null

    fun textDraft(value: String) {
        if (_state.value.canEditText && value.length <= VoiceLiveClientProtocol.MAX_UTTERANCE && '\u0000' !in value)
            _state.update { it.copy(textDraft = value, textProblem = null) }
    }

    /** Manual sends cannot overtake the explicit pre-call Send awaiting this call's writer. */
    fun sendText(): Boolean = startText == null && submitText(_state.value.textDraft)

    private fun submitText(text: String): Boolean {
        val state = _state.value
        val identity = activeIdentity ?: return false
        val append = appendTranscript ?: return false
        if (!state.canSubmitActiveText || !validVoiceText(text)) return false
        val id = "text_" + java.util.UUID.randomUUID().toString().replace("-", "")
        textRequestId = id
        _state.update { it.copy(textSending = true, textProblem = null) }
        if (textSender?.invoke(identity, id, text) != true) {
            textRequestId = null
            _state.update { it.copy(textSending = false, textProblem = VoiceTextProblem.UNAVAILABLE) }
            return false
        }
        append(VoiceTranscriptUpdate(dev.minios.ocremote.data.voice.VoiceTranscriptRole.USER,
            text, dev.minios.ocremote.data.voice.VoiceTranscriptChange.FINAL,
            itemId = id, origin = dev.minios.ocremote.data.voice.VoiceTranscriptOrigin.TEXT,
            replyInText = state.liveStandby))
        _state.update { it.copy(textDraft = if (it.textDraft == text) "" else it.textDraft, textSentCount = it.textSentCount + 1) }
        return true
    }

    /** Losing the foreground retires the pending send even if the service can retain the call. */
    internal fun cancelStartText() {
        if (pendingPermission?.text != null) pendingPermission = null
        if (startText == null) return
        startText = null
        _state.update { it.copy(startTextPending = false) }
    }

    internal fun hasStartText(call: VoiceCallIdentity) = startText?.call == call

    internal fun textResult(identity: VoiceCallIdentity, result: dev.minios.ocremote.data.voice.VoiceTextResult) {
        if (identity != activeIdentity || result.id != textRequestId) return
        textRequestId = null
        val problem = (result as? dev.minios.ocremote.data.voice.VoiceTextResult.Failed)?.problem
        // Typed input completion is independent of optional backend-answer display.
        // Final text never becomes a fabricated voice transcript message.
        _state.update { it.copy(textSending = false, textProblem = problem) }
    }

    internal fun backendAnswer(identity: VoiceCallIdentity, event: dev.minios.ocremote.data.voice.VoiceBackendAnswer) {
        val callback = appendBackend?.takeIf { it.first == identity } ?: return
        if (identity != activeIdentity) return
        callback.second(event) // Captured old-call closure cannot cross into a replacement call.
    }

    /** Call identity and mute gate telemetry independently of transcript/model content. */
    internal fun audioLevels(identity: VoiceCallIdentity, levels: dev.minios.ocremote.data.voice.VoiceAudioLevels) {
        if (identity != activeIdentity || _state.value.phase != VoicePhase.ACTIVE) return
        fun safe(value: Float) = value.takeIf(Float::isFinite)?.coerceIn(0f, 1f) ?: 0f
        _audioLevels.value = dev.minios.ocremote.data.voice.VoiceAudioLevels(
            if (_muted.value) 0f else safe(levels.user), safe(levels.assistant))
    }
    internal fun assistantWorking(identity: VoiceCallIdentity, working: Boolean) {
        _state.update { if (identity == activeIdentity && it.phase == VoicePhase.ACTIVE)
            it.copy(assistantWorking = working) else it }
    }

    /** Inference can pause while the same admitted call and its backend work remain active. */
    internal fun liveInferenceState(identity: VoiceCallIdentity, value: dev.minios.ocremote.data.voice.VoiceLiveInferenceState) {
        _state.update { if (identity == activeIdentity && it.phase in setOf(VoicePhase.CONNECTING, VoicePhase.ACTIVE))
            it.copy(liveStandby = value.standby, liveCommandsReady = value.commandsReady) else it }
        if (identity == activeIdentity && value.standby) _audioLevels.update { it.copy(assistant = 0f) }
    }

    /** Backend rejection retires call-scoped tools/text, not the Live audio transport. */
    internal fun liveResponsesUnavailable(identity: VoiceCallIdentity) {
        if (identity != activeIdentity) return
        if (startText?.call == identity) {
            cancelStartText()
            _state.update { it.copy(textProblem = dev.minios.ocremote.data.voice.VoiceTextProblem.UNAVAILABLE) }
        }
        _state.update { it.copy(liveResponsesUnavailable = true, assistantWorking = false,
            pendingPermissions = emptyList(), pendingQuestions = emptyList()) }
    }

    /** A changed startup option invalidates a pending Android permission result, not a catalog read. */
    internal fun voiceOptionsChanged(): Boolean {
        if (_state.value.phase !in setOf(VoicePhase.IDLE, VoicePhase.LOADING)) return false
        pendingPermission = null
        return true
    }

    internal fun credentialSource(source: VoiceCredentialSource, preferredModel: String? = null) {
        stop()
        catalogRevision = null
        _state.update { it.copy(credentialSource = source, selected = preferredModel, loaded = false, models = emptyList(), modelCallStatus = emptyMap(),
            transport = "webrtc",
            credentialReady = source == VoiceCredentialSource.SERVER_BROKER, error = null) }
    }
    internal fun credentialReady(ready: Boolean) { _state.update { it.copy(credentialReady = ready) } }
    internal fun playbackLimited() {
        _state.update { if (it.phase in setOf(VoicePhase.CONNECTING, VoicePhase.ACTIVE))
            it.copy(playbackLimited = true) else it }
    }
    fun mute() {
        val state = _state.value
        if (!state.canToggleMute) return
        val muted = !state.muted
        if (state.isPreCall) preCallMuted = muted
        _muted.value = muted
        _state.update { it.copy(muted = muted) }
        if (muted) _audioLevels.update { it.copy(user = 0f) }
    }

    internal fun executionMode(enabled: Boolean) {
        executionTarget(null)
        _state.update { it.copy(executionRequested = enabled) }
    }

    internal fun executionProblem(problem: VoiceCodingProblem?) { _state.update { it.copy(codingProblem = problem) } }

    internal fun executionResult(call: VoiceCallIdentity, outcome: dev.minios.ocremote.data.voice.VoiceDelegationOutcome) {
        if (call != activeIdentity || _state.value.phase !in setOf(VoicePhase.ACTIVE, VoicePhase.CONNECTING)) return
        when (outcome) {
            is dev.minios.ocremote.data.voice.VoiceDelegationOutcome.Failed ->
                _state.update { it.copy(codingProblem = outcome.reason.codingProblem()) }
            is dev.minios.ocremote.data.voice.VoiceDelegationOutcome.NeedsInput ->
                _state.update { it.copy(pendingPermissions = outcome.requests.permissions, pendingQuestions = outcome.requests.questions) }
            is dev.minios.ocremote.data.voice.VoiceDelegationOutcome.Completed ->
                _state.update { it.copy(codingProblem = null) }
        }
    }

    internal fun executionRunner(runner: VoiceExecutionRunner) { check(job == null); execution = runner }

    /** Deliberate typed opt-in only; no fallback to media server/current viewed session. */
    internal fun executionTarget(target: VoiceCodingTarget?) {
        stop()
        codingTarget = target
        _state.update { it.copy(executionRequested = target != null, codingServerId = target?.serverId,
            codingSessionId = target?.sessionId, codingDirectory = target?.directory, codingTitle = null,
            codingProblem = null, pendingPermissions = emptyList(), pendingQuestions = emptyList()) }
    }

    fun open() { _state.update { it.copy(visible = true) }; refresh() }
    fun close() { stop(); _state.update { it.copy(visible = false) } }
    fun stop() {
        generation++
        activeIdentity = null
        cancelStartText()
        _audioLevels.value = dev.minios.ocremote.data.voice.VoiceAudioLevels()
        textRequestId = null
        appendTranscript = null
        appendBackend = null
        _state.update { it.copy(assistantWorking = false, liveStandby = false, liveCommandsReady = true, textSending = false, textProblem =
            if (it.textSending) dev.minios.ocremote.data.voice.VoiceTextProblem.UNCERTAIN else it.textProblem) }
        execution?.invalidate()
        pendingPermission = null
        _state.update { it.copy(pendingPermissions = emptyList(), pendingQuestions = emptyList(),
            speakerAvailable = false, headphones = false) }
        job?.let { operation ->
            _state.update { it.copy(phase = VoicePhase.STOPPING) }
            operation.cancel()
        }
    }

    fun environmentChanged() {
        val next = revision()
        if (next != observedRevision || !connected()) {
            if (job != null || pendingPermission != null) stop()
            catalogRevision = null
            _state.update { it.copy(loaded = false, models = emptyList(), modelCallStatus = emptyMap()) }
        }
        observedRevision = next
    }

    fun select(model: String) {
        val state = _state.value
        // A menu opened before refresh may still deliver a selection while its catalog is loading.
        // It may update the next call's choice, but never an active/stopping call's immutable snapshot.
        if (state.phase !in setOf(VoicePhase.IDLE, VoicePhase.LOADING) ||
            job != null && state.phase != VoicePhase.LOADING ||
            state.models.none { it.model == model && it.available && !state.modelCallStatus[model].blocked() && VoiceEngine.of(it.model) != null }) return
        pendingPermission = null
        _state.update {
            val next = it.copy(selected = model)
            next.copy(transport = next.transports.firstOrNull() ?: "", error = null)
        }
    }
    fun transport(value: String) {
        if (job == null && value in _state.value.transports) {
            pendingPermission = null
            _state.update { it.copy(transport = value) }
        }
    }
    fun instructions(value: String) {
        if (job == null && value.length <= 8192) { pendingPermission = null; _state.update { it.copy(instructions = value) } }
    }
    fun speaker(value: Boolean) {
        if (_state.value.isPreCall) {
            // No audio focus, microphone, routing or provider work before explicit Start.
            preCallSpeaker = value
            _state.update { it.copy(speaker = value) }
            return
        }
        if (_state.value.phase != VoicePhase.ACTIVE) return
        audioRoutes.speaker(value)
        val actual = audioRoutes.state.value
        _state.update { it.copy(speaker = actual.output == VoiceAudioOutput.SPEAKER, speakerAvailable = actual.canToggle,
            headphones = actual.output == VoiceAudioOutput.EXTERNAL) }
    }
    fun toggleSpeaker() = speaker(!_state.value.speaker)

    fun refresh() {
        if (job != null || !_state.value.visible || !connected()) return
        pendingPermission = null
        val token = ++generation
        val config = revision()
        val trace = VoiceTrace(VoiceStage.CATALOG)
        val correlation = java.util.UUID.randomUUID().toString()
        val source = _state.value.credentialSource
        fun current() = generation == token && config == revision() && connected() && _state.value.visible
        _state.update { it.copy(phase = VoicePhase.LOADING, loaded = false, error = null,
            // Refresh can retry denials, but does not erase a successful call for the same route.
            // Credential/server revision changes clear all evidence in environmentChanged/source.
            modelCallStatus = it.modelCallStatus.filterValues { value -> value == VoiceModelCallStatus.CONNECTED }) }
        val operation = scope.launch(trace, start = CoroutineStart.LAZY) {
            try {
                val catalog = models(::current)
                ensureActive()
                if (current()) {
                    catalogRevision = config
                    _state.update { state ->
                        // An explicit/remembered choice remains visible even if unavailable now.
                        // Its empty transports disable Start; the user must choose a replacement.
                        val selected = state.selected
                            ?: catalog.default?.takeIf { id -> catalog.models.any { it.model == id && it.available && VoiceEngine.of(id) != null } }
                            ?: catalog.models.firstOrNull { it.available && VoiceEngine.of(it.model) != null }?.model
                        val next = state.copy(models = catalog.models, loaded = true, selected = selected)
                        next.copy(transport = state.transport.takeIf { it in next.transports } ?: next.transports.firstOrNull().orEmpty())
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { failure(e, ::current, trace, correlation, source, null, "", false) }
            finally { job = null; _state.update { it.copy(phase = VoicePhase.IDLE) } }
        }
        job = operation
        operation.start()
    }

    /** Permission result is valid only for the exact explicit Start action and configuration. */
    fun permissionRequest(): Long? = permissionRequest(sendDraft = false)

    internal fun hasPendingPermissionRequest(): Boolean = pendingPermission != null

    internal fun permissionRequest(sendDraft: Boolean): Long? {
        val state = _state.value
        if (pendingPermission != null || !state.visible || !state.canStart || !connected() || catalogRevision != revision())
            return null
        val text = if (sendDraft) state.textDraft.takeIf(::validVoiceText) ?: return null else null
        if (codingTarget?.let { execution?.isCurrent(it) != true } == true) {
            _state.update { it.copy(error = VoiceFailure.Reason.PROTOCOL) }
            _state.update { it.copy(codingProblem = VoiceCodingProblem.CHANGED) }
            return null
        }
        val token = ++generation
        pendingPermission = PendingPermission(token, revision(), text)
        _state.update { it.copy(permissionDenied = false, error = null) }
        return token
    }

    fun permissionResult(token: Long, granted: Boolean) {
        val pending = pendingPermission ?: return
        if (pending.token != token || pending.revision != revision() || token != generation) return
        pendingPermission = null
        if (!granted) { _state.update { it.copy(permissionDenied = true) }; return }
        val state = _state.value
        if (!state.visible || !state.canStart || !connected() || job != null || catalogRevision != revision()) return
        val model = state.models.firstOrNull { it.model == state.selected && it.available } ?: return
        val config = revision()
        val target = codingTarget
        val initialSpeaker = preCallSpeaker
        val identity = VoiceCallIdentity(java.util.UUID.randomUUID().toString(), token)
        val trace = VoiceTrace(VoiceStage.CALL_SETUP)
        activeIdentity = identity
        startText = pending.text?.let { StartText(identity, it) }
        fun current() = activeIdentity == identity && generation == token && revision() == config &&
            connected() && _state.value.visible
        // Publish the input gate before the media operation can open either transport.
        _muted.value = preCallMuted
        _state.update { it.copy(phase = VoicePhase.CONNECTING, transcript = emptyList(), backendAnswers = emptyList(),
            error = null, codingProblem = null,
            callGeneration = token, textSentCount = 0,
            playbackLimited = false, textSending = false, textProblem = null, assistantWorking = false,
            liveStandby = false, liveCommandsReady = true, liveResponsesUnavailable = false,
            muted = preCallMuted, speaker = initialSpeaker, speakerAvailable = false, headphones = false,
            startTextPending = startText != null) }
        fun finishCall(owner: Job) {
            // stop() advances generation while audio teardown is still in progress. Release
            // only this operation's state, without letting stale cleanup touch a newer call.
            if (job !== owner) return
            execution?.invalidate()
            activeIdentity = null
            _audioLevels.value = dev.minios.ocremote.data.voice.VoiceAudioLevels()
            textRequestId = null
            appendTranscript = null
            appendBackend = null
            startText = null
            job = null
            _muted.value = preCallMuted
            _state.update { it.copy(phase = VoicePhase.IDLE, muted = preCallMuted, speaker = preCallSpeaker,
                speakerAvailable = false, headphones = false, pendingPermissions = emptyList(),
                pendingQuestions = emptyList(), textSending = false, assistantWorking = false,
                liveStandby = false, liveCommandsReady = true, startTextPending = false, liveResponsesUnavailable = false,
                textProblem = if (it.textSending) VoiceTextProblem.UNCERTAIN else it.textProblem) }
        }
        val operation = scope.launch(trace, start = CoroutineStart.LAZY) {
            val owner = currentCoroutineContext().job
            try {
                coroutineScope {
                    val routeObservation = launch {
                        audioRoutes.state.collect { route ->
                            _state.update {
                                if (current() && it.phase == VoicePhase.ACTIVE) it.copy(
                                    speaker = route.output == VoiceAudioOutput.SPEAKER,
                                    speakerAvailable = route.canToggle, headphones = route.output == VoiceAudioOutput.EXTERNAL,
                                ) else it
                            }
                        }
                    }
                    val watchdog = launch {
                        delay(60_000)
                        if (_state.value.phase == VoicePhase.CONNECTING) throw VoiceFailure(VoiceFailure.Reason.CONNECTION,
                            VoiceDiagnostic(stage = trace.stage, fault = VoiceFault.TIMEOUT))
                    }
                    try {
                        val ready = {
                            if (current()) {
                                watchdog.cancel()
                                _state.update {
                                    if (!current() || it.phase != VoicePhase.CONNECTING) it else {
                                        val route = audioRoutes.state.value
                                        it.copy(phase = VoicePhase.ACTIVE,
                                            speaker = route.output == VoiceAudioOutput.SPEAKER,
                                            speakerAvailable = route.canToggle, headphones = route.output == VoiceAudioOutput.EXTERNAL,
                                            modelCallStatus = it.modelCallStatus + (model.model to VoiceModelCallStatus.CONNECTED))
                                    }
                                }
                            }
                        }
                        val history = dev.minios.ocremote.data.voice.VoiceTranscript()
                        val transcript: (VoiceTranscriptUpdate) -> Unit = { update ->
                            synchronized(history) {
                                if (current()) {
                                    val messages = history.accept(update)
                                    val backend = history.backendAnswers()
                                    _state.update { if (current()) it.copy(transcript = messages, backendAnswers = backend) else it }
                                }
                            }
                        }
                        appendTranscript = transcript
                        appendBackend = identity to { event: dev.minios.ocremote.data.voice.VoiceBackendAnswer ->
                            synchronized(history) {
                                if (current()) {
                                    history.acceptBackend(event)
                                    val backend = history.backendAnswers()
                                    _state.update { if (current()) it.copy(backendAnswers = backend) else it }
                                }
                            }
                        }
                        val sendOnReady = startText?.takeIf { it.call == identity }?.let { queued ->
                            launch {
                                // Readiness may originate off Main or follow the ACTIVE transition.
                                _state.first { it.phase == VoicePhase.ACTIVE && it.liveCommandsReady }
                                if (current() && startText === queued) {
                                    cancelStartText() // One attempt, even when enqueue fails or ACK is lost.
                                    if (submitText(queued.text)) onStartTextSubmitted?.invoke(identity)
                                }
                            }
                        }
                        try {
                            if (target == null) {
                                call(model, state.transport, state.instructions, initialSpeaker, ::current, ready, transcript)
                            } else {
                                val runner = execution ?: throw VoiceFailure(VoiceFailure.Reason.UNSUPPORTED)
                                runner.run(VoiceExecutionCall(target, identity, model, state.transport, state.instructions,
                                    initialSpeaker, ::current, ready, transcript,
                                    { event ->
                                        if (current() && event.call == identity && event.serverId == target.serverId &&
                                            event.sessionId == target.sessionId)
                                            _state.update { it.copy(pendingPermissions = event.requests.permissions,
                                                pendingQuestions = event.requests.questions) }
                                    },
                                    { scope.launch { if (current()) stop() } }))
                            }
                        } finally { sendOnReady?.cancel() }
                    } finally { watchdog.cancel(); routeObservation.cancel() }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { failure(e, ::current, trace, identity.id, state.credentialSource,
                VoiceEngine.of(model.model), state.transport, target != null) }
            finally { finishCall(owner) }
        }
        job = operation
        // If End/ON_STOP cancels an admitted permission result before the dispatched body
        // starts, its finally block cannot run. Still restore the owner's idle draft/settings.
        operation.invokeOnCompletion { cause ->
            if (cause is CancellationException) scope.launch { finishCall(operation) }
        }
        operation.start()
    }

    fun notificationsDenied(token: Long) {
        val pending = pendingPermission ?: return
        if (pending.token != token || pending.revision != revision() || token != generation) return
        pendingPermission = null
        _state.update { it.copy(error = VoiceFailure.Reason.NOTIFICATIONS_REQUIRED) }
    }

    private fun failure(error: Exception, current: () -> Boolean, trace: VoiceTrace, correlation: String,
        source: VoiceCredentialSource, engine: VoiceEngine?, transport: String, coding: Boolean) {
        if (!current()) return
        // One correlated diagnostic record; model identity is restricted to fixed public IDs.
        val known = _state.value.selected?.takeIf { dev.minios.ocremote.data.voice.supportedLivePhoneModel(it) }
            ?: engine?.family
        val modelFields = if (engine == null) "" else " model=$known modelResult=${voiceModelCallFailure(error).name}"
        reportFailure(voiceFailureLog(error, trace, correlation, source, engine, transport, coding) + modelFields)
        if (error is VoiceDelegationFailure) {
            _state.update { it.copy(codingProblem = error.reason.codingProblem(), error = null) }
            return
        }
        val reason = voiceFailure(error, trace.stage).reason
        _state.update { state -> state.copy(error = reason,
            modelCallStatus = if (engine == null || state.selected == null) state.modelCallStatus
                else state.modelCallStatus + (state.selected to voiceModelCallFailure(error))) }

    }
}

internal fun VoiceDelegationFailure.Reason.codingProblem() = when (this) {
    VoiceDelegationFailure.Reason.TARGET_BUSY -> VoiceCodingProblem.BUSY
    VoiceDelegationFailure.Reason.TARGET_DELETED -> VoiceCodingProblem.DELETED
    VoiceDelegationFailure.Reason.TARGET_CHANGED, VoiceDelegationFailure.Reason.STALE_SCOPE -> VoiceCodingProblem.CHANGED
    VoiceDelegationFailure.Reason.UNSUPPORTED -> VoiceCodingProblem.UNSUPPORTED
    VoiceDelegationFailure.Reason.NETWORK, VoiceDelegationFailure.Reason.AUTH -> VoiceCodingProblem.UNAVAILABLE
    VoiceDelegationFailure.Reason.TIMEOUT -> VoiceCodingProblem.TIMEOUT
    VoiceDelegationFailure.Reason.UNCERTAIN_ADMISSION -> VoiceCodingProblem.UNCERTAIN
    VoiceDelegationFailure.Reason.AMBIGUOUS_REPLY -> VoiceCodingProblem.REPLY_UNCERTAIN
    else -> VoiceCodingProblem.FAILED
}
internal interface VoiceExecutionRunner {
    fun isCurrent(target: VoiceCodingTarget): Boolean
    fun invalidate()
    suspend fun run(call: VoiceExecutionCall)
}

internal class VoiceExecutionCall(
    val target: VoiceCodingTarget,
    val identity: VoiceCallIdentity,
    val model: VoiceModel,
    val transport: String,
    val instructions: String,
    val speaker: Boolean,
    val current: () -> Boolean,
    val ready: () -> Unit,
    val transcript: (VoiceTranscriptUpdate) -> Unit,
    val input: (VoiceDelegationInputEvent) -> Unit,
    val end: () -> Unit,
)
