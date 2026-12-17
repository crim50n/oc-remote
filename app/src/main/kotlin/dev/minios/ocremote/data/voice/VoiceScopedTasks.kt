package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.PromptPart
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.serialization.json.*
import java.util.UUID

/**
 * Voice-owned multi-session task registry. Each selected target gets its own already-audited
 * VoiceDelegationBridge: admission is one-shot, and each late reply is correlated to its
 * immutable prompt ID and selected server/session. Navigation never changes these targets.
 *
 * LIVE original-session delegate and explicit send_message use this same registry. Other media
 * engines retain their original binding. Ending a call stops observers, never server work.
 */
/** Correlated notification from an existing coding task, not a new model tool invocation. */
internal data class VoiceBackgroundTaskNotice(
    val taskId: String,
    val serverId: String,
    val sessionId: String,
    val status: String,
    val excerpt: String? = null,
)

internal class VoiceScopedTasks(
    private val scope: CoroutineScope,
    private val call: VoiceCallIdentity,
    private val repository: VoiceDelegationRepository,
    private val resolve: suspend (String, String) -> VoiceCodingTarget,
    private val current: () -> Boolean,
    private val json: Json = Json,
    private val maxTasks: Int = 48,
    private val maxTargets: Int = 8,
    private val maxAttachmentChars: Int = 12 * 1024 * 1024,
) : AutoCloseable {
    private class TargetBridge(
        val target: VoiceCodingTarget,
        val bridge: VoiceDelegationBridge,
        val binding: VoiceDelegationBinding,
    )

    private class Task(val id: String, val server: String, val session: String,
        @Volatile var prompt: String, val target: TargetBridge) {
        @Volatile var final: String? = null
    }

    private val lock = Any()
    private val contexts = linkedMapOf<Pair<String, String>, TargetBridge>()
    private val tasks = linkedMapOf<String, Task>()
    // Accepted bridge entries retain their tool payload until this call closes, including finals.
    private var retainedAttachmentChars = 0
    init { require(maxAttachmentChars >= 0) }
    private val ownedScope = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
    @Volatile private var ended = false
    // One non-replaying process-local queue per call; a slow/closed voice client never retries
    // a server-side mutation. Max 48 admitted tasks, capacity 64 notifications.
    private val noticeQueue = Channel<VoiceBackgroundTaskNotice>(64)
    val notices = noticeQueue.receiveAsFlow()

    suspend fun send(serverId: String, sessionId: String, text: String, delivery: String = "steer",
        attachments: List<PromptPart> = emptyList()): String {
        val admissionCurrent = voiceAdmissionCurrent()
        if (!admissionCurrent()) return error("new_input_before_admission")
        val attachmentSnapshot = attachments.toList()
        val attachmentChars = attachmentSnapshot.sumOf { it.url?.length ?: 0 }
        if (delivery !in setOf("steer", "queue")) return error("invalid_delivery")
        if (text.isBlank() || text.length > VoiceDelegationProtocol.MAX_TEXT || !validVoiceAttachments(attachmentSnapshot))
            return error("invalid_arguments")
        if (!current()) return error("call_closed")
        val key = serverId to sessionId
        // Snapshot the current route for this new request. Older prompts keep their own snapshot;
        // the same server/session retains one admission ledger and its uncertainty quarantine.
        val target = resolve(serverId, sessionId)
        if (target.key != key) return error("target_changed")
        if (!admissionCurrent()) return error("new_input_before_admission")
        if (!current() || !repository.isCurrent(target)) return error("stale_scope")
        val context = synchronized(lock) {
            if (!admissionCurrent()) return error("new_input_before_admission")
            if (ended || !current() || tasks.size >= maxTasks) return error("capacity")
            contexts[key]?.also {
                if (!sameVoiceCodingScope(it.target, target)) return error("target_changed")
            } ?: run {
                if (contexts.size >= maxTargets) return error("capacity")
                val bridge = VoiceDelegationBridge(ownedScope, repository, VoiceDelegationProtocol(json),
                    deliver = delivery@{ sentCall, events ->
                        if (sentCall != call || events.size != 1) return@delivery false
                        val event = events.single()
                        val id = (event["delegation_id"] as? JsonPrimitive)?.content ?: return@delivery false
                        val result = (event["content"] as? JsonPrimitive)?.content ?: return@delivery false
                        synchronized(lock) {
                            val entry = tasks[id] ?: return@synchronized false
                            if (ended || !current()) return@synchronized false
                            entry.final = result.take(16 * 1024)
                            true
                        }
                    },
                    inputChanged = { /* Pending request remains visible in state until completion. */ },
                )
                val binding = bridge.bind(call, target, VoiceEngine.LIVE) { current() }
                TargetBridge(target, bridge, binding).also { contexts[key] = it }
            }
        }
        // No automatic retry, even if the model supplies an identical task again after a lost ACK.
        val id = "app_" + UUID.randomUUID().toString().replace("-", "")
        val tool = VoiceDelegationToolCall(id, "delegate",
            buildJsonObject { put("text", text) }.toString(),
            VoiceDelegationDialect.LIVE_CLIENT_APPEND, delegationId = id, delivery = delivery, attachments = attachmentSnapshot,
            admissionCurrent = admissionCurrent)
        val task = Task(id, serverId, sessionId, "", context)
        synchronized(lock) {
            if (!admissionCurrent()) return error("new_input_before_admission")
            if (ended || !current() || tasks.size >= maxTasks) return error("capacity")
            if (attachmentChars > maxAttachmentChars - retainedAttachmentChars) return error("attachment_capacity")
            retainedAttachmentChars += attachmentChars
            tasks[id] = task
        }
        // Never hold the task-registry mutex across bridge dispatch: completion callbacks acquire
        // it after acquiring the bridge mutex. The record exists before any response arrives.
        val dispatch = try { context.bridge.dispatch(context.binding, tool, target) }
        catch (cancel: CancellationException) {
            synchronized(lock) { tasks.remove(id) }; throw cancel
        } catch (error: Exception) {
            synchronized(lock) { tasks.remove(id) }; throw error
        }
        return when (dispatch) {
            is VoiceDelegationDispatch.Accepted -> {
                task.prompt = dispatch.promptId
                // Observe *only this task's* bridge state. A later completion from another
                // session cannot change its attribution, even when results arrive out of order.
                ownedScope.launch {
                    fun row(snapshot: VoiceDelegationState) =
                        snapshot.requests.firstOrNull { it.toolCallId == id }
                    fun terminal(state: VoiceDelegationRequestState) =
                        state.phase in setOf(VoiceDelegationPhase.DELIVERED,
                            VoiceDelegationPhase.FAILED, VoiceDelegationPhase.CANCELLED)
                    val first = row(context.bridge.state.first { snapshot ->
                        val state = row(snapshot)
                        state != null && (terminal(state) ||
                            state.phase == VoiceDelegationPhase.WAITING_FOR_INPUT)
                    }) ?: return@launch
                    if (first.phase == VoiceDelegationPhase.WAITING_FOR_INPUT) {
                        if (current() && !ended) noticeQueue.trySend(VoiceBackgroundTaskNotice(
                            id, serverId, sessionId, "needs_input"))
                        // A user may answer the permission/form later; wait for the correlated
                        // terminal answer without re-admitting the task or spamming alerts.
                        val finished = row(context.bridge.state.first { snapshot ->
                            row(snapshot)?.let(::terminal) == true
                        }) ?: return@launch
                        taskNotice(task, finished)?.let { event ->
                            if (current() && !ended) noticeQueue.trySend(event)
                        }
                    } else {
                        taskNotice(task, first)?.let { event ->
                            if (current() && !ended) noticeQueue.trySend(event)
                        }
                    }
                }
                buildJsonObject {
                    put("status", "queued")
                    put("task_id", id)
                    put("server_id", serverId)
                    put("session_id", sessionId)
                    put("prompt_id", dispatch.promptId)
                    put("requested_delivery", delivery)
                    put("instruction", "Queued locally, NOT yet confirmed by the coding server. Use wait_for_session to check.")
                }.toString()
            }
            is VoiceDelegationDispatch.Rejected -> {
                synchronized(lock) {
                    tasks.remove(id)
                    retainedAttachmentChars -= attachmentChars
                }
                error(dispatch.reason.name.lowercase())
            }
            is VoiceDelegationDispatch.Duplicate -> {
                synchronized(lock) {
                    tasks.remove(id)
                    retainedAttachmentChars -= attachmentChars
                }
                error("duplicate")
            }
        }
    }

    /** Terminal notification is derived from the already-audited bridge outcome, not raw output. */
    private fun taskNotice(task: Task, state: VoiceDelegationRequestState): VoiceBackgroundTaskNotice? {
        val status = when {
            state.admissionUncertain || state.replyUncertain -> "uncertain"
            state.outcome is VoiceDelegationOutcome.NeedsInput -> "needs_input"
            state.outcome is VoiceDelegationOutcome.Failed -> "failed"
            state.phase == VoiceDelegationPhase.DELIVERED &&
                state.outcome is VoiceDelegationOutcome.Completed -> "completed"
            else -> return null
        }
        // The raw answer remains in the user's coding session. At most a bounded excerpt goes
        // to the voice model and only for a verified, completed, owned prompt.
        val excerpt = if (status == "completed") task.final else null
        return VoiceBackgroundTaskNotice(task.id, task.server, task.session, status, excerpt)
    }

    /** Return the actual admission if it settles promptly, otherwise the existing local receipt. */
    suspend fun sendAndObserveAdmission(serverId: String, sessionId: String, text: String, delivery: String): String {
        val receipt = send(serverId, sessionId, text, delivery)
        val data = json.parseToJsonElement(receipt).jsonObject
        val taskId = data["task_id"]?.jsonPrimitive?.content
        return if (data["status"] == JsonPrimitive("queued") && taskId != null)
            waitForAdmission(taskId, serverId, sessionId) else receipt
    }

    /** Wait briefly for the same POST's ACK; never admits or retries work. */
    suspend fun waitForAdmission(taskId: String, serverId: String, sessionId: String, waitMs: Long = 1500): String {
        require(waitMs in 0..1500)
        if (!current()) return error("call_closed")
        val task = synchronized(lock) { tasks[taskId] }
            ?.takeIf { it.server == serverId && it.session == sessionId } ?: return error("unknown_task")
        if (waitMs > 0) withTimeoutOrNull(waitMs) {
            task.target.bridge.state.first { snapshot ->
                val entry = snapshot.requests.firstOrNull { it.toolCallId == taskId }
                entry == null || entry.admitted || entry.phase in setOf(VoiceDelegationPhase.DELIVERED,
                    VoiceDelegationPhase.FAILED, VoiceDelegationPhase.CANCELLED, VoiceDelegationPhase.WAITING_FOR_INPUT)
            }
        }
        return waitFor(taskId, serverId, sessionId, 0)
    }

    /** Bounded observation of an exact previously submitted task, not an invitation to re-send. */
    suspend fun waitFor(taskId: String, serverId: String, sessionId: String, waitMs: Long): String {
        if (!current()) return error("call_closed")
        val task = synchronized(lock) { tasks[taskId] }
            ?.takeIf { it.server == serverId && it.session == sessionId }
            ?: return error("unknown_task")
        val snapshot = withTimeoutOrNull(waitMs) {
            task.target.bridge.state.first { state ->
                val entry = state.requests.firstOrNull { it.toolCallId == taskId }
                entry == null || entry.phase in setOf(VoiceDelegationPhase.DELIVERED,
                    VoiceDelegationPhase.FAILED, VoiceDelegationPhase.CANCELLED,
                    VoiceDelegationPhase.WAITING_FOR_INPUT)
            }
        }
        val state = (snapshot ?: task.target.bridge.state.value).requests.firstOrNull {
            it.toolCallId == taskId
        } ?: return error("unknown_task")
        return buildJsonObject {
            put("task_id", task.id)
            put("server_id", task.server)
            put("session_id", task.session)
            put("prompt_id", task.prompt)
            put("admission_confirmed", state.admitted)
            put("admission_attempted", state.admissionAttempted)
            when {
                state.admissionUncertain -> { put("status", "uncertain"); put("reason", "uncertain_admission") }
                state.replyUncertain -> { put("status", "uncertain"); put("reason", "ambiguous_reply") }
                state.outcome is VoiceDelegationOutcome.NeedsInput ||
                    state.phase == VoiceDelegationPhase.WAITING_FOR_INPUT -> {
                    put("status", "needs_input")
                    put("instruction", "Open the session and answer its permission/form request in the app.")
                }
                state.observedResult != null -> {
                    put("status", "completed")
                    put("text", state.observedResult.text.take(16 * 1024))
                    put("delivery_confirmed", state.phase == VoiceDelegationPhase.DELIVERED)
                    if (state.phase != VoiceDelegationPhase.DELIVERED)
                        put("instruction", "Verified coding result recovered by reading; audio delivery was not confirmed.")
                }
                state.outcome is VoiceDelegationOutcome.Failed -> {
                    put("status", "failed")
                    put("reason", (state.outcome as VoiceDelegationOutcome.Failed).reason.name.lowercase())
                }
                state.phase == VoiceDelegationPhase.DELIVERED -> {
                    put("status", "completed")
                    put("text", task.final?.let(::JsonPrimitive) ?: JsonNull)
                }
                state.phase == VoiceDelegationPhase.CANCELLED -> put("status", "cancelled")
                state.admitted -> put("status", "running")
                else -> put("status", "queued")
            }
        }.toString()
    }

    private fun error(reason: String) = buildJsonObject {
        put("status", "failed")
        put("reason", reason)
        put("instruction", "Do not retry an uncertain coding prompt automatically.")
    }.toString()

    override fun close() {
        val all = synchronized(lock) {
            if (ended) return
            ended = true
            contexts.values.toList()
        }
        all.forEach { it.bridge.invalidate(it.binding) }
        noticeQueue.close()
        ownedScope.cancel()
    }
}
