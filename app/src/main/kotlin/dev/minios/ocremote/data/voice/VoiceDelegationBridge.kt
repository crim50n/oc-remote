package dev.minios.ocremote.data.voice

import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonObject
import java.util.UUID

/** Explicit opt-in lease; the UI must first select/preflight a coding target and obtain user consent. */
internal class VoiceDelegationBinding internal constructor(
    val call: VoiceCallIdentity,
    val target: VoiceCodingTarget,
    val engine: VoiceEngine,
    private val originalLaunchCurrent: () -> Boolean = { true },
) {
    private val retired = java.util.concurrent.atomic.AtomicBoolean()
    fun isValid(): Boolean {
        if (retired.get()) return false
        if (!originalLaunchCurrent()) retired.set(true)
        return !retired.get()
    }
    fun retire() { retired.set(true) }
    override fun toString() = "VoiceDelegationBinding(redacted)"
}

/** Admission/text submission budget; accepted coding work is observed for the lifetime of its call. */
internal const val VOICE_CODING_WAIT_MS = 300_000L
private const val CODING_OBSERVATION_READ_MS = 30_000L

/**
 * Serialized admission, bounded concurrent result observers and pending FIFO, with a fail-closed
 * replay ledger. A follow-up can steer work while an earlier result is still pending.
 * Caller owns [scope]; no global scope or media/credential dependency.
 * Keep one coordinator across media/credential rebinds: rebuilding it loses process-local replay and
 * uncertain-admission quarantine. The ledger deliberately refuses new calls when full, never evicts
 * identities that could otherwise be replayed. No process-death recovery is claimed.
 *
 * [deliver] must synchronously validate its transport generation and enqueue the whole batch, never
 * suspend or call back into this bridge. Invalidation and enqueue are serialized under the same lock.
 * Acceptance means local enqueue, not provider acknowledgement or audible delivery. The transport
 * must gate response.create against provider response state (including other calls in that response),
 * preserve item-before-response order, and discard queued batches on generation invalidation.
 * Failed/partial enqueues are never automatically replayed.
 * [inputChanged] is a separate synchronous, generation-scoped app notification (also no reentry).
 * After admission it never closes the provider function call: keep that call pending until the one
 * terminal [deliver] batch. State remains authoritative if the notification consumer fails.
 *
 * Only an explicit session launch may bind a target. Speech alone never selects/retargets a session.
 */
