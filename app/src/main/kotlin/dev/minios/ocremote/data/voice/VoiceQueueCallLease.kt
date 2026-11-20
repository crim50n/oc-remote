package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocol
import dev.minios.ocremote.data.api.V2InboxItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.jsonPrimitive

/** Existing OpenCodeApi owns every request. No second HTTP transport or message admission. */
internal interface VoiceInboxGateway {
    suspend fun supportsQueue(connection: ServerConnection): Boolean
    suspend fun list(connection: ServerConnection, sessionId: String): List<V2InboxItem>
    suspend fun steer(connection: ServerConnection, sessionId: String, messageId: String)
    suspend fun cancel(connection: ServerConnection, sessionId: String, messageId: String)
}

internal class OpenCodeInboxGateway(private val api: OpenCodeApi) : VoiceInboxGateway {
    override suspend fun supportsQueue(connection: ServerConnection) =
        api.serverProtocol(connection) == ServerProtocol.V2

    override suspend fun list(connection: ServerConnection, sessionId: String) =
        api.listSessionInbox(connection, sessionId)

    override suspend fun steer(connection: ServerConnection, sessionId: String, messageId: String) =
        api.changeSessionInboxDelivery(connection, sessionId, messageId, "steer")

    override suspend fun cancel(connection: ServerConnection, sessionId: String, messageId: String) =
        api.cancelSessionInbox(connection, sessionId, messageId)
}

/**
 * Owns a bounded, per-call snapshot and a non-evicting mutation ledger.
 *
 * - Only the current call's selected server may be mutated.
 * - A message must first have been observed in a successful list_queued result.
 * - A fresh server inbox GET must still exactly match that observation before mutation.
 * - An attempted write with uncertain outcome is permanently quarantined for this call.
 *   Successful steering permits a later, separately requested cancel only after re-listing.
 * - No tool interrupts running work: cancellation applies only to still-queued items.
 */
