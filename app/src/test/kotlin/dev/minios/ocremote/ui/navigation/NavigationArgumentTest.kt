package dev.minios.ocremote.ui.navigation

import dev.minios.ocremote.data.api.ServerProtocol
import dev.minios.ocremote.data.repository.PageTab
import dev.minios.ocremote.data.repository.WorkspacePage
import dev.minios.ocremote.domain.model.ServerConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Base64

class NavigationArgumentTest {
    @Test
    fun `route arguments encode percent plus and spaces exactly once`() {
        val value = "abc%NR xyz+%25"
        val encoded = encodeNavigationArgument(value)

        assertEquals("abc%25NR%20xyz%2B%2525", encoded)
        assertEquals(value, URLDecoder.decode(encoded, StandardCharsets.UTF_8.name()))
    }

    @Test
    fun `chat route carries exact owner and terminal identity without connection arguments`() {
        val route = Screen.Chat.createRoute(
            serverId = "server%id",
            sessionId = "session%id/child",
            openTerminal = true,
            ownerTabKey = "server%id:root",
        )

        assertEquals("chat?serverId=server%25id&sessionId=session%25id%2Fchild&openTerminal=true&ownerTabKey=server%25id%3Aroot", route)
    }

    @Test
    fun `server destinations declare only their allowed arguments`() {
        val routes = listOf(
            Triple(Screen.SessionList, Screen.SessionList.createRoute("id"), listOf("serverId")),
            Triple(Screen.Worktrees, Screen.Worktrees.createRoute("id"), listOf("serverId")),
            Triple(Screen.ServerSettings, Screen.ServerSettings.createRoute("id"), listOf("serverId")),
            Triple(Screen.ServerProviders, Screen.ServerProviders.createRoute("id"), listOf("serverId")),
            Triple(Screen.ServerModelFilter, Screen.ServerModelFilter.createRoute("id"), listOf("serverId")),
            Triple(Screen.ServerMcp, Screen.ServerMcp.createRoute("id"), listOf("serverId")),
            Triple(Screen.ChatMcp, requireNotNull(Screen.ChatMcp.createRoute("id", "session", "/dir", "rev", 0)),
                listOf("serverId", "sessionId", "directory", "profileRevision", "locationRevision")),
            Triple(Screen.ServerExtensions, Screen.ServerExtensions.createRoute("id"), listOf("serverId")),
            Triple(Screen.Chat, Screen.Chat.createRoute("id", "child", ownerTabKey = "id:root"),
                listOf("serverId", "sessionId", "openTerminal", "ownerTabKey")),
            Triple(Screen.WorkspaceFiles, Screen.WorkspaceFiles.createRoute("id", "/dir", "file", "workspace"),
                listOf("serverId", "directory", "filePath", "workspaceId")),
            Triple(Screen.WebView, requireNotNull(Screen.WebView.createRoute("id", "/session/child")),
                listOf("serverId", "initialPath")),
        )
        for ((screen, route, keys) in routes) {
            assertEquals(keys, screen.arguments.map { it.name })
            assertEquals(keys, screen.routePattern.queryKeys())
            assertEquals(keys, route.queryKeys())
        }
    }

    @Test
    fun `chat mcp requires a directory and saved profile revision without changing the server settings route`() {
        assertNull(Screen.ChatMcp.createRoute("profile", "session", "", "revision", 0))
        assertNull(Screen.ChatMcp.createRoute("profile", "session", "/path\nbroken", "revision", 0))
        assertNull(Screen.ChatMcp.createRoute("profile", "session", "/path", null, 0))
        assertNull(Screen.ChatMcp.createRoute("profile", "", "/path", "revision", 0))
        assertEquals(
            "chat_mcp?serverId=profile%2B1&sessionId=session%2F1&directory=%2Fwork%2Fcheckout%20%252B%20%26%20%23%20" +
                "&profileRevision=revision&locationRevision=7",
            Screen.ChatMcp.createRoute("profile+1", "session/1", "/work/checkout %2B & # ", "revision", 7),
        )
        val global = PageTab(WorkspacePage.MCP, "MCP servers", "profile+1")
        val profile = ServerConfig("profile+1", "https://fixture.test")
        assertEquals("server_mcp?serverId=profile%2B1", workspacePageRoute(global, listOf(profile)))
    }