internal class VoiceDelegationBridge(
    private val scope: CoroutineScope,
    private val repository: VoiceDelegationRepository,
    private val protocol: VoiceDelegationProtocol,
    private val deliver: (VoiceCallIdentity, List<JsonObject>) -> Boolean,
    private val inputChanged: (VoiceDelegationInputEvent) -> Unit,
    private val timeoutMs: Long = VOICE_CODING_WAIT_MS,
    private val pollMs: Long = 750,
    private val maxQueued: Int = 8,
    private val maxRequests: Int = 128,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
    private val promptId: () -> String = { "msg_${UUID.randomUUID()}" },
    private val maxAwaiting: Int = 8,
) {
    private class Entry(
        val binding: VoiceDelegationBinding,
        val target: VoiceCodingTarget,
        val tool: VoiceDelegationToolCall,
        val text: String,
        val deadline: Long,
        @Volatile var state: VoiceDelegationRequestState,
    ) {
        var job: Job? = null
        var queueExpiry: Job? = null
    }

    private val lock = Any()
    private val ledger = linkedMapOf<Pair<VoiceCallIdentity, String>, Entry>()
    private val queue = ArrayDeque<Entry>()
    private var binding: VoiceDelegationBinding? = null
    private var running: Entry? = null
    private val _state = MutableStateFlow(VoiceDelegationState())
    val state = _state.asStateFlow()

    /** Return only fixed phases/counts, scoped to the exact binding (including its tombstones). */
    internal fun diagnostics(owner: VoiceDelegationBinding): VoiceBridgeDiagnostic = synchronized(lock) {
        val states = ledger.values.filter { it.binding === owner }.map { it.state }
        VoiceBridgeDiagnostic(states.size, states.count { it.admissionAttempted }, states.count { it.admitted },
            // Match quarantineReason even before the cancelled coroutine can latch uncertainty.
            states.count { it.admissionUncertain ||
                it.phase == VoiceDelegationPhase.CANCELLED && it.admissionAttempted && !it.admitted },
            states.groupingBy { it.phase }.eachCount())
    }

    init {
        require(timeoutMs in 1..300_000 && pollMs in 1..10_000 && maxQueued in 0..32 && maxRequests in 1..256)
        require(maxAwaiting in 1..32)
    }

    fun bind(call: VoiceCallIdentity, target: VoiceCodingTarget, engine: VoiceEngine,
        originalLaunchCurrent: () -> Boolean = { true }): VoiceDelegationBinding {
        require(call.id.length in 1..256 && call.epoch >= 0)
        if (!protocol.supports(engine)) throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.UNSUPPORTED)
        if (!repository.isCurrent(target)) throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.STALE_SCOPE)
        return synchronized(lock) {
            check(binding == null) { "Invalidate the previous voice binding before rebinding" }
            VoiceDelegationBinding(call, target, engine, originalLaunchCurrent).also {
                if (!it.isValid()) throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.STALE_SCOPE)
                binding = it
            }
        }
    }

    /** Call on End, media loss, target change, or credential/transport generation change. No remote abort. */
    fun invalidate(owner: VoiceDelegationBinding) {
        val cancel = synchronized(lock) {
            if (binding === owner) binding = null
            val removed = queue.filter { it.binding === owner }
            queue.removeAll(removed.toSet())
            removed.forEach { it.state = it.state.copy(phase = VoiceDelegationPhase.CANCELLED, pendingInput = null) }
            val active = ledger.values.filter { it.binding === owner && it.state.phase !in terminal }
            active.forEach { it.state = it.state.copy(phase = VoiceDelegationPhase.CANCELLED, pendingInput = null) }
            publish()
            (removed + active).flatMap { listOfNotNull(it.job, it.queueExpiry) }
        }
        cancel.forEach { it.cancel(CancellationException("Voice delegation delivery invalidated")) }
    }

    fun dispatch(owner: VoiceDelegationBinding, tool: VoiceDelegationToolCall,
        target: VoiceCodingTarget = owner.target): VoiceDelegationDispatch {
        if (tool.delivery !in setOf("steer", "queue") || !validVoiceAttachments(tool.attachments))
            return VoiceDelegationDispatch.Rejected(VoiceDelegationFailure.Reason.INVALID_ARGUMENTS)
        val text = try { protocol.text(tool) }
        catch (e: VoiceDelegationFailure) {
            VoiceRouteTrace.record(VoiceRouteStage.TOOL_REJECTED, VoiceRouteOutcome.REJECTED,
                request = tool.id, call = owner.call.id, server = target.serverId,
                session = target.sessionId, tool = tool.name, reason = e.reason)
            return VoiceDelegationDispatch.Rejected(e.reason)
        }
        val result = synchronized(lock) {
            if (!current(owner) || !repository.isCurrent(target))
                return@synchronized VoiceDelegationDispatch.Rejected(VoiceDelegationFailure.Reason.STALE_SCOPE)
            if (!sameVoiceCodingScope(owner.target, target))
                return@synchronized VoiceDelegationDispatch.Rejected(VoiceDelegationFailure.Reason.TARGET_CHANGED)
            if (!matches(owner.engine, tool.dialect))
                return@synchronized VoiceDelegationDispatch.Rejected(VoiceDelegationFailure.Reason.UNSUPPORTED)
            ledger[owner.call to tool.id]?.let { previous ->
                return@synchronized if (previous.text == text && sameTarget(previous.target, target) &&
                    previous.tool.dialect == tool.dialect && previous.tool.delegationId == tool.delegationId &&
                    previous.tool.responseId == tool.responseId &&
                    previous.tool.delivery == tool.delivery && previous.tool.attachments == tool.attachments)
                    VoiceDelegationDispatch.Duplicate(previous.state.promptId)
                else VoiceDelegationDispatch.Rejected(VoiceDelegationFailure.Reason.DUPLICATE_MISMATCH)
            }
            if (!tool.admissionCurrent())
                return@synchronized VoiceDelegationDispatch.Rejected(VoiceDelegationFailure.Reason.NEW_INPUT_BEFORE_ADMISSION)
            quarantineReason(target)?.let { return@synchronized VoiceDelegationDispatch.Rejected(it) }
            val canStartAdmission = running == null && awaitingCount() < maxAwaiting
            if (ledger.size >= maxRequests || queue.size >= maxQueued + (if (canStartAdmission) 1 else 0))
                return@synchronized VoiceDelegationDispatch.Rejected(VoiceDelegationFailure.Reason.CAPACITY)
            val id = promptId()
            require(id.startsWith("msg_") && id.length <= 256)
            // A faulty injected generator must never cause "first admission wins" to run the wrong text.
            if (ledger.values.any { it.state.promptId == id })
                return@synchronized VoiceDelegationDispatch.Rejected(VoiceDelegationFailure.Reason.CAPACITY)
            val state = VoiceDelegationRequestState(owner.call, tool.id, target.serverId,
                target.sessionId, id, VoiceDelegationPhase.QUEUED)
            val entry = Entry(owner, target, tool, text, now() + timeoutMs, state)
            ledger[owner.call to tool.id] = entry
            queue.addLast(entry)
            publish()
            VoiceDelegationDispatch.Accepted(id)
        }
        when (result) {
            is VoiceDelegationDispatch.Accepted -> {
                VoiceRouteTrace.record(VoiceRouteStage.CODING_QUEUED, VoiceRouteOutcome.ACCEPTED,
                    request = tool.id, call = owner.call.id, prompt = result.promptId,
                    server = target.serverId, session = target.sessionId, tool = tool.name)
                watchQueueDeadline(requireNotNull(synchronized(lock) { ledger[owner.call to tool.id] }))
            }
            is VoiceDelegationDispatch.Duplicate ->
                VoiceRouteTrace.record(VoiceRouteStage.CODING_QUEUED, VoiceRouteOutcome.WAITING,
                    request = tool.id, call = owner.call.id,
                    server = target.serverId, session = target.sessionId, tool = tool.name)
            is VoiceDelegationDispatch.Rejected ->
                VoiceRouteTrace.record(VoiceRouteStage.CODING_QUEUED, VoiceRouteOutcome.REJECTED,
                    request = tool.id, call = owner.call.id,
                    server = target.serverId, session = target.sessionId,
                    tool = tool.name, reason = result.reason)
        }
        startNext()
        return result
    }

    /** Queued writes still expire even when all observer slots are occupied by long-running work. */
    private fun watchQueueDeadline(entry: Entry) {
        val expiry = scope.launch(start = CoroutineStart.LAZY) {
            delay((entry.deadline - now()).coerceAtLeast(0))
            val expired = synchronized(lock) { queue.remove(entry) }
            if (expired) startEntry(entry)
        }
        synchronized(lock) {
            entry.queueExpiry = expiry
            if (entry !in queue || !current(entry.binding)) expiry.cancel()
        }
        expiry.start()
    }

    private fun startNext() {
        val entry = synchronized(lock) {
            if (running != null || queue.isEmpty()) return
            if (awaitingCount() >= maxAwaiting) return
            queue.removeFirst().also { running = it }
        }
        startEntry(entry)
    }

    private fun startEntry(entry: Entry) {
        val job = scope.launch(start = CoroutineStart.LAZY) { execute(entry) }
        synchronized(lock) {
            entry.queueExpiry?.cancel()
            entry.queueExpiry = null
            entry.job = job
            if (!current(entry.binding)) job.cancel()
        }
        // Also releases a LAZY job cancelled before its body ever ran.
        job.invokeOnCompletion {
            synchronized(lock) {
                if (entry.state.phase !in terminal) entry.state = entry.state.copy(phase = VoiceDelegationPhase.CANCELLED)
                if (running === entry) running = null
                publish()
            }
            startNext()
        }
        job.start()
    }

    private suspend fun execute(entry: Entry) {
        try {
            val outcome = try {
                val remaining = entry.deadline - now()
                val admission = if (remaining <= 0)
                    VoiceDelegationOutcome.Failed(VoiceDelegationFailure.Reason.TIMEOUT)
                else try {
                    withTimeout(remaining) { admit(entry) }
                } catch (_: TimeoutCancellationException) {
                    currentCoroutineContext().ensureActive()
                    // A cancellation-resistant transport can return a valid ACK at the deadline.
                    // Its exact confirmed prompt may be observed, but the POST is never repeated.
                    if (entry.state.admitted) null
                    else VoiceDelegationOutcome.Failed(if (entry.state.admissionAttempted)
                        VoiceDelegationFailure.Reason.UNCERTAIN_ADMISSION else VoiceDelegationFailure.Reason.TIMEOUT)
                }
                admission ?: observeReply(entry)
            } catch (e: VoiceDelegationFailure) {
                logFailure(entry, e, e.reason)
                val uncertain = entry.state.admissionAttempted && !entry.state.admitted &&
                    e.reason in setOf(VoiceDelegationFailure.Reason.NETWORK, VoiceDelegationFailure.Reason.TIMEOUT,
                        VoiceDelegationFailure.Reason.PROTOCOL)
                VoiceDelegationOutcome.Failed(if (uncertain) VoiceDelegationFailure.Reason.UNCERTAIN_ADMISSION else e.reason)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val failure = VoiceDelegationFailure(if (entry.state.admissionAttempted && !entry.state.admitted)
                    VoiceDelegationFailure.Reason.UNCERTAIN_ADMISSION else VoiceDelegationFailure.Reason.PROTOCOL)
                logFailure(entry, e, failure.reason)
                VoiceDelegationOutcome.Failed(failure.reason)
            }
            currentCoroutineContext().ensureActive()
            synchronized(lock) {
                if ((outcome as? VoiceDelegationOutcome.Failed)?.reason == VoiceDelegationFailure.Reason.UNCERTAIN_ADMISSION &&
                    entry.state.admissionAttempted && !entry.state.admitted)
                    entry.state = entry.state.copy(admissionUncertain = true)
                if ((outcome as? VoiceDelegationOutcome.Failed)?.reason == VoiceDelegationFailure.Reason.AMBIGUOUS_REPLY &&
                    entry.state.admitted)
                    entry.state = entry.state.copy(replyUncertain = true)
                if (!current(entry.binding) || entry.state.phase == VoiceDelegationPhase.CANCELLED) {
                    entry.state = entry.state.copy(phase = VoiceDelegationPhase.CANCELLED, pendingInput = null)
                } else {
                    val hadInput = entry.state.pendingInput != null
                    // Exactly one local delivery attempt, including failure outcomes. No admission ACK output.
                    val sent = try { deliver(entry.binding.call, protocol.completion(entry.tool, outcome)) }
                    catch (e: Exception) {
                        logFailure(entry, e, VoiceDelegationFailure.Reason.DELIVERY, VoiceStage.DELEGATION_DELIVERY)
                        false
                    }
                    VoiceRouteTrace.record(VoiceRouteStage.CODING_RESULT_DELIVERY,
                        if (sent) VoiceRouteOutcome.COMPLETED else VoiceRouteOutcome.FAILED,
                        request = entry.tool.id, call = entry.binding.call.id, prompt = entry.state.promptId,
                        server = entry.target.serverId, session = entry.target.sessionId,
                        reason = (outcome as? VoiceDelegationOutcome.Failed)?.reason)
                    entry.state = entry.state.copy(
                        phase = if (sent) VoiceDelegationPhase.DELIVERED else VoiceDelegationPhase.FAILED,
                        pendingInput = null,
                        outcome = if (sent) outcome else VoiceDelegationOutcome.Failed(VoiceDelegationFailure.Reason.DELIVERY),
                        observedResult = outcome as? VoiceDelegationOutcome.Completed,
                    )
                    // The terminal output clears this tool's input notice in the media pump.
                    // Reassert a different still-waiting tool after that output so one result
                    // cannot hide another observer's unresolved permission/form controls.
                    if (sent && hadInput) ledger.values.firstOrNull {
                        it !== entry && it.binding === entry.binding && it.state.phase !in terminal &&
                            it.state.pendingInput != null
                    }?.let { other ->
                        try {
                            inputChanged(VoiceDelegationInputEvent(other.binding.call, other.tool.id,
                                other.target.serverId, other.target.sessionId,
                                other.state.promptId, requireNotNull(other.state.pendingInput)))
                        } catch (e: Exception) {
                            logFailure(other, e, VoiceDelegationFailure.Reason.DELIVERY, VoiceStage.DELEGATION_DELIVERY)
                        }
                    }
                }
                publish()
            }
        } catch (e: CancellationException) {
            synchronized(lock) {
                entry.state = entry.state.copy(phase = VoiceDelegationPhase.CANCELLED,
                    pendingInput = null,
                    admissionUncertain = entry.state.admissionUncertain || entry.state.admissionAttempted && !entry.state.admitted)
                publish()
            }
            throw e
        } catch (e: Exception) {
            // Unexpected collaborator failures must not escape into the media owner's scope or leak content.
            val failure = VoiceDelegationFailure(VoiceDelegationFailure.Reason.PROTOCOL)
            logFailure(entry, e, failure.reason)
            synchronized(lock) {
                entry.state = entry.state.copy(phase = VoiceDelegationPhase.FAILED,
                    pendingInput = null,
                    admissionUncertain = entry.state.admissionUncertain || entry.state.admissionAttempted && !entry.state.admitted,
                    outcome = VoiceDelegationOutcome.Failed(if (entry.state.admissionAttempted && !entry.state.admitted)
                        VoiceDelegationFailure.Reason.UNCERTAIN_ADMISSION else failure.reason))
                publish()
            }
        }
    }

    /** Null means the exact prompt was acknowledged and can be observed outside the admission timeout. */
    private suspend fun admit(entry: Entry): VoiceDelegationOutcome? {
        val target = entry.target
        checkActive(entry)
        if (!entry.tool.admissionCurrent())
            throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.NEW_INPUT_BEFORE_ADMISSION)
        synchronized(lock) {
            quarantineReason(target)?.let { throw VoiceDelegationFailure(it) }
        }
        update(entry) { it.copy(phase = VoiceDelegationPhase.PREFLIGHT) }
        VoiceRouteTrace.record(VoiceRouteStage.CODING_PREFLIGHT, VoiceRouteOutcome.STARTED,
            request = entry.tool.id, call = entry.binding.call.id, prompt = entry.state.promptId,
            server = target.serverId, session = target.sessionId)
        read { repository.preflight(target, requireIdle = false) }
        val pending = read { repository.pending(target) }
        // Like OpenCode's explicit queue, a later inbox item never answers a pending request.
        // Only steering is held here; queued work remains blocked by the server's existing request.
        if (entry.tool.delivery == "steer" && !pending.isEmpty) return needsInput(entry, pending)
        // Recheck after asynchronous permission/form reads. Upstream has no atomic read→admit precondition.
        read { repository.preflight(target, requireIdle = false) }
        val latestRequests = read { repository.pending(target) }
        if (entry.tool.delivery == "steer" && !latestRequests.isEmpty) return needsInput(entry, latestRequests)
        checkActive(entry)
        synchronized(lock) {
            if (!current(entry.binding) || entry.state.phase == VoiceDelegationPhase.CANCELLED)
                throw CancellationException("Voice delegation scope invalidated")
            // The input may have changed during target/permission reads or while queued.
            // Refuse before recording a POST attempt; existing admitted observers ignore this gate.
            if (!entry.tool.admissionCurrent())
                throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.NEW_INPUT_BEFORE_ADMISSION)
            // Another observer can latch ambiguity while this entry suspends in its reads.
            // Revalidate at the admission linearization point, before recording any write attempt.
            quarantineReason(target)?.let { throw VoiceDelegationFailure(it) }
            entry.state = entry.state.copy(phase = VoiceDelegationPhase.ADMITTING, admissionAttempted = true)
            publish()
        }
        VoiceRouteTrace.record(VoiceRouteStage.CODING_ADMIT, VoiceRouteOutcome.STARTED,
            request = entry.tool.id, call = entry.binding.call.id, prompt = entry.state.promptId,
            server = target.serverId, session = target.sessionId)
        val ack = repository.admit(target, entry.state.promptId, entry.text, entry.tool.delivery, entry.tool.attachments) // NEVER retried
        if (ack.promptId != entry.state.promptId || ack.sessionId != target.sessionId)
            throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.UNCERTAIN_ADMISSION)
        synchronized(lock) {
            // Even a late ACK after invalidation is useful admission evidence, never speech authority.
            entry.state = entry.state.copy(admitted = true, admissionUncertain = false)
            publish()
        }
        VoiceRouteTrace.record(VoiceRouteStage.CODING_ACK, VoiceRouteOutcome.ACCEPTED,
            request = entry.tool.id, call = entry.binding.call.id, prompt = entry.state.promptId,
            server = target.serverId, session = target.sessionId)
        return null
    }

    private suspend fun observeReply(entry: Entry): VoiceDelegationOutcome {
        val target = entry.target
        checkActive(entry)
        update(entry) { it.copy(phase = VoiceDelegationPhase.WAITING, admitted = true) }
        VoiceRouteTrace.record(VoiceRouteStage.CODING_WAIT, VoiceRouteOutcome.WAITING,
            request = entry.tool.id, call = entry.binding.call.id, prompt = entry.state.promptId,
            server = target.serverId, session = target.sessionId)
        // Keep this exact-ID observer alive, but release admission so another explicit follow-up
        // can reach the same running session at its next safe step instead of waiting for idle.
        synchronized(lock) { if (running === entry) running = null }
        startNext()
        while (true) {
            checkActive(entry)
            observeRead(entry) { repository.preflightObservation(target) }
            // Settle our exact prompt first. Later session-wide requests must not mask its final.
            when (val reply = observeRead(entry) { repository.reply(target, entry.state.promptId) }) {
                is VoiceCodingReply.Final -> {
                    if (reply.text.isBlank() || reply.text.length > VoiceDelegationProtocol.MAX_TEXT)
                        throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.PROTOCOL)
                    observeRead(entry) { repository.preflightObservation(target) }
                    checkActive(entry)
                    VoiceRouteTrace.record(VoiceRouteStage.CODING_FINISHED, VoiceRouteOutcome.COMPLETED,
                        request = entry.tool.id, call = entry.binding.call.id, prompt = entry.state.promptId,
                        server = target.serverId, session = target.sessionId)
                    return VoiceDelegationOutcome.Completed(reply.text)
                }
                VoiceCodingReply.Waiting -> {
                    val requests = observeRead(entry) { repository.pending(target) }
                    observeInput(entry, requests)
                    delay(pollMs)
                }
            }
        }
    }

    private suspend fun observeInput(entry: Entry, requests: VoicePendingRequests) {
        checkActive(entry)
        synchronized(lock) {
            if (!current(entry.binding) || entry.state.phase == VoiceDelegationPhase.CANCELLED)
                throw CancellationException("Voice delegation scope invalidated")
            val previous = entry.state.pendingInput
            val changed = if (previous == null) !requests.isEmpty else
                previous.permissions.sortedBy { it.id } != requests.permissions.sortedBy { it.id } ||
                    previous.questions.sortedBy { it.id } != requests.questions.sortedBy { it.id }
            entry.state = entry.state.copy(
                phase = if (requests.isEmpty) VoiceDelegationPhase.WAITING else VoiceDelegationPhase.WAITING_FOR_INPUT,
                pendingInput = requests.takeUnless { it.isEmpty },
            )
            publish()
            if (changed) {
                try {
                    inputChanged(VoiceDelegationInputEvent(entry.binding.call, entry.tool.id,
                        entry.target.serverId, entry.target.sessionId, entry.state.promptId, requests))
                } catch (e: Exception) {
                    logFailure(entry, e, VoiceDelegationFailure.Reason.DELIVERY, VoiceStage.DELEGATION_DELIVERY)
                }
            }
        }
    }

    private suspend fun needsInput(entry: Entry, requests: VoicePendingRequests): VoiceDelegationOutcome {
        read { repository.preflight(entry.target, requireIdle = false) }
        checkActive(entry)
        return VoiceDelegationOutcome.NeedsInput(requests)
    }

    private fun logFailure(entry: Entry, error: Throwable, reason: VoiceDelegationFailure.Reason,
        stage: VoiceStage = when (entry.state.phase) {
            VoiceDelegationPhase.ADMITTING -> VoiceStage.DELEGATION_ADMIT
            VoiceDelegationPhase.WAITING, VoiceDelegationPhase.WAITING_FOR_INPUT -> VoiceStage.DELEGATION_WAIT
            else -> VoiceStage.DELEGATION_PREFLIGHT
        }) {
        val call = entry.binding.call.id.takeIf { it.matches(Regex("[a-f0-9-]{36}")) } ?: "unassigned"
        Log.e("VoiceDelegation", "Coding delegation failed call=$call engine=${entry.binding.engine.name}" +
            " reason=${reason.name} ${voiceDiagnostic(error, stage).fields()}")
    }

    /** Only authenticated, identity-checked GET observation retries; mutations never enter this loop. */
    private suspend fun <T> observeRead(entry: Entry, block: suspend () -> T): T {
        var backoff = pollMs.coerceAtLeast(250)
        var reported = false
        while (true) {
            checkActive(entry)
            try {
                val result = withTimeout(CODING_OBSERVATION_READ_MS) { block() }
                checkActive(entry)
                return result
            } catch (error: TimeoutCancellationException) {
                // This read's timeout is recoverable; call cancellation is not.
                currentCoroutineContext().ensureActive()
                if (!reported) logFailure(entry, error, VoiceDelegationFailure.Reason.TIMEOUT)
            } catch (error: VoiceDelegationFailure) {
                if (error.reason !in setOf(VoiceDelegationFailure.Reason.NETWORK, VoiceDelegationFailure.Reason.TIMEOUT))
                    throw error
                if (!reported) logFailure(entry, error, error.reason)
            }
            reported = true
            checkActive(entry)
            delay(backoff)
            backoff = (backoff * 2).coerceAtMost(10_000)
        }
    }

    private suspend fun <T> read(block: suspend () -> T): T {
        var retries = 0
        while (true) {
            try { return block() }
            catch (e: VoiceDelegationFailure) {
                if (e.reason != VoiceDelegationFailure.Reason.NETWORK || retries++ >= 2) throw e
                delay(150L * retries)
            }
        }
    }

    private suspend fun checkActive(entry: Entry) {
        currentCoroutineContext().ensureActive()
        synchronized(lock) {
            if (!current(entry.binding) || entry.state.phase == VoiceDelegationPhase.CANCELLED)
                throw CancellationException("Voice delegation scope invalidated")
        }
    }

    private fun update(entry: Entry, transform: (VoiceDelegationRequestState) -> VoiceDelegationRequestState) =
        synchronized(lock) {
            if (entry.state.phase != VoiceDelegationPhase.CANCELLED) entry.state = transform(entry.state)
            publish()
        }

    /** An uncertain write is never freed by a clock/voice restart. A later slice may reconcile its exact ID. */
    private fun quarantineReason(target: VoiceCodingTarget): VoiceDelegationFailure.Reason? {
        val entries = ledger.values.filter { it.target.key == target.key }
        if (entries.any { it.state.replyUncertain }) return VoiceDelegationFailure.Reason.AMBIGUOUS_REPLY
        if (entries.any { it.state.admissionAttempted && !it.state.admitted &&
                (it.state.phase == VoiceDelegationPhase.CANCELLED || it.state.admissionUncertain) })
            return VoiceDelegationFailure.Reason.UNCERTAIN_ADMISSION
        return null
    }

    private fun awaitingCount() = ledger.values.count { it.state.admitted && it.state.phase !in terminal }

    private fun current(owner: VoiceDelegationBinding) =
        binding === owner && owner.isValid() && repository.isCurrent(owner.target)
    private fun publish() { _state.value = VoiceDelegationState(ledger.values.map { it.state }) }

    private fun sameTarget(a: VoiceCodingTarget, b: VoiceCodingTarget) =
        a.key == b.key && a.connection == b.connection && a.revision == b.revision && a.identity == b.identity

    private fun matches(engine: VoiceEngine, dialect: VoiceDelegationDialect) = when (engine) {
        VoiceEngine.REALTIME -> dialect == VoiceDelegationDialect.REALTIME_FUNCTION
        VoiceEngine.LIVE -> dialect == VoiceDelegationDialect.LIVE_CLIENT_APPEND
        else -> false
    }

    companion object {
        private val terminal = setOf(VoiceDelegationPhase.DELIVERED, VoiceDelegationPhase.FAILED, VoiceDelegationPhase.CANCELLED)
    }
}
