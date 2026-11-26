package dev.minios.ocremote.ui.navigation

import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.service.OpenCodeConnectionService
import org.junit.Assert.*
import org.junit.Test

class NotificationSessionNavigationTest {
    private val legacyExtras = mapOf(
        "server_url" to "https://legacy-user:legacy-password@old.test/proxy",
        "server_username" to "legacy-user",
        "server_password" to "legacy-password",
        "server_name" to "legacy-name",
        "session_path" to "/old-directory/session/parent",
    )

    @Test fun currentProfileAndRawChildIdWinOverAllLegacyExtras() {
        val server = ServerConfig(id = "server-2", url = "https://current.test/proxy", username = "current-user")
        val extras = legacyExtras + mapOf(
            OpenCodeConnectionService.EXTRA_SERVER_ID to server.id,
            OpenCodeConnectionService.EXTRA_SESSION_ID to "nested child/%+é",
        )
        val keysRead = mutableListOf<String>()
        val target = requireNotNull(notificationSessionTarget { key ->
            keysRead += key
            extras[key]
        })
        val saved = notificationSessionServer(target, listOf(server.copy(id = "server-1"), server))

        assertEquals(listOf("server_id", "sessionId"), keysRead)
        assertEquals(NotificationSessionTarget("server-2", "nested child/%+é"), target)
        assertSame(server, saved)
        assertNull(saved?.password)
    }

    @Test fun nativeRouteKeepsEncodedChildIdentity() {
        assertEquals(
            "chat?serverId=profile-b&sessionId=nested%20child%2F%25%2B%C3%A9&openTerminal=false",
            Screen.Chat.createRoute("profile-b", "nested child/%+é"),
        )
    }

    @Test fun legacyExtrasCannotSupplyMissingOrInvalidIds() {
        val serverExtra = OpenCodeConnectionService.EXTRA_SERVER_ID
        val sessionExtra = OpenCodeConnectionService.EXTRA_SESSION_ID
        assertNull(notificationSessionTarget(legacyExtras::get))
        assertNull(notificationSessionTarget((legacyExtras + (serverExtra to "server-2"))::get))
        assertNull(notificationSessionTarget((legacyExtras + (sessionExtra to "ses_child"))::get))

        for (invalid in listOf("", " \t ", ".", "..", "bad\nID")) {
            val withInvalidServer = legacyExtras + mapOf(serverExtra to invalid, sessionExtra to "ses_child")
            val withInvalidSession = legacyExtras + mapOf(serverExtra to "server-2", sessionExtra to invalid)
            assertNull(notificationSessionTarget(withInvalidServer::get))
            assertNull(notificationSessionTarget(withInvalidSession::get))
        }
    }

    @Test fun removedAndDuplicateProfileIdsFailClosed() {
        val removed = ServerConfig(id = "profile-b", url = "https://shared.test")
        val other = removed.copy(id = "profile-a")
        val target = NotificationSessionTarget(removed.id, "shared")
        assertNull(notificationSessionServer(target, listOf(other)))
        assertNull(notificationSessionServer(target, listOf(removed, removed.copy(password = "different"))))
    }
}
