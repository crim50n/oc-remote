package dev.minios.ocremote

import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.ui.navigation.NotificationSessionTarget
import dev.minios.ocremote.ui.navigation.notificationSessionServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class MainActivityTest {
    private val first = ServerConfig(
        id = "server-1",
        url = "https://example.test/proxy",
        username = "first-user",
        password = "first-profile-only",
    )
    private val second = first.copy(id = "server-2", username = "second-user", password = "second-profile-only")
    private val sessionId = "ses_shared"

    @Test
    fun `notification resolves the selected profile when both have the same URL and session ID`() {
        val servers = listOf(first, second)

        assertSame(second, notificationSessionServer(NotificationSessionTarget(second.id, sessionId), servers))
        assertSame(first, notificationSessionServer(NotificationSessionTarget(first.id, sessionId), servers.reversed()))
    }

    @Test
    fun `notification uses the current record after a connection edit or password clear`() {
        val target = NotificationSessionTarget(second.id, sessionId)
        val edited = second.copy(url = "https://new.example.test", username = "new-user", password = "new-password")
        val cleared = edited.copy(password = null)

        assertSame(edited, notificationSessionServer(target, listOf(first, edited)))
        val resolved = notificationSessionServer(target, listOf(first, cleared))
        assertSame(cleared, resolved)
        assertEquals("https://new.example.test", resolved?.url)
        assertEquals("new-user", resolved?.username)
        assertNull(resolved?.password)
    }

    @Test
    fun `no match is returned for deleted or ambiguous server IDs`() {
        val target = NotificationSessionTarget(second.id, sessionId)

        assertNull(notificationSessionServer(target, listOf(first)))
        assertNull(notificationSessionServer(target, emptyList()))
        assertNull(notificationSessionServer(target, listOf(second, second.copy(username = "ambiguous"))))
        assertNull(notificationSessionServer(target.copy(serverId = " ${second.id} "), listOf(second)))
    }
}
