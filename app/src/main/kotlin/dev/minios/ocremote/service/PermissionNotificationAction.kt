package dev.minios.ocremote.service

import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.repository.PermissionReplyGate
import dev.minios.ocremote.data.repository.ServerConnectionSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/** Wire values deliberately match PermissionCard, including persistent approval. */
internal enum class PermissionNotificationDecision(val wireValue: String) {
    REJECT("reject"), ONCE("once"), ALWAYS("always");
}

@Serializable
internal data class PermissionNotificationRecord(
    val token: String,
    val serverId: String,
    val sessionId: String,
    val requestId: String,
    val directory: String?,
    val workspaceId: String?,
    val protocol: String,
    val connectionDigest: String,
    val requestDigest: String,
    val processId: String,
    val configurationRevision: Long,
    val createdAt: Long,
    val always: List<String>,
    val safeServerUrl: String = "",
) {
    val notificationTag: String get() = "permission:$token"
}

internal fun permissionActionIdentity(token: String, action: String): String =
    "ocremote-permission://request/$token/$action"

/** Salted per notification; neither credentials nor an unsalted credential hash leave private storage. */
internal fun permissionConnectionDigest(token: String, conn: ServerConnection): String =
    permissionDigest(listOf(token, conn.baseUrl, conn.authHeader.orEmpty()).joinToString("\u0000"))

internal fun permissionDigest(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

internal enum class PermissionActionResult { ANSWERED, STALE, RETRY, DUPLICATE }

internal class StalePermissionNotificationException : Exception()

internal enum class PermissionNotificationScope { CURRENT, STALE, DISCONNECTED }

internal fun permissionNotificationScope(
    record: PermissionNotificationRecord,
    conn: ServerConnection?,
    snapshot: ServerConnectionSnapshot,
    processId: String,
    now: Long,
): PermissionNotificationScope {
    if (conn == null || now - record.createdAt !in 0..24 * 60 * 60 * 1000L ||
        record.connectionDigest != permissionConnectionDigest(record.token, conn) || !snapshot.matchesConfiguration) {
        return PermissionNotificationScope.STALE
    }
    if (record.processId == processId) {
        if (record.configurationRevision != snapshot.configurationRevision) return PermissionNotificationScope.STALE
        if (!snapshot.connected) return PermissionNotificationScope.DISCONNECTED
    }
    // A cold process has no meaningful SSE state/epochs: validate against authoritative REST next.
    return PermissionNotificationScope.CURRENT
}

internal interface PermissionActionStore {
    fun get(token: String): PermissionNotificationRecord?
    fun remove(token: String)
}

/** Token preflight plus the shared reply gate exclude chat until acknowledgement and cleanup finish. */
internal class PermissionNotificationAction(
    private val store: PermissionActionStore,
    private val requestConnection: (PermissionNotificationRecord) -> ServerConnection,
    private val validate: suspend (PermissionNotificationRecord) -> Boolean,
    private val pending: suspend (PermissionNotificationRecord) -> Boolean,
    private val reply: suspend (PermissionNotificationRecord, PermissionNotificationDecision) -> Boolean,
    private val onAnswered: (PermissionNotificationRecord) -> Unit,
    private val onFinished: (String) -> Unit = {},
) {
    private val inFlight = ConcurrentHashMap.newKeySet<String>()

    suspend fun answer(token: String, decision: PermissionNotificationDecision): PermissionActionResult {
        if (!inFlight.add(token)) return PermissionActionResult.DUPLICATE
        try {
            val record = store.get(token) ?: return PermissionActionResult.STALE
            if (!validate(record)) return stale(record)
            return PermissionReplyGate.runIfAvailable(record.serverId, requestConnection(record), record.sessionId, record.requestId) {
                if (!pending(record)) return@runIfAvailable stale(record)
                // Both calls above may suspend. Recheck revocation/configuration immediately before POST.
                if (store.get(token) != record || !validate(record)) return@runIfAvailable stale(record)
                if (!reply(record, decision)) return@runIfAvailable PermissionActionResult.RETRY
                // Keep the shared gate until acknowledgement has updated local pending state as well.
                onAnswered(record)
                store.remove(token)
                PermissionActionResult.ANSWERED
            } ?: PermissionActionResult.DUPLICATE
        } catch (_: StalePermissionNotificationException) {
            return store.get(token)?.let(::stale) ?: PermissionActionResult.STALE
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The owner reports a sanitized failure and retains the record/actions for explicit retry.
            return if (store.get(token) == null) PermissionActionResult.STALE else PermissionActionResult.RETRY
        } finally {
            onFinished(token)
            inFlight.remove(token)
        }
    }

    private fun stale(record: PermissionNotificationRecord): PermissionActionResult {
        store.remove(record.token)
        return PermissionActionResult.STALE
    }
}
