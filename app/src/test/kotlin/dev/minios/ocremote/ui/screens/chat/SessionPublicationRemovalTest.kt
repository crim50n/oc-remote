package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.data.api.CommandInfo
import dev.minios.ocremote.data.api.ServerProtocol
import dev.minios.ocremote.data.api.isObsoleteSessionSharingCommand
import dev.minios.ocremote.data.api.isObsoleteSessionSharingPrompt
import dev.minios.ocremote.domain.model.Session
import org.junit.Assert.*
import org.junit.Test

class SessionPublicationRemovalTest {
    @Test fun obsoleteCommandsAreReservedForManualAndStaleDispatchWithoutBlockingOrdinaryPrompts() {
        for (command in listOf("share", "unshare", "/share", " /UNSHARE ", "/share argument", "/Unshare\nargument")) {
            assertTrue(command, isObsoleteSessionSharingCommand(command))
        }
        for (prompt in listOf("/share", " /UNSHARE ", "/share now", "/unshare\nnow")) {
            assertTrue(prompt, isObsoleteSessionSharingPrompt(prompt))
        }
        for (prompt in listOf("share ideas", "unshare", "Explain /share", "/shareable", "/unshared", "/review")) {
            assertFalse(prompt, isObsoleteSessionSharingPrompt(prompt))
        }
    }

    @Test fun catalogsAndStaleClientSnapshotsCannotResurrectSharingSuggestions() {
        val client = listOf(SlashCommand("share", "old", "client"), SlashCommand("unshare", "old", "client"),
            SlashCommand("new", "new", "client"))
        val server = listOf("/SHARE", "unshare", "review", "new", "btw").map { CommandInfo(name = it) }
        assertEquals(listOf("new", "review"), sessionSlashCommands(client, server).map { it.name })
    }

    @Test fun historicalShareDataNeverAddsPublicationOrChangesIdExportAndWebActions() {
        for (protocol in listOf(null, ServerProtocol.V1, ServerProtocol.V2)) {
            for (url in listOf(null, "", "https://historical.example/s/old")) for (desktop in listOf(false, true)) {
                val session = Session("child", time = Session.Time(1, 1), share = url?.let { Session.Share(it) })
                val copy = sessionCopyState("child", session, "https://server.test/proxy", protocol, true)
                assertEquals("child", copy.sessionId)
                val actions = sessionMenuActions(SessionMenuSection.DATA, true, desktop,
                    protocol == ServerProtocol.V2, false, SessionMenuCapabilities())
                assertEquals(listOf(SessionMenuAction.COPY_ID, SessionMenuAction.EXPORT, SessionMenuAction.WEB), actions)
                assertEquals(url, session.share?.url) // No data rewrite or implicit local cleanup.
            }
        }
    }
}
