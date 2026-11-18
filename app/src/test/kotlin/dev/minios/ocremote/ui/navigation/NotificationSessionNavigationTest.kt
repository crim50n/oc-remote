package dev.minios.ocremote.ui.navigation

import dev.minios.ocremote.data.api.ServerProtocol
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class NotificationSessionNavigationTest {
    @Test fun rawChildIdOverridesStaleParentPathForBothProtocolsAndServers() {
        for (protocol in ServerProtocol.entries) {
            for (base in listOf("https://one.test", "https://two.test/proxy")) {
                val destination = notificationSessionDestination(false, "$base?token=hidden#secret", protocol,
                    "nested child/%+é", "/old-directory/session/parent") as NotificationSessionDestination.Web
                val link = destination.link
                assertEquals(base, link.baseUrl)
                assertEquals("nested%20child%2F%25%2B%C3%A9", link.path.substringAfter("/session/"))
                assertEquals(base, String(Base64.getUrlDecoder().decode(link.path.split('/')[2]), Charsets.UTF_8))
                assertFalse(link.url.contains("hidden"))
                assertFalse(link.url.contains("old-directory"))
            }
        }
    }

    @Test fun oldNotificationsRecoverAnIdButNeverUseTheirPathAsAUrl() {
        assertEquals("child", notificationSessionId("", "/L2ZpeHR1cmU/session/child/"))
        assertEquals("child /+é", notificationSessionId("", "/server/old-key/session/child%20%2F+%C3%A9"))
        for (path in listOf("https://evil.test/session/child", "//evil.test/session/child", "/session/child",
            "/server/key/session/child?token=secret", "/server/key/session/child#fragment",
            "/server/key/session/%ZZ", "/server/key/session/%0A", "/server/key/session/..")) {
            assertNull(path, notificationSessionId("", path))
        }
        assertEquals("actual-child", notificationSessionId("actual-child", "https://evil.test"))
        assertNull(notificationSessionId("bad\nID", "/dir/session/other"))
    }

    @Test fun unknownProtocolDoesNotProduceAWebRouteAndSanitizedRootIsAvailable() {
        val id = notificationSessionId("actual-child", "")!!
        assertEquals("actual-child", id) // Native fallback retains the ID even without a cached session.
        assertNull(sessionWebLink("https://user:password@host/proxy?token=secret#fragment", null, id))
        assertEquals("https://host/proxy", sessionWebBaseUrl("https://user:password@host/proxy?token=secret#fragment"))
        assertNull(sessionWebBaseUrl("javascript:alert(1)"))
        assertEquals(NotificationSessionDestination.Native("actual-child"),
            notificationSessionDestination(false, "https://host", null, "actual-child", ""))
        for (protocol in ServerProtocol.entries) {
            assertEquals(NotificationSessionDestination.Native("actual-child"),
                notificationSessionDestination(true, "https://host", protocol, "actual-child", "/dir/session/parent"))
        }
        assertEquals(NotificationSessionDestination.Web(SessionWebLink("https://host", "")),
            notificationSessionDestination(false, "https://user:password@host?token=secret", null, "", ""))
        assertNull(notificationSessionDestination(false, "javascript:alert(1)", null, "", ""))
    }

    @Test fun inPlaceNavigationRequiresSameSanitizedBaseAndAuthentication() {
        assertTrue(notificationCanReuseWebView("HTTPS://HOST:443/proxy/", "user", "password",
            "https://host/proxy", "user", "password"))
        assertTrue(notificationCanReuseWebView("https://host/proxy", "user", "password",
            "HTTPS://HOST:443/proxy/", "user", "password"))
        for ((base, user, password) in listOf(
            Triple("https://other.test/proxy", "user", "password"),
            Triple("https://host/other", "user", "password"),
            Triple("https://host/proxy", "other", "password"),
            Triple("https://host/proxy", "user", "new-password"),
            Triple("javascript:alert(1)", "user", "password"),
        )) {
            assertFalse(notificationCanReuseWebView(base, user, password, "https://host/proxy", "user", "password"))
        }
    }
}
