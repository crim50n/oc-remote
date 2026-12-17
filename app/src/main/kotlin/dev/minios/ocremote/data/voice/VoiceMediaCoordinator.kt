package dev.minios.ocremote.data.voice

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.serialization.json.*
import dev.minios.ocremote.logging.AppLogger as Log
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * One owner per controller/ViewModel, not per media connection. No credentials or target lookup.
 * A rebind invalidates old delivery and retains the bridge/replay ledger; it never migrates an old
 * provider call ID or replays an uncertain prompt onto the replacement connection.
 */
internal class VoiceMediaCoordinator(
    scope: CoroutineScope,
    private val repository: VoiceDelegationRepository,
    private val protocol: VoiceDelegationProtocol,
    timeoutMs: Long = VOICE_CODING_WAIT_MS,
    pollMs: Long = 750,
    now: () -> Long = { System.nanoTime() / 1_000_000 },
    private val report: (String) -> Unit = { Log.e("Voice", it) },
) : AutoCloseable {
    private val active = AtomicReference<VoiceMediaAttachment?>()
    private val claims = linkedMapOf<Pair<VoiceCallIdentity, String>, Pair<Long, String>>()
    private var sequence = 0L
    private val bridge = VoiceDelegationBridge(scope, repository, protocol,
        deliver = { call, events -> active.get()?.takeIf { it.call == call }?.output(events) == true },
        inputChanged = { event -> active.get()?.takeIf { it.call == event.call }?.input(event) },
        timeoutMs = timeoutMs, pollMs = pollMs, now = now)
    private val clock = now
    val state = bridge.state

    fun attach(
        call: VoiceCallIdentity,
        target: VoiceCodingTarget?,
        engine: VoiceEngine,
        transport: String,
        current: () -> Boolean,
        input: (VoiceDelegationInputEvent) -> Unit,
        end: () -> Unit,
        reasoning: VoiceReasoningAgent? = null,
        resolveTarget: (suspend () -> VoiceCodingTarget)? = null,
        codingCurrent: () -> Boolean = { true },
        textResult: (VoiceTextResult) -> Unit = {},
        backendModelLabel: String = "",
        embeddedResponses: VoiceLiveResponsesConfig? = null,
        backendAnswer: (VoiceBackendAnswer) -> Unit = {},
    ): VoiceMediaAttachment {
        if (!voiceRouteCapabilities(engine, transport).delegation)
            throw VoiceFailure(VoiceFailure.Reason.UNSUPPORTED)
        // Never recover a missing reasoning configuration by reverting Live to automatic coding.
        if (engine == VoiceEngine.LIVE && reasoning == null && embeddedResponses == null)
            throw VoiceFailure(VoiceFailure.Reason.UNSUPPORTED)
        if (!current()) throw CancellationException("Voice call invalidated")
        close()
        require(embeddedResponses == null || engine == VoiceEngine.LIVE && reasoning == null)
        require(target != null || engine == VoiceEngine.LIVE && (reasoning != null || embeddedResponses != null))
        val owner = target?.let { bridge.bind(call, it, engine, codingCurrent) }
        val generation = synchronized(claims) { ++sequence }
        return VoiceMediaAttachment(call, engine, owner, bridge, protocol, clock, current,
            { target == null || repository.isCurrent(target) }, input, end,
            claim = { tool ->
                val fingerprint = listOf(tool.name, tool.responseId, tool.delegationId,
                    tool.arguments).joinToString("\u0000")
                synchronized(claims) {
                    val key = call to tool.id
                    val previous = claims[key]
                    if (previous != null) previous == (generation to fingerprint)
                    else if (claims.size >= 256) false
                    else { claims[key] = generation to fingerprint; true }
                }
            },
            detached = { attachment ->
                active.compareAndSet(attachment, null)
                attachment.codingBinding()?.let(bridge::invalidate)
            },
            report = report,
            reasoning = reasoning,
            resolveTarget = resolveTarget,
            codingCurrent = codingCurrent,
            textResult = textResult,
            backendModelLabel = backendModelLabel,
            backendAnswer = backendAnswer,
            embeddedResponses = embeddedResponses,
        ).also { active.set(it) }
    }

    fun submitText(call: VoiceCallIdentity, id: String, text: String): Boolean =
        active.get()?.takeIf { it.call == call }?.submitText(id, text) == true

    fun isCurrent(target: VoiceCodingTarget) = repository.isCurrent(target)
    fun retireCoding() { active.get()?.retireCoding() }
    override fun close() { active.getAndSet(null)?.close() }
}

/**
 * One media generation. [pump] is the single writer/turn gate; bridge callbacks only enqueue.
 * A successful output enqueue is not a provider ACK. Any send/fatal error/overflow closes the attachment;
 * no partial output batch is retried. Callbacks must not reenter the coordinator.
 * Captured coding-target validity is part of the lease, independently of media-source validity.
 * The idle receive checks it at most every second; a latched enqueue failure bypasses the queue.
 */
