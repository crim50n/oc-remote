package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.data.repository.PendingPromptRecord
import dev.minios.ocremote.domain.model.Message
import dev.minios.ocremote.domain.model.MessageWithParts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex

/** Read-only, bounded exact-ID confirmation. Absence from a recent history page proves nothing.
 * A missing/failed/mismatched response never authorizes deletion or a repeated prompt POST. */
internal class PendingPromptConfirmation(
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
    private val perPass: Int = 4,
    private val retryAfterMs: Long = 30_000,
) {
    private val gate = Mutex()
    private val attempted = mutableMapOf<String, Long>()
    init { require(perPass in 1..16 && retryAfterMs > 0) }

    suspend fun confirm(
        records: List<PendingPromptRecord>,
        serverId: String,
        sessionId: String,
        current: () -> Boolean,
        fetch: suspend (PendingPromptRecord) -> MessageWithParts,
        failed: (Exception) -> Unit = {},
    ): Set<String> {
        if (!current() || !gate.tryLock()) return emptySet()
        try {
            val eligible = records.filter { it.uncertain && it.serverId == serverId && it.sessionId == sessionId }
                .distinctBy { it.messageId }
            attempted.keys.retainAll(eligible.mapTo(mutableSetOf()) { it.messageId })
            val timestamp = now()
            val candidates = eligible.filter { record ->
                attempted[record.messageId]?.let { timestamp - it >= retryAfterMs } != false
            }.sortedBy { attempted[it.messageId] ?: Long.MIN_VALUE }.take(perPass)
            val confirmed = mutableSetOf<String>()
            for (record in candidates) {
                if (!current()) return emptySet()
                attempted[record.messageId] = now()
                val response = try { fetch(record) }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { failed(e); continue }
                if (!current()) return emptySet()
                if (response.info is Message.User && response.info.role == "user" && response.info.id == record.messageId &&
                    response.info.sessionId == sessionId) confirmed += record.messageId
            }
            return if (current()) confirmed else emptySet()
        } finally { gate.unlock() }
    }
}