    @Test
    fun `voice settings tab restores globally while extensions restores only its exact server`() {
        val profile = ServerConfig("profile%id", "https://shared.test", password = "not-a-route-argument")
        val other = profile.copy(id = "other")
        val voice = PageTab(WorkspacePage.VOICE_SETTINGS, "Voice")
        val extensions = PageTab(WorkspacePage.EXTENSIONS, "Extensions", profile.id)

        assertEquals(Screen.VoiceSettings.route, workspacePageRoute(voice, emptyList()))
        assertFalse(Screen.VoiceSettings.route.contains('?'))
        assertEquals("server_extensions?serverId=profile%25id", workspacePageRoute(extensions, listOf(other, profile)))
        assertNull(workspacePageRoute(extensions, listOf(other)))
    }

    @Test
    fun `saved server lookup ignores matching URLs and rejects missing or ambiguous IDs`() {
        val other = ServerConfig("other", "https://same.test", "username-marker", "password-marker", "name-marker")
        val requested = other.copy(id = "requested", password = null)
        val servers = listOf(other, requested)
        assertEquals(requested, exactNavigationServer(servers, "requested"))
        assertNull(exactNavigationServer(servers, "deleted"))
        assertNull(exactNavigationServer(servers, ""))
        assertNull(exactNavigationServer(servers + requested.copy(password = "stale"), "requested"))

        val tab = PageTab(WorkspacePage.FILES, "Project", "requested", "/project/a", "file:///project/a/readme",
            workspaceId = "workspace/a")
        val route = workspacePageRoute(tab, servers)
        assertEquals(Screen.WorkspaceFiles.createRoute("requested", tab.directory, tab.filePath.orEmpty(), tab.workspaceId), route)
        assertNull(workspacePageRoute(tab, listOf(other)))
        assertEquals(route, workspacePageRoute(tab, listOf(requested.copy(password = "updated-marker"))))
        for (unwanted in listOf("same.test", "username-marker", "password-marker", "name-marker", "updated-marker")) {
            assertFalse(route.orEmpty().contains(unwanted))
        }
    }

    @Test
    fun `web route drops the upstream GUI server key and resolves it again from the current proxy base`() {
        val previousBase = "https://previous.test/proxy"
        val currentBase = "https://current.test/proxy/a%20b"
        val id = "child /?#%+é"
        val link = requireNotNull(sessionWebLink(previousBase, ServerProtocol.V2, id))
        val initialPath = requireNotNull(sessionWebNavigationPath(link.path))
        val route = requireNotNull(Screen.WebView.createRoute("profile", initialPath))
        assertFalse(route.contains(Base64.getUrlEncoder().withoutPadding().encodeToString(previousBase.toByteArray())))
        assertFalse(route.contains(previousBase))
        val decodedPath = URLDecoder.decode(route.substringAfter("&initialPath="), StandardCharsets.UTF_8.name())
        assertEquals(requireNotNull(sessionWebLink(currentBase, ServerProtocol.V2, id)).path,
            webViewPathForServer(currentBase, decodedPath))
        assertEquals("webview?serverId=profile", Screen.WebView.createRoute("profile"))
    }

    @Test
    fun `web route and consumer reject nonrelative or unrecognized paths without a root fallback`() {
        val malformed = listOf(
            "https://other.test/session/x", "//other.test/session/x", "/%2fother.test/session/x", "\\other.test",
            "/session/%2e%2e", "/session/a%2f..%2fb", "/session/%5cother.test", "/session/%0dcontrol",
            "/session/%ZZ", "/session/x?secret=y", "/session/x#secret", "/server/c2VjcmV0/session/x",
        )
        for (path in malformed) {
            assertNull(path, Screen.WebView.createRoute("profile", path))
            assertNull(path, webViewPathForServer("https://fixture.test", path))
        }
        assertNotNull(Screen.WebView.createRoute("profile", "/session/child%2B%25"))
    }

    private fun String.queryKeys() = substringAfter('?').split('&').map { it.substringBefore('=') }
}
