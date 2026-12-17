package dev.minios.ocremote.data.repository

import android.content.ContextWrapper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import dev.minios.ocremote.data.api.FixtureEngine
import dev.minios.ocremote.data.api.MessageImageCache
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.fixtureClient
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.domain.model.Session
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SessionUnreadRepositoryTest {
    @get:Rule val temporary = TemporaryFolder()
    private val context = object : ContextWrapper(null) {
        override fun getCacheDir(): java.io.File = temporary.root
    }

    @Test fun persistenceAndReadAreScopedBySavedProfileAndSession() = runBlocking {
        lateinit var one: ServerConfig
        lateinit var two: ServerConfig
        withRepository { servers, unread ->
            one = servers.addServer("https://one.example")
            two = servers.addServer("https://two.example")
            unread.recordReply(one, AssistantReply("same", 100, "initial"))
            unread.recordReply(two, AssistantReply("same", 100, "initial"))
            unread.recordReply(one, AssistantReply("other", 100, null))
        }
        withRepository { _, unread ->
            assertEquals(setOf("same", "other"), unread.unreadSessionIds(one.id).first())
            unread.markRead(one, AssistantReply("same", 100, "initial")) { true }
            unread.recordReply(one, AssistantReply("same", 200, "while-visible"))
            assertEquals(setOf("same", "other"), unread.unreadSessionIds(one.id).first())
            unread.markRead(one, AssistantReply("same", 195, "while-visible")) { true }
            unread.recordReply(one, AssistantReply("same", 200, null))
            unread.recordReply(one, AssistantReply("same", 201, "while-visible"))
            unread.recordReply(one, AssistantReply("same", 90, "older"))
            assertEquals(setOf("other"), unread.unreadSessionIds(one.id).first())
            assertEquals(setOf("same"), unread.unreadSessionIds(two.id).first())
        }
        withRepository { _, unread ->
            unread.recordReply(one, AssistantReply("same", 220, "new"))
            assertEquals(setOf("same", "other"), unread.unreadSessionIds(one.id).first())
        }
    }

    @Test fun savedProfileReplacementAndSessionDeletionRetireStaleEvents() = runBlocking {
        withRepository { servers, unread ->
            val old = servers.addServer("https://one.example")
            val completion = AssistantReply("session", 100, "reply")
            unread.recordReply(old, completion)
            val replacement = servers.updateServer(old.copy(password = "next"), old.localConnectionRevision)
            unread.recordReply(old, completion)
            assertEquals(emptySet<String>(), unread.unreadSessionIds(old.id).first())
            unread.recordReply(replacement, completion)
            assertEquals(setOf("session"), unread.unreadSessionIds(old.id).first())
            unread.forgetSession(replacement, "session")
            unread.recordReply(replacement, completion.copy(at = 120, messageId = "late"))
            assertEquals(emptySet<String>(), unread.unreadSessionIds(replacement.id).first())
        }
    }

    @Test fun viewedAndTerminalEvidenceSuppressStalePushWithoutTreatingMetadataAsUnread() = runBlocking {
        withRepository { servers, unread ->
            val server = servers.addServer("https://one.example")
            val state = Session("session", time = Session.Time(10, 1000, idle = 100, viewed = 99), outcome = "succeeded")
            unread.reconcileV2Sessions(server, listOf(state))
            assertEquals(emptySet<String>(), unread.unreadSessionIds(server.id).first())
            unread.recordReply(server, AssistantReply("session", 100, "reply"))
            unread.reconcileV2Sessions(server, listOf(state.copy(outcome = "failed", time = state.time.copy(idle = 110))))
            assertEquals(setOf("session"), unread.unreadSessionIds(server.id).first())
            unread.reconcileV2Sessions(server, listOf(state.copy(time = state.time.copy(viewed = 101))))
            unread.recordReply(server, AssistantReply("session", 110, null))
            unread.recordReply(server, AssistantReply("session", 105, "late"))
            assertEquals(emptySet<String>(), unread.unreadSessionIds(server.id).first())
            unread.recordReply(server, AssistantReply("session", 115, "next"))
            assertEquals(setOf("session"), unread.unreadSessionIds(server.id).first())
        }
    }

    @Test fun staleDisconnectedOrIdentityLessRenderedHistoryDoesNotConsumeNewerDelivery() = runBlocking {
        withRepository { servers, unread ->
            val server = servers.addServer("https://one.example")
            unread.recordReply(server, AssistantReply("session", 200, null))
            unread.markRead(server, AssistantReply("session", 190, "old")) { true }
            unread.markRead(server, AssistantReply("session", 200, null)) { true }
            unread.markRead(server, AssistantReply("session", 200, "new")) { false }
            assertEquals(setOf("session"), unread.unreadSessionIds(server.id).first())
            unread.markRead(server, AssistantReply("session", 198, "new")) { true }
            assertEquals(setOf("session"), unread.unreadSessionIds(server.id).first())
            // Same completion arrives through SSE and supplies the identity omitted by push.
            unread.recordReply(server, AssistantReply("session", 200, "new"))
            assertEquals(emptySet<String>(), unread.unreadSessionIds(server.id).first())
        }
    }

    @Test fun reconnectOnlyRecoversSuccessfulIdleAdvancingFromADurableBaseline() = runBlocking {
        lateinit var server: ServerConfig
        val baseline = Session("session", time = Session.Time(10, 1000, idle = 100), outcome = "succeeded")
        val newer = baseline.copy(time = baseline.time.copy(busy = 110, idle = 130))
        val newReply = AssistantReply(baseline.id, 127, "answer")
        val prior = SessionUnreadState(terminalAt = 100)
        assertEquals(0L, prior.recover(newer, newReply.copy(at = 99)).unreadAt)
        assertEquals(0L, prior.recover(newer, null).unreadAt)
        withRepository { servers, unread ->
            server = servers.addServer("https://one.example")
            unread.reconcileV2Sessions(server, listOf(baseline), mapOf(baseline.id to newReply.copy(at = 99)))
            assertEquals(emptySet<String>(), unread.unreadSessionIds(server.id).first())
        }
        withRepository { _, unread ->
            assertEquals(emptyList<Session>(), unread.v2RecoveryCandidates(server,
                listOf(baseline.copy(title = "renamed", time = baseline.time.copy(updated = 5000)))))
            assertEquals(emptyList<Session>(), unread.v2RecoveryCandidates(server,
                listOf(newer.copy(outcome = "failed"), newer.copy(time = newer.time.copy(viewed = 130)))))
            assertEquals(listOf(newer), unread.v2RecoveryCandidates(server, listOf(newer)))
            unread.reconcileV2Sessions(server, listOf(newer), deferRecovery = true)
            assertEquals(listOf(newer), unread.v2RecoveryCandidates(server, listOf(newer)))
            unread.reconcileV2Sessions(server, listOf(newer), mapOf(baseline.id to newReply), deferRecovery = true)
            assertEquals(setOf(baseline.id), unread.unreadSessionIds(server.id).first())
            assertEquals(emptyList<Session>(), unread.v2RecoveryCandidates(server, listOf(newer)))
        }
    }

    private suspend fun withRepository(block: suspend (ServerRepository, SessionUnreadRepository) -> Unit) {
        val owner = SupervisorJob()
        val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(owner + Dispatchers.IO)) {
            temporary.root.resolve("unread.preferences_pb")
        }
        val client = fixtureClient(FixtureEngine { error("Unexpected HTTP request") }, Json)
        try {
            val settings = SettingsRepository(store, Json, context)
            val servers = ServerRepository(store, OpenCodeApi(client, Json, settings, MessageImageCache(context)), Json)
            block(servers, SessionUnreadRepository(store, servers, Json))
        } finally {
            client.close()
            owner.cancelAndJoin()
        }
    }
}
