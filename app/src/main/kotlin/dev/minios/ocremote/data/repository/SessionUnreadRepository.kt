package dev.minios.ocremote.data.repository

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.hasSameConnectionIdentity
import dev.minios.ocremote.logging.AppLogger as Log
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal fun sessionUnreadKey(serverId: String) = stringPreferencesKey("session_unread_$serverId")

internal data class AssistantReply(val sessionId: String, val at: Long, val messageId: String?)

@Serializable
internal data class SessionUnreadState(
    val replyAt: Long = 0,
    val replyId: String? = null,
    val readThrough: Long = 0,
    val readMessageId: String? = null,
    val unreadAt: Long = 0,
    val terminalAt: Long = 0,
    val unsuccessful: Boolean = false,
    val deleted: Boolean = false,
) {
    fun receive(reply: AssistantReply): SessionUnreadState {
        if (deleted || reply.at < replyAt || reply.at < terminalAt ||
            (reply.at == terminalAt && unsuccessful) || (reply.messageId != null && reply.messageId == replyId)
        ) return this
        if (reply.at == replyAt) {
            if (replyId != null || reply.messageId == null) return this
            return copy(
                replyId = reply.messageId,
                unreadAt = if (unreadAt == reply.at && reply.messageId == readMessageId) 0 else unreadAt,
            )
        }
        val seen = reply.at <= readThrough ||
            (reply.messageId != null && reply.messageId == readMessageId)
        return copy(replyAt = reply.at, replyId = reply.messageId, unreadAt = if (seen) unreadAt else reply.at)
    }

    fun read(rendered: AssistantReply): SessionUnreadState {
        if (deleted || rendered.at < readThrough) return this
        val exact = unreadAt == replyAt && rendered.messageId != null && rendered.messageId == replyId
        return copy(readThrough = rendered.at, readMessageId = rendered.messageId,
            unreadAt = if (unreadAt <= rendered.at || exact) 0 else unreadAt)
    }

    fun canRecover(session: Session): Boolean {
        val idle = session.time.idle ?: return false
        return !deleted && !session.isVoiceReasoning && session.outcome == "succeeded" &&
            terminalAt > 0 && idle > terminalAt && idle > replyAt &&
            idle > (session.time.viewed ?: 0) && idle >= (session.time.busy ?: 0)
    }

    fun recover(session: Session, rendered: AssistantReply?): SessionUnreadState {
        val next = reconcile(session)
        val idle = session.time.idle ?: return next
        if (!canRecover(session) || rendered == null || rendered.sessionId != session.id ||
            rendered.messageId.isNullOrBlank() || rendered.at <= terminalAt || rendered.at > idle
        ) return next
        return next.receive(rendered.copy(at = idle))
    }

    fun reconcile(session: Session): SessionUnreadState = reconcile(session.time.viewed, session.time.idle, session.outcome)

    fun reconcile(viewedAt: Long?, idleAt: Long?, outcome: String?): SessionUnreadState {
        if (deleted) return this
        val viewed = (viewedAt ?: 0).coerceAtLeast(0)
        val terminal = (idleAt ?: 0).coerceAtLeast(0)
        val failed = terminal > 0 && outcome in setOf("failed", "interrupted")
        return copy(
            readThrough = maxOf(readThrough, viewed),
            unreadAt = unreadAt.takeUnless { viewed >= it || (failed && terminal == it) } ?: 0,
            terminalAt = maxOf(terminalAt, terminal),
            unsuccessful = if (terminal > terminalAt) failed else unsuccessful || (terminal == terminalAt && failed),
        )
    }
}

@Serializable
private data class ProfileUnreadState(
    val revision: String,
    val sessions: Map<String, SessionUnreadState> = emptyMap(),
)

