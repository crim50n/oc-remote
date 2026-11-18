package dev.minios.ocremote.data.voice

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import java.util.UUID

/**
 * Voice-owned multi-session task registry. Each selected target gets its own already-audited
 * VoiceDelegationBridge: admission is one-shot, and each late reply is correlated to its
 * immutable prompt ID and selected server/session. Navigation never changes these targets.
 *
 * This is separate from the legacy delegate binding, which remains exclusively on its original
 * session. It is call-scoped; ending a call stops local observers but never aborts server work.
 */
internal class VoiceScopedTasks(
    private val scope: CoroutineScope,
    private val call: VoiceCallIdentity,
    private val repository: VoiceDelegationRepository,
    private val resolve: suspend (String, String) -> VoiceCodingTarget,
    private val current: () -> Boolean,
    private val json: Json = Json,
    private val maxTasks: Int = 48,
    private val maxTargets: Int = 8,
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
    private val ownedScope = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
    private var ended = false

    suspend fun send(serverId: String, sessionId: String, text: String): String {
        if (text.isBlank() || text.length > VoiceDelegationProtocol.MAX_TEXT)
            return error("invalid_arguments")
        if (!current()) return error("call_closed")
        val key = serverId to sessionId
        // Resolve and preflight the saved session without mutating the original call target.
        // Re-selecting an existing context MUST NOT change the immutable target of its tasks.
        val prior = synchronized(lock) { contexts[key] }
        val target = if (prior == null) resolve(serverId, sessionId) else prior.target
        if (!current() || !repository.isCurrent(target)) return error("stale_scope")
        val context = synchronized(lock) {
            if (ended || !current() || tasks.size >= maxTasks) return error("capacity")
            contexts[key] ?: run {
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
            VoiceDelegationDialect.LIVE_CLIENT_APPEND, delegationId = id)
        val task = Task(id, serverId, sessionId, "", context)
        synchronized(lock) {
            if (ended || !current() || tasks.size >= maxTasks) return error("capacity")
            tasks[id] = task
        }
        // Never hold the task-registry mutex across bridge dispatch: completion callbacks acquire
        // it after acquiring the bridge mutex. The record exists before any response arrives.
        val dispatch = try { context.bridge.dispatch(context.binding, tool) }
        catch (cancel: CancellationException) {
            synchronized(lock) { tasks.remove(id) }; throw cancel
        } catch (error: Exception) {
            synchronized(lock) { tasks.remove(id) }; throw error
        }
        return when (dispatch) {
            is VoiceDelegationDispatch.Accepted -> {
                task.prompt = dispatch.promptId
                buildJsonObject {
                    put("status", "queued")
                    put("task_id", id)
                    put("server_id", serverId)
                    put("session_id", sessionId)
                    put("prompt_id", dispatch.promptId)
                    put("instruction", "Queued locally, NOT yet confirmed by the coding server. Use wait_for_session to check.")
                }.toString()
            }
            is VoiceDelegationDispatch.Rejected -> {
                synchronized(lock) { tasks.remove(id) }
                error(dispatch.reason.name.lowercase())
            }
            is VoiceDelegationDispatch.Duplicate -> {
                synchronized(lock) { tasks.remove(id) }
                error("duplicate")
            }
        }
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
            when {
                state.admissionUncertain -> { put("status", "uncertain"); put("reason", "uncertain_admission") }
                state.replyUncertain -> { put("status", "uncertain"); put("reason", "ambiguous_reply") }
                state.outcome is VoiceDelegationOutcome.NeedsInput -> {
                    put("status", "needs_input")
                    put("instruction", "Open the session and answer its permission/form request in the app.")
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
        ownedScope.cancel()
    }
}
