package dev.minios.ocremote.ui.navigation

import dev.minios.ocremote.data.repository.SessionTab
import dev.minios.ocremote.domain.model.FavoriteSessionSnapshot
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.SessionMetadata
import dev.minios.ocremote.ui.screens.sessions.ServerSessionPreferences
import dev.minios.ocremote.ui.screens.sessions.SourceState
import dev.minios.ocremote.ui.screens.sessions.buildCrossServerSessionsState
import dev.minios.ocremote.ui.screens.sessions.favoriteSnapshotsForCache
import dev.minios.ocremote.ui.screens.sessions.visibleRootSessions
import org.junit.Assert.*
import org.junit.Test

class VoiceScratchDiscoveryTest {
    private val server = ServerConfig(id = "server", url = "https://fixture.invalid")
    private val ordinary = Session("ses_user", projectId = "project", directory = "/repo",
        title = "Voice reasoning", time = Session.Time(10, 20), serverId = server.id)
    private val scratch = ordinary.copy(id = "ses_scratch", metadata = SessionMetadata(true))
    private val sessions = listOf(scratch, ordinary)
    private val tracked = mapOf(server.id to sessions.mapTo(mutableSetOf()) { it.id })

    @Test fun normalAndArchivedRootListsExcludeOnlyMarkedSessions() {
        for (archived in listOf(false, true)) {
            val rows = sessions.map { it.copy(time = it.time.copy(archived = if (archived) 30 else null)) }
            assertEquals(listOf(ordinary.id), visibleRootSessions(rows, tracked.getValue(server.id), archived).map { it.id })
        }
        assertTrue(visibleRootSessions(listOf(ordinary.copy(parentId = "ses_parent")),
            tracked.getValue(server.id), false).isEmpty())
    }

    @Test fun sharePickerSearchAndDefaultResultsExcludeMarkedRootsDespiteIdenticalTitles() {
        for (query in listOf("", "Voice reasoning", "/repo", scratch.id)) {
            val result = buildSharePickerItems(listOf(server), sessions, tracked, setOf(server.id),
                emptyMap(), emptyList(), emptyList(), query)
            assertFalse(result.any { it.session.id == scratch.id })
            if (query != scratch.id) assertEquals(listOf(ordinary.id), result.map { it.session.id })
        }
    }

    @Test fun tabAddAndOpenTabSearchHideMarkedSessionsWithoutMutatingStoredTabsOrOtherServers() {
        val otherServer = server.copy(id = "other")
        val other = scratch.copy(serverId = otherServer.id, metadata = SessionMetadata())
        val rows = sessions + other
        val tabs = listOf(SessionTab(server.id, scratch.id, scratch.title.orEmpty()),
            SessionTab(server.id, ordinary.id, ordinary.title.orEmpty()),
            SessionTab(otherServer.id, scratch.id, other.title.orEmpty()))
        for (query in listOf("", "Voice reasoning")) {
            assertEquals(listOf(tabs[1], tabs[2]), filterWorkspaceTabs(tabs, listOf(server, otherServer), rows, query))
            val candidates = sessionTabCandidates(listOf(server), sessions, tracked, query)
            assertEquals(listOf(ordinary.id), candidates.map { it.second.id })
        }
        assertEquals(3, tabs.size) // Filtering is not tab deletion/history mutation.
    }

    @Test fun favoritesExcludeMarkedLiveAndSerializedSnapshotsWithoutUnknownTitleHeuristics() {
        val preferences = mapOf(server.id to ServerSessionPreferences(listOf(scratch.id, ordinary.id), emptyMap()))
        val snapshots = sessions.associate { "${server.id}:${it.id}" to FavoriteSessionSnapshot.from(it) }
        fun result(rows: List<Session>, trackedIds: Map<String, Set<String>>, saved: Map<String, FavoriteSessionSnapshot>) =
            buildCrossServerSessionsState(SourceState(listOf(server), rows, trackedIds, emptyMap(), emptyList()),
                preferences, emptySet(), emptyList(), saved).items.map { it.session.id }
        assertEquals(listOf(ordinary.id), result(sessions, tracked, snapshots))
        assertEquals(listOf(ordinary.id), result(emptyList(), emptyMap(), snapshots))
        // A known marker cannot be bypassed through an older unmarked favorite snapshot.
        val old = snapshots + ("${server.id}:${scratch.id}" to FavoriteSessionSnapshot.from(scratch.copy(metadata = SessionMetadata())))
        assertEquals(listOf(ordinary.id), result(sessions, emptyMap(), old))
    }

    @Test fun observedMarkerUpgradesOldFavoriteCacheBeforeDiscoveryFilteringForLaterOfflineUse() {
        val preferences = mapOf(server.id to ServerSessionPreferences(listOf(scratch.id, ordinary.id), emptyMap()))
        val source = SourceState(listOf(server), sessions, tracked, emptyMap(), emptyList())
        val cached = favoriteSnapshotsForCache(source, preferences, setOf(server.id))
        assertTrue(cached.getValue("${server.id}:${scratch.id}").toSession().isVoiceReasoning)
        val offline = buildCrossServerSessionsState(
            source.copy(sessions = emptyList(), serverSessions = emptyMap()),
            preferences, emptySet(), emptyList(), cached,
        )
        assertEquals(listOf(ordinary.id), offline.items.map { it.session.id })
        assertTrue(favoriteSnapshotsForCache(source, preferences, emptySet()).isEmpty())
        val archivedSource = source.copy(sessions = listOf(scratch.copy(time = scratch.time.copy(archived = 30))))
        assertTrue(favoriteSnapshotsForCache(archivedSource, preferences, setOf(server.id))
            .getValue("${server.id}:${scratch.id}").toSession().isVoiceReasoning)
    }
}
