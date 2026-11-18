package dev.minios.ocremote.ui.navigation

import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.domain.model.Session
import org.junit.Assert.assertEquals
import org.junit.Test

class ShareTargetPickerTest {
    @Test fun searchFindsOlderLoadedSessionsBeyondTheRecentLimit() {
        val server = ServerConfig(id = "a", url = "https://a.example")
        val sessions = (1..25).map { index ->
            Session("session-$index", title = "Chat $index", directory = "/projects/demo",
                time = Session.Time(1, index.toLong()), serverId = server.id)
        }
        fun search(query: String) = buildSharePickerItems(
            listOf(server), sessions, mapOf(server.id to sessions.map { it.id }.toSet()),
            setOf(server.id), emptyMap(), emptyList(), emptyList(), query,
        )
        assertEquals(15, search("  ").size)
        assertEquals(listOf("session-1"), search("  CHAT 1 ").filter { it.session.title == "Chat 1" }.map { it.session.id })
        assertEquals(25, search("DEMO").size)
        assertEquals(listOf("session-1"), search("session-1").filter { it.session.id == "session-1" }.map { it.session.id })
        assertEquals(emptyList<SharePickerItem>(), search("absent"))
    }

    @Test fun searchKeepsEligibilityAndServerScopedIdentity() {
        val a = ServerConfig(id = "a", url = "https://alpha.example")
        val b = ServerConfig(id = "b", url = "https://beta.example")
        val root = Session("same", title = "Match", time = Session.Time(1, 2), serverId = "a")
        val sessions = listOf(root, root.copy(serverId = "b"), root.copy(id = "child", parentId = "same"))
        val items = buildSharePickerItems(
            listOf(a, b), sessions, mapOf("a" to setOf("same", "child"), "b" to setOf("same")),
            setOf("a"), emptyMap(), emptyList(), emptyList(), "match",
        )
        assertEquals(listOf("a" to "same"), items.map { it.server.id to it.session.id })
    }

    @Test fun clonedSessionIdsAreMatchedToTheirActualServer() {
        val a = ServerConfig(id = "a", url = "https://a.example")
        val b = ServerConfig(id = "b", url = "https://b.example")
        val session = dev.minios.ocremote.domain.model.Session("same", title = "A",
            time = dev.minios.ocremote.domain.model.Session.Time(1, 2), serverId = "a")
        val items = buildSharePickerItems(listOf(a, b), listOf(session, session.copy(serverId = "b", title = "B")),
            mapOf("a" to setOf("same"), "b" to setOf("same")), setOf("a", "b"), emptyMap(), emptyList(), emptyList())
        assertEquals(setOf("a" to "A", "b" to "B"), items.map { it.server.id to it.session.title }.toSet())
    }

    @Test
    fun exposesOnlyServersWithLiveConnections() {
        val connected = ServerConfig(id = "connected", url = "https://connected.example")
        val disconnectedWithCache = ServerConfig(
            id = "disconnected",
            url = "https://disconnected.example",
            lastConnected = 123,
            isHealthy = true,
        )

        val result = connectedShareServers(
            servers = listOf(connected, disconnectedWithCache),
            connectedServerIds = setOf(connected.id),
        )

        assertEquals(listOf(connected), result)
    }
}
