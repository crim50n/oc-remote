package dev.minios.ocremote.ui.navigation

import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.ui.screens.server.VoiceCodingProblem
import dev.minios.ocremote.ui.screens.server.VoiceSessionGuard
import dev.minios.ocremote.ui.screens.server.VoiceSessionLaunch
import org.junit.Assert.*
import org.junit.Test

class VoiceCodingNavigationTest {
    private val launch = VoiceSessionLaunch("original-server", "ses_original", "/original", null,
        1, 2, sessionCreatedAt = 10, sessionProjectId = "original-project")
    private val server = ServerConfig("original-server", "https://original.example", "user", "password", "Original")
    private val original = Session("ses_original", projectId = "original-project", directory = "/original",
        time = Session.Time(10, 10), serverId = server.id)

    @Test fun notificationReturnOverUnrelatedScreenOpensOriginalChatAndPermissionControls() {
        val destination = voiceCodingNavigation(launch, server, listOf(original),
            previousMatches = false, targetCurrent = true) as VoiceCodingNavigation.Open
        assertEquals(Screen.Chat.createRoute(server.url, server.username, server.password.orEmpty(),
            server.displayName, server.id, original.id), destination.route)
        assertTrue(destination.route.contains("serverId=original-server"))
        assertTrue(destination.route.contains("sessionId=ses_original"))
    }

    @Test fun originalUnderlyingChatUsesPopRatherThanCreatingAnotherScreenOrCall() {
        assertSame(VoiceCodingNavigation.Pop, voiceCodingNavigation(launch, server, listOf(original),
            previousMatches = true, targetCurrent = true))
    }

    @Test fun retiredMissingMovedArchivedAndWrongServerTargetsCannotBeNavigatedTo() {
        val guard = VoiceSessionGuard(launch)
        guard.retire(VoiceCodingProblem.CHANGED)
        assertNull(voiceCodingNavigation(launch, server, listOf(original), false,
            guard.check(listOf(original), 1, 2) == null))
        for (sessions in listOf(emptyList(), listOf(original.copy(directory = "/other")),
            listOf(original.copy(time = original.time.copy(archived = 20))),
            listOf(original.copy(serverId = "other-server")))) {
            assertNull(voiceCodingNavigation(launch, server, sessions, false, true))
        }
        assertNull(voiceCodingNavigation(launch, server.copy(id = "different"), listOf(original), false, true))
    }
}
