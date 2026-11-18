package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.Message
import dev.minios.ocremote.domain.model.MessageWithParts
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class ForkRecovery(
    val query: String = "",
    val source: ForkSource? = null,
    val attempt: Long? = null,
    val pending: Boolean = false,
    val uncertain: Boolean = false,
    val rejected: Boolean = false,
    val created: Session? = null,
    val prepared: Boolean = false,
    val opened: Boolean = false,
    val acknowledged: List<Session> = emptyList(),
) {
    val isProtected: Boolean get() = pending || uncertain || created != null || acknowledged.isNotEmpty()
}

/**
 * Process-local, credential-free recovery. Keys include the accepted configuration revision and
 * exact source location epoch, not just a remote session ID. Mutation reservations are synchronous:
 * a replacement controller cannot race the old entry into another POST.
 *
 * Unresolved attempts and acknowledged IDs are never evicted. At capacity a new mutation is refused
 * BEFORE dispatch; only idle selection-only records can be evicted. Nothing is written to disk.
 */
internal class ForkRecoveryStore(
    private val maxRecords: Int = 128,
    private val maxChars: Long = 16L * 1024 * 1024,
) {
    private val entries = LinkedHashMap<ForkTarget, ForkRecovery>()
    private val _changes = MutableStateFlow(0L)
    val changes = _changes.asStateFlow()
    private var sequence = 0L

    @Synchronized fun get(target: ForkTarget): ForkRecovery? = entries[target]

    /** Recover the resolved operation directory before a recreated/offline screen has readiness. */
    @Synchronized fun findTarget(
        serverId: String, sessionId: String, configurationRevision: Long, locationRevision: Long,
        sourceDirectory: String, workspaceId: String?,
    ): ForkTarget? = entries.keys.filter { key ->
        key.serverId == serverId && key.sessionId == sessionId && key.configurationRevision == configurationRevision &&
            key.locationRevision == locationRevision && key.sourceDirectory == sourceDirectory && key.workspaceId == workspaceId
    }.singleOrNull()

    @Synchronized
    fun remember(target: ForkTarget, query: String, source: ForkSource?): Boolean {
        val old = entries[target] ?: ForkRecovery()
        if (old.pending || old.uncertain || old.created != null) return true
        // Only display metadata and the editable draft need retention, not a second history cache.
        val retained = source?.let(::retainedSource)
        return put(target, old.copy(query = query, source = retained))
    }

    @Synchronized
    fun reserve(target: ForkTarget, query: String, source: ForkSource): Long? {
        val old = entries[target] ?: ForkRecovery()
        if (old.pending || old.uncertain || old.created != null) return null
        val attempt = ++sequence
        val record = old.copy(query = query, source = retainedSource(source),
            attempt = attempt, pending = true, uncertain = false, rejected = false, prepared = false, opened = false)
        return attempt.takeIf { put(target, record) }
    }

    @Synchronized
    fun uncertain(target: ForkTarget, attempt: Long) {
        val record = entries[target] ?: return
        if (record.attempt != attempt || record.created != null || !record.pending) return
        entries[target] = record.copy(pending = false, uncertain = true)
        changed()
    }

    @Synchronized
    fun reject(target: ForkTarget, attempt: Long) {
        val record = entries[target] ?: return
        if (record.attempt != attempt || record.created != null) return
        entries[target] = record.copy(pending = false, uncertain = false, rejected = true)
        changed()
    }

    @Synchronized
    fun acknowledge(target: ForkTarget, attempt: Long, session: Session) {
        val record = entries[target] ?: return
        if (record.attempt != attempt) return
        // Preserve the actual ID/location; discard bulky optional session payloads from retention.
        val saved = Session(session.id, projectId = session.projectId, directory = session.directory,
            workspaceId = session.workspaceId, title = session.title?.take(512), time = session.time)
        entries[target] = record.copy(pending = false, uncertain = false, rejected = false, created = saved,
            acknowledged = (record.acknowledged + saved).distinctBy { it.id })
        changed()
    }

    @Synchronized fun prepared(target: ForkTarget, id: String) {
        val record = entries[target] ?: return
        if (record.created?.id != id) return
        entries[target] = record.copy(prepared = true)
        changed()
    }

    @Synchronized fun opened(target: ForkTarget, id: String) {
        val record = entries[target] ?: return
        if (record.created?.id != id) return
        entries[target] = record.copy(opened = true)
        changed()
    }

    /** A successfully opened fork permits a NEW explicit choice; its ID stays in the recovery list. */
    @Synchronized fun nextChoice(target: ForkTarget) {
        val record = entries[target] ?: return
        if (!record.opened) return
        entries[target] = record.copy(attempt = null, pending = false, uncertain = false, rejected = false,
            created = null, prepared = false, opened = false)
        changed()
    }

    private fun put(target: ForkTarget, value: ForkRecovery): Boolean {
        fun slots(record: ForkRecovery) = maxOf(1, record.acknowledged.size + if (record.pending || record.uncertain) 1 else 0)
        val valueChars = retainedChars(value)
        if (slots(value) > maxRecords || valueChars > maxChars) return false
        fun records() = entries.filterKeys { it != target }.values.sumOf(::slots) + slots(value)
        fun totalChars() = entries.filterKeys { it != target }.values.sumOf { retainedChars(it) } + valueChars
        while (records() > maxRecords || totalChars() > maxChars) {
            val disposable = entries.entries.firstOrNull { it.key != target && !it.value.isProtected } ?: return false
            entries.remove(disposable.key)
        }
        entries.remove(target)
        entries[target] = value
        changed()
        return true
    }

    private fun retainedChars(value: ForkRecovery): Long {
        val source = value.source ?: return value.query.length.toLong()
        val draft = source.draft
        return value.query.length.toLong() + source.text.length + draft.text.length +
            draft.imageUris.sumOf { it.length.toLong() } + draft.confirmedFilePaths.sumOf { it.length.toLong() } +
            draft.attachmentSources.entries.sumOf { it.key.length.toLong() + it.value.toString().length } +
            listOfNotNull(draft.selectedAgent, draft.selectedProviderId, draft.selectedModelId, draft.selectedVariant)
                .sumOf { it.length.toLong() }
    }

    private fun retainedSource(source: ForkSource) = source.copy(message = MessageWithParts(
        Message.User(source.id, source.message.info.sessionId, time = source.message.info.time), emptyList()))

    private fun changed() { _changes.value++ }

    companion object { val process = ForkRecoveryStore() }
}
