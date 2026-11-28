package dev.minios.ocremote.ui.navigation

import dev.minios.ocremote.data.repository.BrowserTabs
import dev.minios.ocremote.data.repository.PageTab
import dev.minios.ocremote.data.repository.WorkspacePage
import dev.minios.ocremote.data.repository.decodeBrowserTabs
import dev.minios.ocremote.domain.model.ServerConfig
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerExtensionsNavigationTest {
    @Test
    fun persistedExtensionsTabUsesOnlyTheExactSavedProfile() {
        val requested = ServerConfig("requested+id", "https://same.test", "saved-user", "saved-password")
        val other = requested.copy(id = "another-id")
        val tab = PageTab(WorkspacePage.EXTENSIONS, "Extensions", requested.id)
        val encoded = Json.encodeToString(BrowserTabs.serializer(), BrowserTabs().open(tab).open(tab))
        val restored = decodeBrowserTabs(Json, encoded).tabs.single() as PageTab

        assertEquals(tab.key, restored.key)
        assertTrue(workspaceTabAvailable(restored, listOf(other, requested)))
        val route = "server_extensions?serverId=requested%2Bid"
        assertEquals(route, workspacePageRoute(restored, listOf(other, requested)))
        assertEquals(route, workspacePageRoute(restored, listOf(requested.copy(password = null))))
        assertEquals(listOf("serverId"), Screen.ServerExtensions.arguments.map { it.name })

        assertFalse(workspaceTabAvailable(restored, listOf(other)))
        assertNull(workspacePageRoute(restored, listOf(other)))
        val ambiguous = listOf(requested, requested.copy(password = "obsolete"))
        assertFalse(workspaceTabAvailable(restored, ambiguous))
        assertNull(workspacePageRoute(restored, ambiguous))
    }
}
