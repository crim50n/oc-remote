package dev.minios.ocremote.data.repository

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class WorkspacePageTabsTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test fun settingsIsOneTabAndCanBeClosedAndRestoredBesideASession() {
        val session = SessionTab("server", "chat", "Chat")
        val settings = PageTab(WorkspacePage.SETTINGS, "Settings")
        val open = BrowserTabs().open(session).open(settings).open(settings)
        assertEquals(2, open.tabs.size)
        val closed = open.close(setOf(settings.key), settings.key)
        assertEquals(session.key, closed.activeKey)
        val restored = json.decodeFromString<BrowserTabs>(json.encodeToString(closed.state)).restore()
        assertEquals(listOf(session, settings), restored.state.tabs)
        assertEquals(settings.key, restored.activeKey)
    }

    @Test fun oldSessionOnlyStateMigratesWithoutLosingClosedHistory() {
        val state = decodeBrowserTabs(json, """{"tabs":[{"serverId":"s","sessionId":"one"}],"closed":[{"tab":{"serverId":"s","sessionId":"two"},"index":1}]}""")
        assertTrue(state.tabs.single() is SessionTab)
        assertEquals("s:two", state.restore().activeKey)
    }

    @Test fun scopedPagesHaveDistinctKeysWithoutPersistingConnectionSecrets() {
        val first = PageTab(WorkspacePage.FILES, "Files", serverId = "server", directory = "/first")
        val second = first.copy(directory = "/second")
        assertNotEquals(first.key, second.key)
        val encoded = json.encodeToString(BrowserTabs(listOf(first, second)))
        assertFalse(encoded.contains("password"))
        assertFalse(encoded.contains("serverUrl"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun serverPageRequiresAServerIdentity() {
        PageTab(WorkspacePage.FILES, "Files")
    }

    @Test fun workspaceFileTabsRemainDistinctAcrossCloseAndRestore() {
        val host = PageTab(WorkspacePage.FILES, "Files", serverId = "server", directory = "/project", filePath = "README.md")
        val first = host.copy(workspaceId = "wrk_first")
        val second = host.copy(workspaceId = "wrk_second")
        val tabs = BrowserTabs().open(host).open(first).open(second)
        assertEquals(3, tabs.tabs.size)
        val closed = tabs.close(setOf(first.key), first.key)
        val restored = json.decodeFromString<BrowserTabs>(json.encodeToString(closed.state)).restore()
        assertEquals(first.key, restored.activeKey)
        assertEquals(setOf(host.key, first.key, second.key), restored.state.tabs.map { it.key }.toSet())
        assertEquals("wrk_first", (restored.state.tabs.single { it.key == first.key } as PageTab).workspaceId)
        val legacy = json.decodeFromString<PageTab>("""{"page":"FILES","title":"Files","serverId":"server","directory":"/project","filePath":"README.md"}""")
        assertEquals(host.key, legacy.key)
    }
}