internal class VoiceMediaAttachment internal constructor(
    val call: VoiceCallIdentity,
    private val engine: VoiceEngine,
    @Volatile private var binding: VoiceDelegationBinding?,
    private val bridge: VoiceDelegationBridge,
    private val protocol: VoiceDelegationProtocol,
    private val now: () -> Long,
    private val current: () -> Boolean,
    private val targetCurrent: () -> Boolean,
    private val onInput: (VoiceDelegationInputEvent) -> Unit,
    private val onEnd: () -> Unit,
    private val claim: (VoiceDelegationToolCall) -> Boolean,
    private val detached: (VoiceMediaAttachment) -> Unit,
    private val report: (String) -> Unit,
    private val reasoning: VoiceReasoningAgent? = null,
    private val resolveTarget: (suspend () -> VoiceCodingTarget)? = null,
    private val codingCurrent: () -> Boolean = { true },
    private val textResult: (VoiceTextResult) -> Unit = {},
    private val backendModelLabel: String = "",
    private val backendAnswer: (VoiceBackendAnswer) -> Unit = {},
    private val embeddedResponses: VoiceLiveResponsesConfig? = null,
) : AutoCloseable {
    private sealed interface Command {
        class Raw(val root: JsonObject, val rejection: VoiceClientRejection?) : Command
        class Text(val id: String, val text: String) : Command
        class View(val location: VoiceAppLocation) : Command
        class Background(val notice: VoiceBackgroundTaskNotice) : Command
        class Output(val events: List<JsonObject>) : Command
        class Input(val event: VoiceDelegationInputEvent) : Command
        class Reason(val id: String, val input: VoiceReasoningInput) : Command
        class Reasoned(val id: String, val decision: VoiceReasoningDecision?) : Command
        class Resume(val id: String, val run: suspend () -> VoiceReasoningDecision) : Command
        class EmbeddedRound(val value: VoiceLiveResponsesCoordinator.Round) : Command
        class EmbeddedOutput(val value: VoiceLiveResponsesCoordinator.Round, val outputs: List<String>) : Command
    }
    private class Tool(val call: VoiceDelegationToolCall) {
        var dispatched = false
        var output: JsonObject? = null
        var pendingInput: VoiceDelegationInputEvent? = null
    }
    private class Turn(val id: String, var delegation: String?, val started: Long) {
        var lastProgress = started
        val tools = linkedMapOf<String, Tool>()
        var finished = false
        var completed = false
        var sent = false
        var discarded = false
    }
    private class Continuation(
        val turn: Turn,
        val requestId: String,
        val outputIds: Set<String>,
        val started: Long,
    ) {
        var responseId: String? = null
        var ended = false
    }
    private val closed = AtomicBoolean()
    private val writes = Any()
    private val started = AtomicBoolean()
    private val _working = kotlinx.coroutines.flow.MutableStateFlow(false)
    val working: kotlinx.coroutines.flow.StateFlow<Boolean> = _working
    private fun updateVisualActivity() = synchronized(writes) {
        _working.value = isCurrent && if (embedded != null) embedded.working else if (client != null) {
            client.phases().any { (phase, count) -> count > 0 && phase in setOf(
                VoiceLiveClientCoordinator.Phase.SETTLING, VoiceLiveClientCoordinator.Phase.REASONING,
                VoiceLiveClientCoordinator.Phase.DISPATCHED, VoiceLiveClientCoordinator.Phase.QUEUED,
                VoiceLiveClientCoordinator.Phase.SENT) }
        } else pendingTexts.isNotEmpty() || turns.values.any { !it.discarded &&
            (!it.finished || it.tools.values.any { tool -> tool.dispatched && tool.output == null }) }
    }
    private val commands = Channel<Command>(128)
    private val pendingTexts = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val textIds = linkedSetOf<String>()
    private fun completeText(result: VoiceTextResult) {
        if (pendingTexts.remove(result.id)) textResult(result)
    }
    private val realtimeText = if (engine == VoiceEngine.REALTIME) VoiceRealtimeTextInput(now, ::completeText) else null
    // Independent of the bounded command queue. Atomic latching cannot resume an Unconfined pump,
    // acquire its write lock, or reenter close/callbacks under the bridge's delivery lock.
    // The pump checks before/after every receive, including its always-active 1s idle deadline.
    private val failure = AtomicReference<VoiceFailure.Reason?>()
    private val wire = VoiceToolProtocol(protocol)
    private val turns = linkedMapOf<String, Turn>()
    // One continuation per sent turn, bounded by the existing 128-turn ledger. Retain ended
    // requests as tombstones: repeated/late provider rejections must not affect a newer round.
    private val continuations = linkedMapOf<String, Continuation>()
    private val retiredDelegations = linkedSetOf<String>()
    private var rejectUnroutedResponses = false
    private var waitingForResponse: Continuation? = null
    private var recognizedTerminals = 0
    private var completedTerminals = 0
    private var ignoredResponseEvents = 0
    private var outboundBatchesAttempted = 0
    private var outboundOutputs = 0
    private var outboundContinuations = 0
    private var missingRejections = 0
    private var unmatchedRejections = 0
    private var matchedRejections = 0
    private val liveEventKinds = mutableMapOf<VoiceLiveEventKind, Int>()
    private val liveEventShapes = mutableMapOf<VoiceJsonShape, Int>()
    private val liveItemShapes = mutableMapOf<VoiceJsonShape, Int>()
    private val liveArgumentShapes = mutableMapOf<VoiceJsonShape, Int>()
    private var liveFunctionItems = 0
    private var lastIgnoredEvent: VoiceLiveEventDiagnostic? = null
    val isCurrent get() = !closed.get() && failure.get() == null && current() && targetCurrent()
    private val reasoningJobs = java.util.concurrent.ConcurrentHashMap<String, Job>()
    private val codingPreparation = kotlinx.coroutines.sync.Mutex()
    private val codingRetired = AtomicBoolean()
    internal fun codingBinding() = synchronized(writes) { binding }
    internal fun retireCoding() {
        codingRetired.set(true)
        val owner = synchronized(writes) {
            clientInputs.values.forEach(::clearClientInput)
            clientInputs.clear()
            binding?.also { it.retire() }
        }
        owner?.let(bridge::invalidate)
    }
    private fun codingUsable(): Boolean {
        if (codingRetired.get()) return false
        if (!codingCurrent() || binding?.isValid() == false) {
            codingRetired.set(true)
            binding?.retire()
            return false
        }
        return true
    }
    private fun dispatch(tool: VoiceDelegationToolCall): VoiceDelegationDispatch =
        binding?.takeIf { codingUsable() }?.let { bridge.dispatch(it, tool) }
            ?: VoiceDelegationDispatch.Rejected(VoiceDelegationFailure.Reason.UNSUPPORTED)
    private val client = if (engine == VoiceEngine.LIVE && embeddedResponses == null) VoiceLiveClientCoordinator(call,
        { dispatch(it) }, { isCurrent }, now, claim = claim,
        reason = reasoning?.let { { id, input ->
            if (!commands.trySend(Command.Reason(id, input)).isSuccess)
                throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.CAPACITY)
        } },
        retireReasoning = { id -> reasoningJobs.remove(id)?.cancel() },
        codingCurrent = { codingUsable() },
        continueReasoning = { id, run ->
            if (!commands.trySend(Command.Resume(id, run)).isSuccess)
                throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.CAPACITY)
        }, typedResult = ::completeText, backendModelLabel = backendModelLabel,
        backendAnswer = backendAnswer) else null
    private val embedded = embeddedResponses?.let { config ->
        VoiceLiveResponsesCoordinator(config, { isCurrent }, now, claim,
            round = { value ->
                if (!commands.trySend(Command.EmbeddedRound(value)).isSuccess)
                    throw VoiceFailure(VoiceFailure.Reason.PROTOCOL)
            }, typedResult = ::completeText, backendAnswer = backendAnswer, report = report)
    }
    private var userFragments = 0
    private var assistantFragments = 0
    private var clientDelegations = 0
    private var lastClientPhases = emptyMap<VoiceLiveClientCoordinator.Phase, Int>()
    private fun traceClient(stage: String) {
        // Fixed stage names, counts and our own call UUID only; never transcript, target, key or provider payload.
        Log.i("VoiceCascade", "stage=$stage call=${diagnosticCall()} userFragments=$userFragments" +
            " assistantFragments=$assistantFragments delegations=$clientDelegations phases=${client?.phases().orEmpty()}")
    }
    private val clientInputs = linkedMapOf<String, VoiceDelegationInputEvent>()
    internal fun clientPhases() = synchronized(writes) { client?.phases().orEmpty() }

    fun session(base: JsonObject, liveModel: String = DEFAULT_PHONE_LIVE_MODEL): JsonObject =
        embeddedResponses?.session(base, liveModel) ?: protocol.session(engine, base)

    fun submitText(id: String, text: String): Boolean = synchronized(writes) {
        if (!started.get() || !isCurrent || !validVoiceText(text) || id.length !in 1..128 ||
            pendingTexts.isNotEmpty() || textIds.size >= 128 || id in textIds) return false
        textIds += id
        pendingTexts += id
        if (commands.trySend(Command.Text(id, text)).isSuccess) true
        else { pendingTexts.remove(id); false }
    }

    /** Queue a passive view delta for this already-running call; never creates an audio session. */
    fun viewedSessionChanged(location: VoiceAppLocation): Boolean {
        if (client == null && embedded == null || !isCurrent) return false
        // A full queue drops this optional hint. Never compromise media or retry ambiguously.
        return commands.trySend(Command.View(location)).isSuccess
    }

    /** Previous multi-session task resolved; the call's existing media writer owns delivery. */
    fun backgroundTaskNotice(notice: VoiceBackgroundTaskNotice): Boolean {
        if (client == null && embedded == null || !isCurrent) return false
        return commands.trySend(Command.Background(notice)).isSuccess
    }

    fun receive(root: JsonObject, rejection: VoiceClientRejection? = null) {
        if (!isCurrent) return
        if (!commands.trySend(Command.Raw(root, rejection)).isSuccess) throw VoiceFailure(VoiceFailure.Reason.PROTOCOL)
    }

    internal fun output(events: List<JsonObject>): Boolean {
        if (!isCurrent) return false
        if (resolveTarget != null && !codingUsable()) return false
        if (commands.trySend(Command.Output(events)).isSuccess) return true
        failure.compareAndSet(null, VoiceFailure.Reason.CONNECTION)
        return false
    }

    internal fun input(event: VoiceDelegationInputEvent) {
        if (resolveTarget != null && !codingUsable()) return
        if (isCurrent && !commands.trySend(Command.Input(event)).isSuccess) {
            failure.compareAndSet(null, VoiceFailure.Reason.PROTOCOL)
            throw VoiceFailure(VoiceFailure.Reason.PROTOCOL)
        }
    }

    /** Returns only on a remote End/closed generation; errors fail the owning media coroutine. */
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun pump(send: (List<JsonObject>) -> Boolean): Unit = coroutineScope {
        check(started.compareAndSet(false, true))
        if (client != null) synchronized(writes) { traceClient("media_started") }
        try {
            while (!closed.get() && current()) {
                updateVisualActivity()
                failure.get()?.let { throw VoiceFailure(it) }
                if (!targetCurrent()) throw VoiceFailure(VoiceFailure.Reason.CONNECTION)
                // The timeout also checks target validity with NO incoming provider/bridge events.
                // A failed terminal enqueue is latched outside that queue and cannot be lost when
                // buffered commands drain before it is observed. No provider wakeup is required.
                // Select the idle tick atomically with dequeue. A cancellable withTimeout receive
                // can remove a terminal/tool frame, then lose it to prompt timeout cancellation.
                val command = select<Command?> {
                    commands.onReceiveCatching { it.getOrNull() }
                    onTimeout(if (client != null || embedded != null) 250 else 1000) { null }
                }
                failure.get()?.let { throw VoiceFailure(it) }
                if (closed.get() || !current()) break
                if (!targetCurrent()) throw VoiceFailure(VoiceFailure.Reason.CONNECTION)
                when (command) {
                    is Command.Background -> {
                        if ((client != null || embedded != null) && isCurrent) synchronized(writes) {
                            if (isCurrent) {
                                val event = VoiceLiveClientProtocol().backgroundTaskNotice(command.notice)
                                // A previous coding result is context, never a new coding prompt.
                                // A failed append is not replayed; exact task status remains queryable.
                                if (!send(listOf(event))) report("Background task notice could not be delivered")
                            }
                        }
                    }
                    is Command.View -> {
                        if ((client != null || embedded != null) && isCurrent) synchronized(writes) {
                            if (isCurrent) {
                                val events = embedded?.let { listOf(it.contextUpdate()) }
                                    ?: VoiceLiveClientProtocol().viewedSessionContextEvents(command.location)
                                // All context deltas use the existing serialized media pump.
                                // Failure is not retried and never touches coding admission.
                                if (!send(events)) report("Voice view context update not delivered")
                            }
                        }
                    }
                    is Command.Text -> synchronized(writes) {
                        val accepted = if (!isCurrent) false else if (embedded != null)
                            embedded.typed(command.id, command.text)
                        else if (client != null) client.typed(command.id, command.text)
                        else realtimeText?.queue(command.id, command.text) == true
                        if (!accepted) completeText(VoiceTextResult.Failed(command.id, VoiceTextProblem.FAILED))
                    }
                    is Command.EmbeddedRound -> {
                        val value = command.value
                        val jobId = "embedded_" + value.responseId
                        if (reasoningJobs.size >= 8 || reasoningJobs.containsKey(jobId))
                            throw VoiceFailure(VoiceFailure.Reason.PROTOCOL)
                        val job = launch(start = CoroutineStart.LAZY) {
                            val outputs = value.calls.map { tool ->
                                try {
                                    val arguments = protocol.arguments(tool.arguments)
                                    requireNotNull(embeddedResponses).execute(tool.name, arguments, value.input)
                                        .also { require(it.length <= VoiceAssistantProtocol.MAX_RESULT) }
                                } catch (e: CancellationException) { throw e }
                                catch (e: VoiceDelegationFailure) { VoiceAssistantProtocol.error(e.reason.name.lowercase()) }
                                catch (e: Exception) {
                                    report("Embedded Live native tool failed " + voiceDiagnostic(e).fields())
                                    VoiceAssistantProtocol.error("tool_failed")
                                }
                            }
                            if (isCurrent && !commands.trySend(Command.EmbeddedOutput(value, outputs)).isSuccess)
                                failure.compareAndSet(null, VoiceFailure.Reason.PROTOCOL)
                        }
                        reasoningJobs[jobId] = job
                        job.start()
                    }
                    is Command.EmbeddedOutput -> {
                        reasoningJobs.remove("embedded_" + command.value.responseId)
                        synchronized(writes) { if (isCurrent) embedded?.completed(command.value, command.outputs) }
                    }
                    is Command.Reason, is Command.Resume -> {
                        val id = if (command is Command.Reason) command.id else (command as Command.Resume).id
                        if (synchronized(writes) {
                            if (command is Command.Reason) client?.beginReasoning(id) != true
                            else client?.reasoningCurrent(id) != true
                        }) continue
                        if (reasoningJobs.containsKey(id)) throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.PROTOCOL)
                        if (reasoningJobs.size >= 8) {
                            report("Voice assistant queue full; no request submitted")
                            synchronized(writes) { client?.reasoned(id, VoiceReasoningDecision.Answer(
                                "The assistant is still handling earlier requests. This request was not submitted. Please wait for the pending result.",
                                fromBackend = false)) }
                            continue
                        }
                        synchronized(writes) { traceClient(if (command is Command.Reason) "assistant_started" else "assistant_resumed") }
                        val job = launch(start = CoroutineStart.LAZY) {
                            val decision = try {
                                withTimeout(120_000) {
                                    val result = if (command is Command.Reason) requireNotNull(reasoning).decide(command.input)
                                        else (command as Command.Resume).run()
                                    if (result is VoiceReasoningDecision.Delegate && resolveTarget != null) {
                                        try {
                                        codingPreparation.lock()
                                        try {
                                            if (!codingUsable())
                                                throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.STALE_SCOPE)
                                            if (codingBinding() == null) {
                                                val target = resolveTarget.invoke()
                                                synchronized(writes) {
                                                    if (!isCurrent) throw CancellationException("Voice call ended")
                                                    if (!codingUsable())
                                                        throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.STALE_SCOPE)
                                                    binding = bridge.bind(call, target, engine, codingCurrent)
                                                }
                                            }
                                        } finally { codingPreparation.unlock() }
                                        } catch (e: VoiceDelegationFailure) {
                                            // A failed lazy target resolution is a real tool result too. Release the
                                            // assistant's suspended round so subsequent questions cannot deadlock.
                                            val continuation = result.resume ?: throw e
                                            return@withTimeout continuation(VoiceAssistantProtocol.error(e.reason.name.lowercase()))
                                        }
                                    }
                                    result
                                }
                            } catch (_: TimeoutCancellationException) {
                                report("Voice reasoning request timed out; no automatic retry")
                                null
                            } catch (e: CancellationException) { throw e }
                            catch (e: Exception) {
                                report("Voice reasoning request failed; no automatic retry ${voiceDiagnostic(e).fields()}")
                                null
                            }
                            if (isCurrent && !commands.trySend(Command.Reasoned(id, decision)).isSuccess)
                                failure.compareAndSet(null, VoiceFailure.Reason.PROTOCOL)
                        }
                        reasoningJobs[id] = job
                        job.start()
                    }
                    is Command.Reasoned -> {
                        reasoningJobs.remove(command.id)
                        synchronized(writes) { if (isCurrent) {
                            client?.reasoned(command.id, command.decision)
                            traceClient(when (command.decision) {
                                is VoiceReasoningDecision.Answer -> if (command.decision.sessionBound) "session_answer" else "assistant_answer"
                                is VoiceReasoningDecision.Delegate -> "coding_requested"
                                null -> "assistant_failed"
                            })
                        } }
                    }
                    is Command.Raw -> {
                        val root = command.root
                        if (realtimeText?.receive(root) == true) continue
                        val rejection = command.rejection
                            ?: voiceClientRejection(engine, root, allowLiveRejections = true)
                        if (rejection != null) {
                            if (embedded != null) synchronized(writes) {
                                if (isCurrent) {
                                    val matched = embedded.reject(rejection)
                                    report("Embedded Live event rejected matched=$matched ${rejection.diagnostic.fields()}")
                                }
                            } else if (client != null) synchronized(writes) {
                                if (isCurrent) {
                                    val matched = client.reject(rejection)
                                    report("Live client append rejected call=${diagnosticCall()} matched=$matched" +
                                        " ${rejection.correlation.fields()} ${rejection.diagnostic.fields()}")
                                }
                            } else reject(rejection)
                        }
                        else {
                            if (root["type"] == JsonPrimitive("session.closed")) return@coroutineScope
                            if (embedded != null) {
                                synchronized(writes) { if (isCurrent) embedded.receive(root) }
                            } else if (client != null) {
                                synchronized(writes) { if (isCurrent) {
                                    when (root["type"]) {
                                        JsonPrimitive("session.input_transcript.delta") -> userFragments = increment(userFragments)
                                        JsonPrimitive("session.output_transcript.delta") -> assistantFragments = increment(assistantFragments)
                                        JsonPrimitive("session.delegation.created") -> clientDelegations = increment(clientDelegations)
                                        else -> Unit
                                    }
                                    client.receive(root)
                                    if (root["type"] == JsonPrimitive("session.delegation.created")) traceClient("delegation_received")
                                } }
                                continueClient(send)
                                continue
                            }
                            if (embedded != null) {
                                continueEmbedded(send)
                                continue
                            }
                            val shape = if (engine == VoiceEngine.LIVE &&
                                root["type"] == JsonPrimitive("response.event")) voiceLiveEventDiagnostic(root) else null
                            shape?.let {
                                liveEventKinds[it.kind] = increment(liveEventKinds[it.kind] ?: 0)
                                liveEventShapes[it.eventShape] = increment(liveEventShapes[it.eventShape] ?: 0)
                                liveItemShapes[it.itemShape] = increment(liveItemShapes[it.itemShape] ?: 0)
                                liveArgumentShapes[it.argumentsShape] = increment(liveArgumentShapes[it.argumentsShape] ?: 0)
                                if (it.functionItem) liveFunctionItems = increment(liveFunctionItems)
                            }
                            val event = wire.decode(engine, root)
                            if (event == null && shape != null) {
                                ignoredResponseEvents = increment(ignoredResponseEvents)
                                lastIgnoredEvent = shape
                            }
                            if (event != null && !handleEvent(event)) return@coroutineScope
                        }
                    }
                    is Command.Output -> {
                        if (resolveTarget != null && !codingUsable()) continue
                        if (client != null) synchronized(writes) {
                            if (isCurrent) {
                                client.output(command.events)
                                val id = command.events.single()["delegation_id"]!!.jsonPrimitive.content
                                clientInputs.remove(id)?.let(::clearClientInput)
                                clientInputs.values.lastOrNull()?.let(::notifyInput)
                            }
                        } else outputReceived(command.events)
                    }
                    is Command.Input -> {
                        if (resolveTarget != null && !codingUsable()) continue
                        if (client != null) {
                            synchronized(writes) {
                                if (isCurrent) {
                                    if (!client.owns(command.event) ||
                                        command.event.serverId != binding?.target?.serverId ||
                                        command.event.sessionId != binding?.target?.sessionId)
                                        throw VoiceFailure(VoiceFailure.Reason.PROTOCOL)
                                    if (command.event.requests.isEmpty) clientInputs.remove(command.event.toolCallId)
                                    else clientInputs[command.event.toolCallId] = command.event
                                    notifyInput(command.event)
                                }
                            }
                            continueClient(send)
                            continue
                        }
                        val turn = turns.values.firstOrNull { command.event.toolCallId in it.tools }
                            ?: throw VoiceFailure(VoiceFailure.Reason.PROTOCOL)
                        val tool = turn.tools.getValue(command.event.toolCallId)
                        if (!turn.discarded && tool.output == null) {
                            tool.pendingInput = command.event.takeUnless { it.requests.isEmpty }
                            notifyInput(command.event)
                        }
                    }
                    null -> Unit
                }
                if (embedded != null) {
                    continueEmbedded(send)
                    continue
                }
                if (client != null) {
                    continueClient(send)
                    continue
                }
                val waiting = waitingForResponse
                val unfinished = turns.values.firstOrNull {
                    !it.finished && now() - (if (engine == VoiceEngine.REALTIME) it.lastProgress else it.started) >= 60_000
                }
                // Live and continuation deadlines stay unchanged. Realtime audio can legitimately
                // stream/play for over a minute; its unfinished-response guard measures inactivity.
                if (waiting != null && now() - waiting.started >= 60_000)
                    deadline(VoiceWatchdog.WAITING_CONTINUATION, now() - waiting.started)
                if (unfinished != null)
                    deadline(VoiceWatchdog.UNFINISHED_RESPONSE,
                        now() - if (engine == VoiceEngine.REALTIME) unfinished.lastProgress else unfinished.started)
                realtimeText?.tick()
                if (realtimeText?.waitingForResponse != true) flush(send)
                synchronized(writes) {
                    if (isCurrent) realtimeText?.flush(canCreate = waitingForResponse == null &&
                        turns.values.none { !it.finished || it.completed && it.tools.isNotEmpty() && !it.sent }, send = send)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val error = if (e is VoiceDelegationFailure) VoiceFailure(when (e.reason) {
                VoiceDelegationFailure.Reason.UNSUPPORTED -> VoiceFailure.Reason.UNSUPPORTED
                VoiceDelegationFailure.Reason.DELIVERY -> VoiceFailure.Reason.CONNECTION
                else -> VoiceFailure.Reason.PROTOCOL
            }, voiceDiagnostic(e, VoiceStage.DELEGATION_MEDIA)) else e
            // ERROR, not DEBUG: the existing phone logcat/export path must retain the final
            // flow/admission evidence. Never format the exception or any ledger entry itself.
            report("Voice media failure call=${diagnosticCall()} engine=${engine.name} ${diagnosticFields()}" +
                " ${voiceDiagnostic(error, VoiceStage.DELEGATION_MEDIA).fields()}")
            throw error
        } finally {
            if (client != null) synchronized(writes) { traceClient("media_ended") }
            try { clearPendingInput() } finally { close() }
        }
    }

    private fun continueEmbedded(send: (List<JsonObject>) -> Boolean) = synchronized(writes) {
        if (isCurrent) {
            embedded?.tick()
            embedded?.flush { events -> isCurrent && send(events) }
        }
    }

    /** The same writer/generation gate serializes client state, send and external close. */
    private fun continueClient(send: (List<JsonObject>) -> Boolean) = synchronized(writes) {
        if (isCurrent) {
            val active = requireNotNull(client)
            active.tick()
            val phases = active.phases()
            if (phases != lastClientPhases) {
                lastClientPhases = phases
                traceClient("phase_changed")
            }
            active.flush { events ->
                if (!isCurrent) false else {
                    outboundBatchesAttempted = increment(outboundBatchesAttempted)
                    val accepted = send(events)
                    if (accepted) outboundOutputs = increment(outboundOutputs, events.size)
                    accepted
                }
            }
        }
    }

    private fun clearClientInput(pending: VoiceDelegationInputEvent) {
        if (current()) {
            try {
                onInput(VoiceDelegationInputEvent(pending.call, pending.toolCallId, pending.serverId,
                    pending.sessionId, pending.promptId, VoicePendingRequests()))
            } catch (e: Exception) {
                Log.e("Voice", "Clearing Live client input state failed ${voiceDiagnostic(e, VoiceStage.CLEANUP).fields()}")
            }
        }
    }

    private fun handleEvent(event: VoiceToolEvent): Boolean {
        if (event is VoiceToolEvent.AudioProgress) {
            // Only an existing, unfinished exact response can advance its inactivity clock.
            // Missing/unrelated IDs and late audio cannot create/retarget tool rounds.
            turns[event.responseId]?.takeUnless { it.finished }?.lastProgress = now()
            return true
        }
        val previous = turns[event.responseId]
        if (previous?.delegation != null && event.delegationId != null && previous.delegation != event.delegationId)
            throw VoiceFailure(VoiceFailure.Reason.PROTOCOL)
        if (engine == VoiceEngine.LIVE) {
            if (previous?.discarded == true || event.delegationId in retiredDelegations) return true
            // After a rejected round, a new unbound response with no delegation cannot safely
            // be distinguished from that round's late frames. Require proven ownership.
            if (rejectUnroutedResponses && previous == null && event.delegationId == null)
                throw VoiceFailure(VoiceFailure.Reason.PROTOCOL)
        }
        val turn = turns[event.responseId] ?: run {
            if (turns.size >= 128) throw VoiceFailure(VoiceFailure.Reason.PROTOCOL)
            Turn(event.responseId, event.delegationId, now()).also { turns[it.id] = it }
        }
        if (turn.delegation != null && event.delegationId != null && turn.delegation != event.delegationId)
            throw VoiceFailure(VoiceFailure.Reason.PROTOCOL)
        if (turn.delegation == null) turn.delegation = event.delegationId
        val waiting = waitingForResponse
        // Live's nested response carries delegation_id, not the client request ID. Bind only
        // within that exact delegation, including when Created was omitted. Unattributed or
        // unrelated responses leave the original continuation deadline intact.
        if (!turn.finished && waiting != null && turn.id != waiting.turn.id &&
            (engine != VoiceEngine.LIVE || waiting.turn.delegation != null &&
                waiting.turn.delegation == turn.delegation)) {
            waiting.responseId = turn.id
            waitingForResponse = null
        }
        when (event) {
            is VoiceToolEvent.AudioProgress -> Unit // Handled before any turn creation/ownership logic.
            is VoiceToolEvent.Created -> Unit
            is VoiceToolEvent.Call -> add(turn, event.tool)
            is VoiceToolEvent.Finished -> {
                continuations.values.filter { it.responseId == turn.id }.forEach { it.ended = true }
                event.calls.forEach { add(turn, it) }
                if (turn.finished) {
                    if (turn.completed != event.completed) throw VoiceFailure(VoiceFailure.Reason.PROTOCOL)
                    return true
                }
                turn.finished = true
                turn.completed = event.completed
                recognizedTerminals = increment(recognizedTerminals)
                if (event.completed) completedTerminals = increment(completedTerminals)
                if (!event.completed) return true // Never execute calls from a failed/cancelled response.
                // End wins over newly collected coding work in the same provider turn.
                if (turn.tools.values.any { it.call.name == "end_voice_session" }) {
                    close()
                    onEnd()
                    return false
                }
                turn.tools.values.forEach { tool ->
                    tool.dispatched = true
                    when (val result = dispatch(tool.call)) {
                        is VoiceDelegationDispatch.Accepted -> Unit
                        is VoiceDelegationDispatch.Duplicate -> throw VoiceFailure(VoiceFailure.Reason.PROTOCOL)
                        is VoiceDelegationDispatch.Rejected ->
                            outputReceived(protocol.completion(tool.call, VoiceDelegationOutcome.Failed(result.reason)))
                    }
                }
            }
        }
        return true
    }

    private fun add(turn: Turn, call: VoiceDelegationToolCall) {
        val previous = turn.tools[call.id]
        if (previous != null) {
            if (previous.call.name != call.name || previous.call.arguments != call.arguments)
                throw VoiceFailure(VoiceFailure.Reason.PROTOCOL)
            return
        }
        if (turn.finished || turn.tools.size >= 32 || turns.values.any { it.tools.containsKey(call.id) } || !claim(call))
            throw VoiceFailure(VoiceFailure.Reason.PROTOCOL)
        turn.tools[call.id] = Tool(call)
    }

    private fun outputReceived(events: List<JsonObject>) {
        if (events.size != 2 || events.last()["type"] != JsonPrimitive("response.create"))
            throw VoiceFailure(VoiceFailure.Reason.PROTOCOL)
        val output = events.first()
        val expected = if (engine == VoiceEngine.LIVE) "response.item.create" else "conversation.item.create"
        if (output["type"] != JsonPrimitive(expected)) throw VoiceFailure(VoiceFailure.Reason.PROTOCOL)
        val id = ((output["item"] as? JsonObject)?.get("call_id") as? JsonPrimitive)?.content
            ?: throw VoiceFailure(VoiceFailure.Reason.PROTOCOL)
        val turn = turns.values.firstOrNull { id in it.tools }
            ?: throw VoiceFailure(VoiceFailure.Reason.PROTOCOL)
        if (turn.discarded) return // Discard a retired round's late result; never replay/re-admit.
        val tool = turn.tools.getValue(id)
        if (!tool.dispatched || tool.output != null) throw VoiceFailure(VoiceFailure.Reason.PROTOCOL)
        tool.output = output
        tool.pendingInput?.let {
            notifyInput(VoiceDelegationInputEvent(it.call, it.toolCallId, it.serverId, it.sessionId, it.promptId, VoicePendingRequests()))
            tool.pendingInput = null
        }
    }

    private fun notifyInput(event: VoiceDelegationInputEvent) = synchronized(writes) {
        if (isCurrent) onInput(event)
    }

    /** Clears only this still-current media owner's UI, even if its coding target just expired. */
    private fun clearPendingInput() = synchronized(writes) {
        clientInputs.values.forEach(::clearClientInput)
        clientInputs.clear()
        turns.values.forEach { turn ->
            turn.tools.values.forEach { tool ->
                val pending = tool.pendingInput
                tool.pendingInput = null
                if (pending != null && !closed.get() && current()) {
                    try {
                        onInput(VoiceDelegationInputEvent(pending.call, pending.toolCallId, pending.serverId,
                            pending.sessionId, pending.promptId, VoicePendingRequests()))
                    } catch (e: Exception) {
                        Log.e("Voice", "Clearing abandoned voice input state failed ${voiceDiagnostic(e, VoiceStage.CLEANUP).fields()}")
                    }
                }
            }
        }
    }

    private fun flush(send: (List<JsonObject>) -> Boolean): Boolean {
        if (!isCurrent || waitingForResponse != null || turns.values.any { !it.finished }) return false
        val turn = turns.values.firstOrNull {
            it.completed && !it.sent && it.tools.isNotEmpty() && it.tools.values.all { tool -> tool.output != null }
        } ?: return false
        turn.sent = true // Any partial send is uncertain, never replayed.
        val requestId = java.util.UUID.randomUUID().toString()
        val batch = turn.tools.values.map { requireNotNull(it.output) } + buildJsonObject {
            put("type", "response.create")
            put("event_id", requestId)
        }
        val outputIds = if (engine == VoiceEngine.LIVE) batch.dropLast(1).map { output ->
            (output["event_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?.takeIf { it.length in 1..256 } ?: throw VoiceFailure(VoiceFailure.Reason.PROTOCOL)
        }.toSet() else emptySet()
        if (engine == VoiceEngine.LIVE && (outputIds.size != turn.tools.size ||
                continuations.values.any { previous -> previous.requestId in outputIds ||
                    previous.outputIds.any { it in outputIds } }))
            throw VoiceFailure(VoiceFailure.Reason.PROTOCOL)
        val continuation = Continuation(turn, requestId, outputIds, now())
        continuations[requestId] = continuation
        waitingForResponse = continuation
        synchronized(writes) {
            if (!isCurrent) return false
            outboundBatchesAttempted = increment(outboundBatchesAttempted)
            if (!send(batch)) throw VoiceFailure(VoiceFailure.Reason.CONNECTION)
            // These count full local transport accepts, NOT provider ACKs. A failed/partial
            // batch has only an attempt count and is never retried.
            outboundOutputs = increment(outboundOutputs, batch.size - 1)
            outboundContinuations = increment(outboundContinuations)
        }
        return true
    }

    /**
     * Only a known Live request rejection reaches here. Resolve the exact sent client event, never a
     * current/last tool by guesswork. Rejection retires that delegation's provider continuation,
     * not admitted coding, unrelated delegations, or the call. Sent outputs stay spent.
     */
    private fun reject(rejection: VoiceClientRejection) {
        val id = rejection.requestId
        val owner = id?.let { key ->
            continuations[key] ?: continuations.values.firstOrNull { key in it.outputIds }
        }
        val match = when {
            id == null -> VoiceCorrelationMatch.MISSING.also { missingRejections = increment(missingRejections) }
            owner == null -> VoiceCorrelationMatch.UNMATCHED.also { unmatchedRejections = increment(unmatchedRejections) }
            else -> VoiceCorrelationMatch.MATCHED.also { matchedRejections = increment(matchedRejections) }
        }
        // An uncorrelated initial backend authorization failure cannot produce tool output.
        // Do not spend another 60s waiting, and never substitute a coding model/account.
        // Once any tool/continuation exists, or the provider identifies a client event,
        // preserve the existing round-owned nonfatal rejection policy.
        if (id == null && continuations.isEmpty() && turns.values.all { it.tools.isEmpty() } &&
            rejection.diagnostic.providerDetail?.reason == VoiceProviderReason.MODEL_ACCESS_DENIED) {
            throw VoiceFailure(VoiceFailure.Reason.MODEL_ACCESS_DENIED,
                rejection.diagnostic.copy(fault = VoiceFault.AUTH))
        }
        val disposition = when {
            owner == null -> VoiceRejectionDisposition.UNOWNED
            owner.ended -> VoiceRejectionDisposition.STALE
            else -> {
                owner.ended = true
                if (waitingForResponse === owner) waitingForResponse = null
                val response = owner.responseId?.let(turns::get)
                val delegation = response?.delegation ?: owner.turn.delegation
                delegation?.let { retiredDelegations += it }
                rejectUnroutedResponses = true
                turns.values.filter { turn ->
                    turn === owner.turn || turn === response || delegation != null && turn.delegation == delegation
                }.forEach { turn ->
                    turn.discarded = true
                    turn.finished = true
                    turn.completed = false
                    turn.sent = true
                }
                VoiceRejectionDisposition.ROUND_DISCARDED
            }
        }
        // Do not emit provider messages, raw event/call IDs, or envelope data.
        val diagnostic = rejection.diagnostic.copy(stage = rejection.diagnostic.stage ?: VoiceStage.DELEGATION_MEDIA)
        report("Live client event rejected call=${diagnosticCall()} engine=LIVE disposition=${disposition.name}" +
            " correlationMatch=${match.name} ${rejection.correlation.fields()} ${diagnosticFields()} ${diagnostic.fields()}")
        // An unrelated/missing ID changes no owner or timer. Existing response/tool deadlines
        // remain bounded. Unknown error classes never reach this path (parser fails closed).
    }

    private fun deadline(watchdog: VoiceWatchdog, elapsedMs: Long): Nothing =
        throw VoiceFailure(VoiceFailure.Reason.CONNECTION,
            VoiceDiagnostic(stage = VoiceStage.DELEGATION_MEDIA, fault = VoiceFault.TIMEOUT,
                watchdog = watchdog, elapsedMs = elapsedMs.coerceIn(0, 300_000)))

    /** Pump-thread-only snapshot; the bridge returns its own lock-consistent, binding-scoped counts. */
    private fun diagnosticFields(): String {
        val tools = turns.values.flatMap { it.tools.values }
        return "turns=${turns.size} unfinishedResponses=${turns.values.count { !it.finished }}" +
            " collectedTools=${tools.size} dispatchedTools=${tools.count { it.dispatched }}" +
            " recognizedTerminals=$recognizedTerminals completedTerminals=$completedTerminals" +
            " ignoredResponseEvents=$ignoredResponseEvents outboundBatchesAttempted=$outboundBatchesAttempted" +
            " outboundOutputs=$outboundOutputs outboundContinuations=$outboundContinuations" +
            " missingRejections=$missingRejections unmatchedRejections=$unmatchedRejections matchedRejections=$matchedRejections" +
            " ${binding?.let { bridge.diagnostics(it).fields() } ?: "codingBinding=none"}" +
            " liveEvents=${VoiceLiveEventKind.entries.filter { it in liveEventKinds }.joinToString(",") { "${it.name}:${liveEventKinds[it]}" }.ifEmpty { "-" }}" +
            " liveEventShapes=${shapeCounts(liveEventShapes)} liveItemShapes=${shapeCounts(liveItemShapes)}" +
            " liveArgumentShapes=${shapeCounts(liveArgumentShapes)} liveFunctionItems=$liveFunctionItems" +
            (lastIgnoredEvent?.let { " ${it.fields()}" } ?: "") +
            " clientPhases=${clientPhases().entries.joinToString(",") { "${it.key.name}:${it.value}" }.ifEmpty { "-" }}"
    }

    private fun shapeCounts(counts: Map<VoiceJsonShape, Int>) =
        VoiceJsonShape.entries.filter { it in counts }.joinToString(",") { "${it.name}:${counts[it]}" }.ifEmpty { "-" }

    private fun diagnosticCall() = call.id.takeIf { it.matches(Regex("[a-f0-9-]{36}")) } ?: "unassigned"
    private fun increment(value: Int, amount: Int = 1) = (value + amount).coerceAtMost(1_000_000)

    /** Publish the surviving audio owner at the same boundary that retires the embedded writer. */
    internal fun retireResponses(onRetiring: () -> Unit) {
        check(embedded != null)
        close(onRetiring)
    }

    override fun close() = close(null)

    private fun close(onRetiring: (() -> Unit)?) {
        val changed = synchronized(writes) {
            (!closed.get()).also { open ->
                if (open) {
                    onRetiring?.invoke()
                    closed.set(true)
                    _working.value = false
                    clientInputs.values.forEach(::clearClientInput)
                    clientInputs.clear()
                    client?.close()
                    embedded?.close()
                    pendingTexts.toList().forEach { completeText(VoiceTextResult.Failed(it, VoiceTextProblem.UNCERTAIN)) }
                }
            }
        }
        if (changed) {
            reasoningJobs.values.forEach { it.cancel() }
            reasoningJobs.clear()
            commands.cancel() // Discard old-generation buffered frames/results rather than draining them.
            detached(this)
        }
    }
}
