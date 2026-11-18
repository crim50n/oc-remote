package dev.minios.ocremote.ui.screens.guiplugin

import dev.minios.ocremote.data.repository.EventReducer
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.SseEvent
import org.junit.Assert.*
import org.junit.Test

class GuiPluginEpochTest {
    @Test fun sessionMoveAbaAdvancesEpochButRenameAndStaleMoveDoNot() {
        val reducer = EventReducer()
        reducer.upsertSession("server", Session("s", directory = "/a", time = Session.Time(1, 1)))
        reducer.processEvent(SseEvent.SessionMoved("s", "/b", null, "project", 2), "server")
        reducer.processEvent(SseEvent.SessionMoved("s", "/a", null, "project", 3), "server")
        assertEquals("/a", reducer.sessions.value.single().directory)
        assertEquals(2L, reducer.sessionLocationRevisions.value["s"])
        reducer.processEvent(SseEvent.SessionRenamed("s", "live title", 4), "server")
        reducer.processEvent(SseEvent.SessionMoved("s", "/stale", null, "project", 2), "server")
        assertEquals(2L, reducer.sessionLocationRevisions.value["s"])
        reducer.upsertSession("server", reducer.sessions.value.single().copy(directory = "/c", time = Session.Time(1, 5)))
        assertEquals(3L, reducer.sessionLocationRevisions.value["s"])
    }

    @Test fun configurationAbaObservableEpochMatchesPublicationGuard() {
        val connections = ServerConnectionStateRepository()
        val a = ServerConfig(id = "server", url = "https://a.example")
        connections.updateConfigurations(listOf(a))
        val epoch = connections.configurationRevision(a.id)
        connections.updateConfigurations(listOf(a.copy(url = "https://b.example")))
        connections.updateConfigurations(listOf(a))
        assertEquals(epoch + 2, connections.configurationRevisions.value[a.id])
        assertEquals(connections.configurationRevision(a.id), connections.configurationRevisions.value[a.id])
        connections.updateConfigurations(listOf(a.copy(name = "Renamed")))
        assertEquals(epoch + 2, connections.configurationRevisions.value[a.id])
    }
}
