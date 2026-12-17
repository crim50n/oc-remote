package dev.minios.ocremote.ui.screens.sessions

import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.SessionStatus
import org.junit.Assert.assertEquals
import org.junit.Test

class SessionListOptionsTest {
    private fun row(name: String, created: Long, updated: Long, pin: Int? = null) =
        SessionItem(Session(id = name, title = name, time = Session.Time(created, updated)), favoriteIndex = pin)

    private val rows = listOf(
        row("Beta", 20, 40),
        row("alpha", 10, 50),
        row("Third", 30, 30),
        row("Pinned", 2, 4, 1),
        row("Star", 1, 3, 0),
    )

    @Test fun sortPreservesManualFavoritesAndSeparatesCreationFromActivity() {
        fun ids(sort: SessionSort) = rows.sortedWith(sessionOrder(sort, setOf("Beta"))).map { it.session.id }
        assertEquals(listOf("Star", "Pinned", "alpha", "Beta", "Third"), ids(SessionSort.UPDATED))
        assertEquals(listOf("Star", "Pinned", "Third", "Beta", "alpha"), ids(SessionSort.CREATED))
        assertEquals(listOf("Star", "Pinned", "alpha", "Beta", "Third"), ids(SessionSort.TITLE))
        assertEquals(listOf("Star", "Pinned", "Beta", "alpha", "Third"), ids(SessionSort.UNREAD))
    }

    @Test fun filtersIntersectProjectSearchAndDropEmptyGroups() {
        val groups = listOf(
            ProjectSessionGroup("p", "Mobile", "/project", rows, branch = "release"),
            ProjectSessionGroup("q", "Desktop", "/desktop", listOf(row("Elsewhere", 2, 3))),
        )
        val result = visibleSessionGroups(groups, "RELEASE", SessionSort.UPDATED, SessionFilter.UNREAD,
            setOf("Third", "Elsewhere"))
        assertEquals(listOf("Third"), result.single().sessions.map { it.session.id })
        val busy = rows[0].copy(status = SessionStatus.Busy)
        val retry = rows[1].copy(status = SessionStatus.Retry(2, "retry", 50))
        val running = visibleSessionGroups(listOf(groups[0].copy(sessions = listOf(busy, retry, rows[2]))),
            "", SessionSort.UPDATED, SessionFilter.RUNNING, emptySet())
        assertEquals(listOf(retry, busy), running.single().sessions)
    }

    @Test fun unreadFirstPromotesProjectsWithoutBreakingPinnedOrder() {
        val groups = listOf(
            ProjectSessionGroup("p", "Mobile", "/project", rows.take(2)),
            ProjectSessionGroup("q", "Desktop", "/desktop", listOf(rows[2], row("Fresh", 60, 60))),
            ProjectSessionGroup("r", "Web", "/web", rows.takeLast(2)),
        )
        val sorted = visibleSessionGroups(groups, "", SessionSort.UNREAD, SessionFilter.ALL, setOf("Beta"))
        assertEquals(listOf("r", "p", "q"), sorted.map { it.projectId })
        assertEquals("Beta", sorted[1].sessions.first().session.id)
        assertEquals(listOf("q", "p"), visibleSessionGroups(groups.take(2), "", SessionSort.TITLE,
            SessionFilter.ALL, emptySet()).map { it.projectId })
    }
}
