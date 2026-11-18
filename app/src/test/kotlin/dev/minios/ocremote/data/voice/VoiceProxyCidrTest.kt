package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.repository.LocalServerManager
import java.net.Proxy
import java.net.URI
import org.junit.Assert.*
import org.junit.Test

class VoiceProxyCidrTest {
    private val sample = "localhost,127.0.0.1,::1,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16"
    private fun selector(exclusions: String) = VoiceProxySelector(
        VoiceProxyConfiguration(true, "http://fixture-user:fixture-password@proxy.invalid:3128", exclusions).validated())

    @Test fun authenticatedHttpProxyAcceptsTheExactLocalServerNoProxyFormat() {
        assertEquals(LocalServerManager.DEFAULT_NO_PROXY_LIST, sample)
        val config = VoiceProxyConfiguration(true, "http://fixture-user:fixture-password@proxy.invalid:3128", sample).validated()
        assertEquals(sample, config.noProxy)
        assertNotNull(config.route().authorization)
        assertEquals("http://proxy.invalid:3128", config.displayEndpoint())
    }

    @Test fun ipv4NetworksRespectPrefixBoundariesAndNeverMakePublicDomainsDirect() {
        val proxy = selector(sample)
        for (host in listOf("10.0.0.0", "10.255.255.255", "172.16.0.0", "172.31.255.255", "192.168.0.1", "192.168.255.255"))
            assertEquals(host, Proxy.NO_PROXY, proxy.select(URI("https://$host/")).single())
        for (host in listOf("11.0.0.1", "172.15.255.255", "172.32.0.0", "192.169.0.1", "10.example.invalid", "api.openai.com"))
            assertEquals(host, Proxy.Type.HTTP, proxy.select(URI("https://$host/")).single().type())
    }

    @Test fun ipv6LiteralAndNetworkRulesDoNotNeedDnsOrCrossAddressFamilies() {
        val proxy = selector("[2001:db8::7],fd12:3456::/32,10.0.0.8/32")
        for (host in listOf("[2001:db8:0:0:0:0:0:7]", "[fd12:3456:ffff::1]", "10.0.0.8"))
            assertEquals(host, Proxy.NO_PROXY, proxy.select(URI("https://$host/")).single())
        for (host in listOf("[2001:db8::8]", "[fd12:3457::1]", "10.0.0.9", "provider.invalid"))
            assertEquals(host, Proxy.Type.HTTP, proxy.select(URI("https://$host/")).single().type())
    }

    @Test fun malformedNetworksCannotSilentlyBecomeDirectRoutes() {
        for (entry in listOf("10.0.0.0/33", "10.0.0.0/-1", "256.0.0.0/8", "host.invalid/8", "::/129", ":::/64", "10.0.0.0/8/1", "10.0/8")) {
            try { selector(entry); fail("Invalid network accepted") }
            catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun fullAndHostPrefixesIncludingNonOctetMaskWork() {
        val proxy = selector("192.0.2.129/25,2001:db8:1234:5678::/65")
        assertEquals(Proxy.NO_PROXY, proxy.select(URI("https://192.0.2.255/")).single())
        assertEquals(Proxy.Type.HTTP, proxy.select(URI("https://192.0.2.127/")).single().type())
        assertEquals(Proxy.NO_PROXY, proxy.select(URI("https://[2001:db8:1234:5678:7fff::1]/")).single())
        assertEquals(Proxy.Type.HTTP, proxy.select(URI("https://[2001:db8:1234:5678:8000::1]/")).single().type())
        val v4 = selector("0.0.0.0/0")
        assertEquals(Proxy.NO_PROXY, v4.select(URI("https://192.0.2.1/")).single())
        assertEquals(Proxy.Type.HTTP, v4.select(URI("https://provider.invalid/")).single().type())
        assertEquals(Proxy.Type.HTTP, v4.select(URI("https://[2001:db8::1]/")).single().type())
    }
    @Test fun realAuthenticatedProxyChallengeWorksWithCidrRulesWithoutLeakingIntoDirectRequests() {
        java.net.ServerSocket(0, 2, java.net.InetAddress.getByName("127.0.0.1")).use { proxy ->
            java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { direct ->
                proxy.soTimeout = 8000; direct.soTimeout = 8000
                val worker = java.util.concurrent.Executors.newFixedThreadPool(2)
                fun readHeaders(peer: java.net.Socket): List<String> {
                    peer.soTimeout = 8000
                    val reader = peer.getInputStream().bufferedReader()
                    return buildList { while (true) { val line = reader.readLine() ?: break; if (line.isEmpty()) break; add(line) } }
                }
                val proxied = worker.submit<List<List<String>>> {
                    (0..1).map { attempt -> proxy.accept().use { peer ->
                        val headers = readHeaders(peer)
                        val response = if (attempt == 0)
                            "HTTP/1.1 407 Proxy Authentication Required\r\nProxy-Authenticate: Basic realm=fixture\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                        else "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok"
                        peer.getOutputStream().write(response.toByteArray()); headers
                    } }
                }
                val bypassed = worker.submit<List<String>> {
                    direct.accept().use { peer ->
                        val headers = readHeaders(peer)
                        peer.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".toByteArray())
                        headers
                    }
                }
                val client = okhttp3.OkHttpClient.Builder().voiceProxy(VoiceProxyConfiguration(true,
                    "http://fixture-user:fixture-password@127.0.0.1:${proxy.localPort}", sample))
                    .retryOnConnectionFailure(false).callTimeout(8, java.util.concurrent.TimeUnit.SECONDS).build()
                try {
                    client.newCall(okhttp3.Request.Builder().url("http://unresolved.fixture.invalid/v1/models").build())
                        .execute().use { assertEquals("ok", it.body!!.string()) }
                    val requests = proxied.get(8, java.util.concurrent.TimeUnit.SECONDS)
                    assertFalse(requests[0].any { it.startsWith("Proxy-Authorization:", true) })
                    assertTrue(requests[1].any { it == "Proxy-Authorization: " + okhttp3.Credentials.basic("fixture-user", "fixture-password") })
                    client.newCall(okhttp3.Request.Builder().url("http://127.0.0.1:${direct.localPort}/").build())
                        .execute().use { assertEquals("ok", it.body!!.string()) }
                    assertFalse(bypassed.get(8, java.util.concurrent.TimeUnit.SECONDS).any { it.startsWith("Proxy-Authorization:", true) })
                } finally { client.connectionPool.evictAll(); client.dispatcher.executorService.shutdownNow(); worker.shutdownNow() }
            }
        }
    }

}
