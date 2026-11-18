package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.data.api.ServerProtocol
import dev.minios.ocremote.domain.model.Session
import org.junit.Assert.*
import org.junit.Test

class SessionCopyStateTest {
    private fun session(id: String = "child", directory: String = "", workspace: String? = null) =
        Session(id, parentId = "owner-parent", directory = directory, workspaceId = workspace, time = Session.Time(1, 1))

    @Test fun immutableIdSurvivesMissingSessionProtocolAndObsoleteConfigurationButLinkFailsClosed() {
        for (state in listOf(
            sessionCopyState("child", null, "https://server.test", ServerProtocol.V2, true),
            sessionCopyState("child", session("owner-parent"), "https://server.test", ServerProtocol.V2, true),
            sessionCopyState("child", session(), "https://server.test", null, true),
            sessionCopyState("child", session(), "https://server.test", ServerProtocol.V2, false),
        )) {
            assertEquals("child", state.sessionId)
            assertNull(state.webLink)
            var copied: String? = null
            assertEquals(SessionCopyResult.COPIED, copySessionValue(SessionMenuAction.COPY_ID, state) { copied = it })
            assertEquals("child", copied)
        }
    }

    @Test fun serverScopedNativeRouteDoesNotGuessDirectoryProjectOrWorkspaceFromOwner() {
        for (protocol in ServerProtocol.entries) {
            val states = listOf(session(), session(directory = "/项目 with %?#", workspace = "remote-workspace"))
                .map { sessionCopyState("child", it, "https://server.test", protocol, true) }
            assertEquals(states.first().webLink, states.last().webLink)
            assertTrue(states.first().webLink!!.url.endsWith("/session/child"))
        }
    }

    @Test fun rootMutationsStayHiddenForChildWhileCopyIdIsDirectOnBothLayouts() {
        for (desktop in listOf(false, true)) {
            val actions = SessionMenuSection.entries.flatMap {
                sessionMenuActions(it, false, desktop, true, true, SessionMenuCapabilities())
            }
            assertTrue(SessionMenuAction.COPY_ID in actions)
            assertFalse(actions.any { it in listOf(SessionMenuAction.RENAME,
                SessionMenuAction.FORK, SessionMenuAction.NEW) })
        }
    }

    @Test fun clipboardFailureIsAnExplicitFailureAndNeverFallsBackToSharing() {
        val state = sessionCopyState("child", session(), "https://server.test", ServerProtocol.V1, true)
        var calls = 0
        assertEquals(SessionCopyResult.FAILED, copySessionValue(SessionMenuAction.COPY_ID, state) {
            calls++
            throw SecurityException("Clipboard unavailable")
        })
        assertEquals(1, calls)
        for (action in SessionMenuAction.entries - SessionMenuAction.COPY_ID) {
            assertEquals(SessionCopyResult.UNAVAILABLE, copySessionValue(action, state) { fail() })
        }
    }

    @Test fun clipboardAlwaysUsesDisplayedRootOrChildIdAndRejectsInvalidIds() {
        for (id in listOf("owner-parent", "child")) {
            val state = sessionCopyState(id, session(), "https://server.test", ServerProtocol.V2, true)
            var copied: String? = null
            assertEquals(SessionCopyResult.COPIED, copySessionValue(SessionMenuAction.COPY_ID, state) { copied = it })
            assertEquals(id, copied)
        }
        for (id in listOf("", " ", "child\n")) {
            val state = sessionCopyState(id, null, "", null, false)
            assertEquals(SessionCopyResult.UNAVAILABLE, copySessionValue(SessionMenuAction.COPY_ID, state) { fail() })
        }
    }
}
