package dev.minios.ocremote.data.network

import dev.minios.ocremote.data.voice.VoiceProxyConfiguration
import dev.minios.ocremote.data.repository.LocalServerManager
import org.junit.Assert.*
import org.junit.Test

class ProxyExclusionsTest {
    @Test fun defaultsAreSharedWithBothRuntimeVariantsAndSavedListsAreNotReplaced() {
        assertEquals(LocalServerManager.DEFAULT_NO_PROXY_LIST, VoiceProxyConfiguration().noProxy)
        assertEquals("exact.internal", VoiceProxyConfiguration(noProxy = "exact.internal").validated().noProxy)
    }
    @Test fun normalizationMatchesCommaSeparatedRuntimeInput() {
        val rules = ProxyExclusions.parse(" localhost ,\n127.0.0.1, , 10.0.0.0/8 ,localhost,EXAMPLE.COM ")
        assertEquals("localhost,127.0.0.1,10.0.0.0/8,example.com", rules.normalized)
        assertTrue(rules.matches("EXAMPLE.COM."))
        assertFalse(rules.matches("child.example.com"))
    }
    @Test fun domainWildcardsAreBoundariesNotSubstringMatches() {
        val rules = ProxyExclusions.parse(".internal,*.example.com")
        for (host in listOf("internal", "a.internal", "example.com", "b.example.com")) assertTrue(rules.matches(host))
        for (host in listOf("evilinternal", "internal.evil", "example.com.evil")) assertFalse(rules.matches(host))
        assertTrue(ProxyExclusions.parse("*").matches("any.invalid"))
    }
    @Test fun expandedCompressedAndMappedIpv6AreParsedNumerically() {
        assertTrue(ProxyExclusions.parse("::1").matches("[0:0:0:0:0:0:0:1]"))
        assertTrue(ProxyExclusions.parse("::ffff:192.0.2.0/120").matches("::ffff:c000:201"))
        assertFalse(ProxyExclusions.parse("::ffff:192.0.2.0/120").matches("::ffff:192.0.3.1"))
        assertTrue(ProxyExclusions.isLoopback("[0:0:0:0:0:0:0:1]"))
        assertTrue(ProxyExclusions.isLoopback("127.42.0.1"))
        assertFalse(ProxyExclusions.isLoopback("127.0.0.1.evil"))
    }
    @Test fun invalidEntriesDoNotReachTheSelector() {
        for (entry in listOf("host/path", "http://host", "a b", "a\u0000b", ":::", "1::2::3", "[::1", "::1]", "999.1.2.3", "01.2.3.4/8", "*evil", "host.invalid/24")) {
            try { ProxyExclusions.parse(entry); fail("Accepted invalid entry") }
            catch (_: IllegalArgumentException) { }
        }
    }
}