/** Device-local inbox state. REST history never creates unread without an advancing, known V2 idle marker. */
@Singleton
class SessionUnreadRepository @Inject constructor(
    private val store: DataStore<Preferences>,
    private val servers: ServerRepository,
    private val json: Json,
) {
    val unreadByServer: Flow<Map<String, Set<String>>> = store.data.map { preferences ->
        buildMap {
            for (server in servers.serverConfigsFrom(preferences)) {
                val revision = server.localConnectionRevision ?: continue
                val sessions = readState(preferences, server.id, revision).sessions
                val unread = sessions.filterValues { it.unreadAt > 0 }.keys.toSet()
                if (unread.isNotEmpty()) put(server.id, unread)
            }
        }
    }.catch { error ->
        if (error !is IOException) throw error
        Log.e("SessionUnread", "Could not read unread sessions", error)
        emit(emptyMap())
    }.distinctUntilChanged().flowOn(Dispatchers.Default)

    fun unreadSessionIds(serverId: String): Flow<Set<String>> =
        unreadByServer.map { it[serverId].orEmpty() }.distinctUntilChanged()

    internal suspend fun recordReply(
        server: ServerConfig,
        reply: AssistantReply,
        current: () -> Boolean = { true },
    ) {
        if (reply.sessionId.isBlank() || reply.at <= 0) return
        update(server, current) { sessions ->
            val state = sessions[reply.sessionId] ?: SessionUnreadState()
            val changed = state.receive(reply)
            if (changed == state) sessions else sessions + (reply.sessionId to changed)
        }
    }

    internal suspend fun markRead(server: ServerConfig, rendered: AssistantReply, current: () -> Boolean) {
        if (rendered.sessionId.isBlank() || rendered.at <= 0 || rendered.messageId.isNullOrBlank()) return
        update(server, current) { sessions ->
            val state = sessions[rendered.sessionId] ?: SessionUnreadState()
            val changed = state.read(rendered)
            if (changed == state) sessions else sessions + (rendered.sessionId to changed)
        }
    }

    /** In the common case only the latest session snapshot is needed, not another history request. */
    internal suspend fun v2RecoveryCandidates(server: ServerConfig, observed: List<Session>): List<Session> {
        val revision = server.localConnectionRevision ?: return emptyList()
        return try {
            val current = readState(store.data.first(), server.id, revision).sessions
            observed.filter { current[it.id]?.canRecover(it) == true }.sortedByDescending { it.time.idle }
        } catch (e: IOException) {
            Log.e("SessionUnread", "Could not read V2 reconciliation baseline", e)
            emptyList()
        }
    }

    internal suspend fun reconcileV2Sessions(
        server: ServerConfig,
        observed: List<Session>,
        recovered: Map<String, AssistantReply?> = emptyMap(),
        deferRecovery: Boolean = false,
        current: () -> Boolean = { true },
    ) {
        val relevant = observed.filter { (it.time.idle ?: 0) > 0 || (it.time.viewed ?: 0) > 0 }
        if (relevant.isEmpty()) return
        update(server, current) { sessions ->
            val changed = sessions.toMutableMap()
            for (session in relevant) {
                val state = changed[session.id] ?: SessionUnreadState()
                val next = when {
                    session.id in recovered -> state.recover(session, recovered[session.id])
                    deferRecovery && state.canRecover(session) ->
                        state.reconcile(session.time.viewed, null, null)
                    else -> state.reconcile(session)
                }
                if (state != next) changed[session.id] = next
            }
            changed
        }
    }

    internal suspend fun noteV2Terminal(
        server: ServerConfig,
        sessionId: String,
        at: Long,
        outcome: String,
        current: () -> Boolean = { true },
    ) {
        if (sessionId.isBlank() || at <= 0) return
        update(server, current) { sessions ->
            val state = sessions[sessionId] ?: SessionUnreadState()
            val changed = state.reconcile(null, at, outcome)
            if (changed == state) sessions else sessions + (sessionId to changed)
        }
    }

    /** Retain a tombstone so a late authenticated delivery cannot reopen a deleted session. */
    suspend fun forgetSession(server: ServerConfig, sessionId: String, current: () -> Boolean = { true }) {
        if (sessionId.isBlank()) return
        update(server, current) { it + (sessionId to SessionUnreadState(deleted = true)) }
    }

    private fun readState(preferences: Preferences, serverId: String, revision: String): ProfileUnreadState {
        val saved = preferences[sessionUnreadKey(serverId)]?.let {
            try {
                json.decodeFromString<ProfileUnreadState>(it)
            } catch (_: kotlinx.serialization.SerializationException) {
                Log.w("SessionUnread", "Unread session state could not be decoded")
                null
            }
        }
        return saved?.takeIf { it.revision == revision } ?: ProfileUnreadState(revision)
    }

    private suspend fun update(
        server: ServerConfig,
        current: () -> Boolean = { true },
        transform: (Map<String, SessionUnreadState>) -> Map<String, SessionUnreadState>,
    ) {
        val revision = server.localConnectionRevision?.takeIf(String::isNotBlank) ?: return
        try {
            store.edit { preferences ->
                if (!current()) return@edit
                val saved = servers.serverConfigsFrom(preferences).singleOrNull { it.id == server.id } ?: return@edit
                if (saved.localConnectionRevision != revision || !saved.hasSameConnectionIdentity(server)) return@edit
                val previous = readState(preferences, server.id, revision)
                val sessions = transform(previous.sessions)
                if (sessions != previous.sessions) {
                    preferences[sessionUnreadKey(server.id)] = json.encodeToString(previous.copy(sessions = sessions))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            Log.e("SessionUnread", "Could not persist unread sessions", e)
        }
    }
}
