package dev.minios.ocremote.data.voice

import java.net.*
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import okhttp3.*
import org.junit.Assert.*
import org.junit.Test

class VoiceProxyTest {
    @Test fun httpAndSocksRoutesKeepCredentialsOutOfStatusAndLogging() {
        val config = VoiceProxyConfiguration(true, "http://alice:secret@proxy.example:3128", ".internal, localhost").validated()
        assertEquals("http://proxy.example:3128", config.displayEndpoint())
        assertFalse(config.toString().contains("secret"))
        assertFalse(config.route().toString().contains("alice"))
        assertEquals(Proxy.Type.HTTP, config.route().proxy.type())
        assertEquals(Proxy.Type.SOCKS, VoiceProxyConfiguration(true, "socks5://proxy.example:1080").route().proxy.type())
    }
    @Test fun unsafeAmbiguousAndUnsupportedUrlsCannotBecomeDirectFallbacks() {
        for (url in listOf("https://proxy.example", "ftp://proxy.example", "http://proxy.example/path",
            "http://proxy.example?apiKey=x", "http://proxy.example#fragment", "http://:secret@proxy.example",
            "socks5://alice:secret@proxy.example", "http://proxy.example\n")) {
            try { VoiceProxyConfiguration(true, url).validated(); fail("Accepted unsafe proxy") }
            catch (_: IllegalArgumentException) { }
        }
    }
    @Test fun loopbackAlwaysBypassesProxyAndDomainExclusionsDoNotMatchLookalikes() {
        val selector = VoiceProxySelector(VoiceProxyConfiguration(true, "http://proxy.example:3128", ".internal,exact.example"))
        for (host in listOf("127.0.0.1", "127.19.2.3", "localhost", "[::1]", "x.internal", "internal", "exact.example"))
            assertEquals(host, listOf(Proxy.NO_PROXY), selector.select(URI("https://$host/")))
        for (host in listOf("localhost.evil", "internal.evil", "evilinternal", "child.exact.example", "api.openai.com")) {
            val selected = selector.select(URI("https://$host/"))
            assertEquals(1, selected.size)
            assertEquals(Proxy.Type.HTTP, selected.single().type())
        }
    }
    @Test fun actualHttpTrafficUsesSelectedProxyAndProxyFailureCannotSelectDirect() {
        ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { listener ->
            listener.soTimeout = 5000
            val executor = Executors.newSingleThreadExecutor()
            val observed = executor.submit<String> {
                listener.accept().use { peer ->
                    peer.soTimeout = 5000
                    val reader = peer.getInputStream().bufferedReader()
                    val first = reader.readLine()
                    while (!reader.readLine().isNullOrEmpty()) { }
                    peer.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".toByteArray())
                    first
                }
            }
            val config = VoiceProxyConfiguration(true, "http://127.0.0.1:${listener.localPort}")
            val client = OkHttpClient.Builder().voiceProxy(config).retryOnConnectionFailure(false)
                .callTimeout(5, TimeUnit.SECONDS).build()
            try {
                client.newCall(Request.Builder().url("http://provider.fixture.invalid/v1/models").build()).execute().use {
                    assertEquals("ok", it.body!!.string())
                }
                assertEquals("GET http://provider.fixture.invalid/v1/models HTTP/1.1", observed.get(5, TimeUnit.SECONDS))
                val selector = client.proxySelector
                selector.connectFailed(URI("https://provider.fixture.invalid"), config.route().proxy.address(), IOException())
                assertEquals(1, selector.select(URI("https://provider.fixture.invalid")).size)
                assertEquals(Proxy.Type.HTTP, selector.select(URI("https://provider.fixture.invalid")).single().type())
            } finally { client.connectionPool.evictAll(); client.dispatcher.executorService.shutdown(); executor.shutdownNow() }
        }
    }
    @Test fun proxyAuthenticationIsBoundToTheConfiguredProxyAndNeverRetriesCredentials() {
        val config = VoiceProxyConfiguration(true, "http://alice:secret@proxy.example:3128")
        val client = OkHttpClient.Builder().voiceProxy(config).build()
        try {
            val request = Request.Builder().url("https://api.openai.com/v1/models").build()
            val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(407).message("Proxy auth").build()
            val address = Address("api.openai.com", 443, Dns.SYSTEM, javax.net.SocketFactory.getDefault(),
                null, null, null, okhttp3.Authenticator.NONE, null, listOf(Protocol.HTTP_1_1), listOf(ConnectionSpec.CLEARTEXT),
                client.proxySelector)
            val actual = Route(address, config.route().proxy, InetSocketAddress("127.0.0.1", 3128))
            val authenticated = client.proxyAuthenticator.authenticate(actual, response)!!
            assertEquals(Credentials.basic("alice", "secret"), authenticated.header("Proxy-Authorization"))
            assertNull(authenticated.header("Authorization"))
            assertNull(client.proxyAuthenticator.authenticate(actual, response.newBuilder().request(authenticated).build()))
            val other = Route(address, Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("other.example", 3128)),
                InetSocketAddress("127.0.0.1", 3128))
            assertNull(client.proxyAuthenticator.authenticate(other, response))
            assertNull(client.proxyAuthenticator.authenticate(null, response))
        } finally { client.connectionPool.evictAll(); client.dispatcher.executorService.shutdown() }
    }
}
