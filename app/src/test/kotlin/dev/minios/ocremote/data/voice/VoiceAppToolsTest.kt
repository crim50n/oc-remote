package dev.minios.ocremote.data.voice

import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.SessionStatus
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class VoiceAppToolsTest {
    private fun session(id: String, server: String = "s1", title: String = "Session",
        updated: Long = 1, parent: String? = null, archived: Boolean = false) = Session(
        id = id, directory = "/workspace", title = title, parentId = parent,
        serverId = server, time = Session.Time(1, updated, archived = if (archived) 22 else null),
    )

    @Test fun searchNeverMixesServersOrChildAndArchivedSessions() {
        val sessions = listOf(
            session("ses_alpha", title = "Fix voice call", updated = 4),
            session("ses_beta", title = "Fix call voice", updated = 3),
            session("ses_child", title = "Fix voice call", parent = "ses_alpha"),
            session("ses_archived", title = "Fix voice call", archived = true),
            session("ses_wrong", server = "s2", title = "Fix voice call"),
        )
        val matches = voiceAppSessionSearch(sessions, "s1", "voice fix", null,
            emptyMap(), emptySet(), emptyList())
        assertEquals(listOf("ses_alpha", "ses_beta"), matches.map(Session::id))
        assertEquals(emptyList<Session>(), voiceAppSessionSearch(sessions, "s2", "missing",
            null, emptyMap(), emptySet(), emptyList()))
    }

    @Test fun filtersUseCompoundServerSessionIdentity() {
        val s = session("ses_same", title = "Same")
        val sessions = listOf(s, s.copy(serverId = "s2"))
        val statuses = mapOf("s1:ses_same" to SessionStatus.Busy, "s2:ses_same" to SessionStatus.Idle)
        val busy = voiceAppSessionSearch(sessions, "s1", null, "running", statuses,
            emptySet(), emptyList())
        assertEquals(listOf("ses_same"), busy.map(Session::id))
        assertTrue(voiceAppSessionSearch(sessions, "s2", null, "running", statuses,
            emptySet(), emptyList()).isEmpty())
        val pending = voiceAppSessionSearch(sessions, "s1", null, "needs_input", statuses,
            setOf("s1:ses_same"), emptyList())
        assertEquals(1, pending.size)
        assertEquals(0, voiceAppSessionSearch(sessions, "s2", null, "needs_input", statuses,
            setOf("s1:ses_same"), emptyList()).size)
    }

    @Test fun navigatorRequiresAcknowledgementForSuccess() = runBlocking {
        val nav = VoiceAppNavigation()
        val consumer = launch(start = CoroutineStart.UNDISPATCHED) {
            nav.commands.collect { command ->
                assertEquals("s1", command.serverId)
                assertEquals("ses_abc", command.sessionId)
                assertTrue(nav.isPending(command.id))
                nav.acknowledge(command.id, true)
            }
        }
        try {
            assertEquals(true, nav.open("s1", "ses_abc"))
        } finally {
            consumer.cancelAndJoin()
        }
    }

    @Test fun toolSchemasRejectForgedOrUnknownNavigationRequests() {
        val valid = buildJsonObject { put("server_id", "s1"); put("session_id", "ses_abc") }
        VoiceAssistantProtocol.validate("open_session", valid)
        assertThrows(IllegalArgumentException::class.java) {
            VoiceAssistantProtocol.validate("open_session", buildJsonObject {
                put("server_id", "s1"); put("session_id", "ses_abc"); put("secret", "x")
            })
        }
        assertThrows(IllegalArgumentException::class.java) {
            VoiceAssistantProtocol.validate("open_session", buildJsonObject {
                put("server_id", "s1"); put("session_id", "../bad")
            })
        }
        VoiceAssistantProtocol.validate("list_sessions", buildJsonObject {
            put("server_id", JsonNull); put("filter", JsonNull); put("limit", 15)
        })
    }
}
