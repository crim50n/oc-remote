package dev.minios.ocremote.ui.navigation

import dev.minios.ocremote.data.api.ServerProtocol
import org.junit.Assert.*
import org.junit.Test
import java.net.URI
import java.util.Base64

class SessionWebLinkTest {
    @Test fun bothUpstreamVersionsUseServerKeyAndActualRootChildOrNestedId() {
        for (protocol in ServerProtocol.entries) {
            for (id in listOf("root", "child", "nested-child")) {
                assertEquals("https://example.com:4096/server/aHR0cHM6Ly9leGFtcGxlLmNvbTo0MDk2/session/$id",
                    sessionWebLink("https://example.com:4096/", protocol, id)?.url)
            }
        }
    }

    @Test fun proxyBasePathEscapesIpv6AndNonDefaultPortArePreserved() {
        val base = "https://[::1]:8443/proxy/a%20b/%25literal"
        val link = sessionWebLink("$base///", ServerProtocol.V2, "child /?#%+é")!!
        assertEquals(base, link.baseUrl)
        assertEquals("child%20%2F%3F%23%25%2B%C3%A9", link.path.substringAfter("/session/"))
        assertEquals(base, String(Base64.getUrlDecoder().decode(link.path.split('/')[2]), Charsets.UTF_8))
        assertEquals("/proxy/a%20b/%25literal${link.path}", URI(link.url).rawPath)
    }

    @Test fun credentialsAreRemovedFromBothVisibleUrlAndEncodedServerKey() {
        val link = sessionWebLink("https://user:p%40ss@example.test/proxy?auth_token=secret&token=other#password",
            ServerProtocol.V1, "child")!!
        val uri = URI(link.url)
        assertNull(uri.userInfo)
        assertNull(uri.query)
        assertNull(uri.fragment)
        assertEquals("https://example.test/proxy", link.baseUrl)
        assertEquals(link.baseUrl, String(Base64.getUrlDecoder().decode(link.path.split('/')[2]), Charsets.UTF_8))
        assertFalse(link.url.contains("secret"))
    }

    @Test fun missingProtocolAndInvalidInputsDoNotInventRoutes() {
        assertNull(sessionWebLink("https://example.test", null, "child"))
        for (base in listOf("", "example.test", "file:///tmp/gui", "javascript:alert(1)", "https:///broken",
            "https://host:99999", "https://host/%ZZ", "https://host/\n")) {
            assertNull(base, sessionWebLink(base, ServerProtocol.V2, "child"))
        }
        for (id in listOf("", " ", ".", "..", "bad\nID")) {
            assertNull(id, sessionWebLink("https://example.test", ServerProtocol.V2, id))
        }
    }

    @Test fun sameSessionOnDifferentServersAndBasePathsHasDifferentLinks() {
        val links = listOf("https://one.test", "https://two.test", "https://one.test/proxy").map {
            sessionWebLink(it, ServerProtocol.V2, "same-id")!!.url
        }
        assertEquals(3, links.distinct().size)
    }

    @Test fun servedGuiOriginUsesCanonicalHostSchemeAndDefaultPortWithoutLosingProxyPath() {
        assertEquals(sessionWebLink("https://example.test/proxy", ServerProtocol.V2, "child"),
            sessionWebLink("HTTPS://EXAMPLE.TEST:443/proxy/", ServerProtocol.V2, "child"))
        assertEquals(sessionWebLink("http://example.test", ServerProtocol.V1, "child"),
            sessionWebLink("HTTP://EXAMPLE.TEST:80", ServerProtocol.V1, "child"))
        assertEquals("https://example.test/%E9%A1%B9%E7%9B%AE", sessionWebLink("https://example.test/项目", ServerProtocol.V2, "child")?.baseUrl)
    }
}