internal class VoiceQueueCallLease(
    private val gateway: VoiceInboxGateway,
    private val resolve: suspend (String) -> VoiceAppReadTools.Scope?,
    private val stillCurrent: suspend (VoiceAppReadTools.Scope) -> Boolean,
    private val viewed: () -> VoiceViewedSession?,
    private val callServer: String,
    private val originalSession: String,
    private val callCurrent: () -> Boolean,
) {
    private val mutex = Mutex()
    private val seen = linkedMapOf<Pair<String, String>, V2InboxItem>()
    private enum class MutationRecord { UNCERTAIN, STEERING_CONFIRMED }
    // A verified steering change may be followed by a *newly listed* cancellation if still
    // queued. An uncertain mutation is permanently quarantined for this call.
    private val attempted = linkedMapOf<Pair<String, String>, MutationRecord>()
    @Volatile private var closed = false

    fun close() { closed = true }

    suspend fun execute(name: String, arguments: JsonObject): String {
        VoiceAssistantProtocol.validate(name, arguments)
        if (closed || !callCurrent()) return failure("call_closed")
        val requestedServer = arguments["server_id"]?.takeUnless { it == JsonNull }?.jsonPrimitive?.content
        if (requestedServer != null && requestedServer != callServer) return failure("scope_denied")
        val session = arguments["session_id"]?.takeUnless { it == JsonNull }
            ?.jsonPrimitive?.content
            ?: viewed()?.takeIf { it.serverId == callServer }?.sessionId
            ?: originalSession
        if (!session.startsWith("ses_") || session.length > 256) return failure("invalid_session")
        return mutex.withLock {
            if (closed || !callCurrent()) return@withLock failure("call_closed")
            val scope = resolve(session) ?: return@withLock failure("unknown_or_disconnected_session")
            if (scope.serverId != callServer || scope.session.id != session) return@withLock failure("scope_denied")
            try {
                withTimeoutOrNull(20_000L) {
                    if (!stillCurrent(scope)) return@withTimeoutOrNull failure("stale_scope")
                    if (!gateway.supportsQueue(scope.connection))
                        return@withTimeoutOrNull failure("requires_v2")
                    when (name) {
                        "list_queued" -> list(scope)
                        "steer_queued", "cancel_queued" ->
                            change(scope, arguments.getValue("message_id").jsonPrimitive.content,
                                name == "steer_queued")
                        else -> failure("unsupported_tool")
                    }
                } ?: failure("read_or_action_timeout")
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // A write may already have reached the server. The attempted ledger is not
                // cleared, and no network operation is retried by this action.
                failure(if (name == "list_queued") "read_unavailable" else "mutation_unconfirmed")
            }
        }
    }

    private suspend fun list(scope: VoiceAppReadTools.Scope): String {
        val all = gateway.list(scope.connection, scope.session.id)
        if (all.size > 64 || all.map { it.id }.distinct().size != all.size ||
            all.any { it.sessionId != scope.session.id || it.id.isBlank() })
            return failure("invalid_inbox")
        if (!stillCurrent(scope) || closed || !callCurrent()) return failure("stale_scope")
        val items = all.filter { it.type == "user" }
        if (items.size > 32) return failure("queue_capacity")
        for (item in items) {
            if (item.delivery !in setOf("queue", "steer") || item.id.length > 256)
                return failure("invalid_inbox")
            // No weakening of previously spent IDs on later list_queued calls.
            val key = scope.session.id to item.id
            if ((key !in attempted || attempted[key] == MutationRecord.STEERING_CONFIRMED) &&
                (key in seen || seen.size < 256)) seen[key] = item
        }
        return buildJsonObject {
            put("status", "ok")
            put("server_id", scope.serverId)
            put("session_id", scope.session.id)
            put("source", "fresh_server_inbox")
            putJsonArray("messages") {
                items.forEach { item ->
                    add(buildJsonObject {
                        put("message_id", item.id)
                        put("delivery", item.delivery)
                        put("created", item.time.created)
                        put("preview", item.payload["text"]?.jsonPrimitive?.content
                            ?.take(260).orEmpty())
                        put("action_already_attempted", (scope.session.id to item.id) in attempted)
                    })
                }
            }
        }.toString()
    }

    private suspend fun change(scope: VoiceAppReadTools.Scope, id: String,
        steer: Boolean): String {
        val key = scope.session.id to id
        val previousAction = attempted[key]
        if (previousAction == MutationRecord.UNCERTAIN ||
            steer && previousAction != null)
            return failure("mutation_already_attempted")
        // Even after a confirmed steer, a separate explicit cancellation needs a new list.
        val original = seen[key] ?: return failure("list_queued_required")
        if (!stillCurrent(scope)) return failure("stale_scope")
        val latest = gateway.list(scope.connection, scope.session.id)
        if (latest.size > 64 || latest.map { it.id }.distinct().size != latest.size ||
            latest.any { it.sessionId != scope.session.id })
            return failure("invalid_inbox")
        val present = latest.singleOrNull { it.id == id }
        if (present != original || present.type != "user" ||
            present.delivery !in setOf("queue", "steer"))
            return failure("queue_item_changed")
        if (!stillCurrent(scope) || closed || !callCurrent()) return failure("stale_scope")
        if (steer && present.delivery == "steer") {
            return buildJsonObject {
                put("status", "ok")
                put("server_id", scope.serverId)
                put("session_id", scope.session.id)
                put("message_id", id)
                put("delivery", "steer")
                put("action", "already_steering")
            }.toString()
        }
        if (attempted.size >= 128) return failure("mutation_capacity")

        // Linearization point for the *local* at-most-once guarantee. Do not remove on
        // error, cancellation, close, changed session, ambiguous reply, or successful GET.
        attempted[key] = MutationRecord.UNCERTAIN
        try {
            if (steer) gateway.steer(scope.connection, scope.session.id, id)
            else gateway.cancel(scope.connection, scope.session.id, id)
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { return failure("mutation_unconfirmed") }

        if (!stillCurrent(scope) || closed || !callCurrent())
            return failure("scope_changed_after_mutation")
        val observed = try {
            gateway.list(scope.connection, scope.session.id)
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { return failure("mutation_unconfirmed") }
        if (!stillCurrent(scope) || closed || !callCurrent())
            return failure("scope_changed_after_mutation")
        if (observed.size > 64 || observed.map { it.id }.distinct().size != observed.size ||
            observed.any { it.sessionId != scope.session.id })
            return failure("mutation_unconfirmed")
        val after = observed.singleOrNull { it.id == id }
        return buildJsonObject {
            put("server_id", scope.serverId)
            put("session_id", scope.session.id)
            put("message_id", id)
            if (steer && after != null && after.type == "user" && after.delivery == "steer") {
                // A different, user-requested cancellation is safe only after a NEW list.
                attempted[key] = MutationRecord.STEERING_CONFIRMED
                seen.remove(key)
                put("status", "ok")
                put("delivery", "steer")
                put("action", "steering_observed")
                put("instruction", "Steering is a delivery mode, not evidence that the running task has finished.")
            } else {
                put("status", "unconfirmed")
                put("reason", if (steer) "queue_item_moved_or_changed" else
                    if (after == null) "absent_from_queue" else "still_in_queue")
                put("instruction", "The mutation was attempted exactly once. The message may have been delivered concurrently. Check session history; do not retry automatically.")
            }
        }.toString()
    }

    private fun failure(reason: String) = buildJsonObject {
        put("status", "failed")
        put("reason", reason)
        put("instruction", "Do not claim success or retry an uncertain queue mutation.")
    }.toString()
}
