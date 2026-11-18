package dev.minios.ocremote.data.api

import io.ktor.client.HttpClient
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class PairingApiTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test fun linkOriginWinsAndSecretsAreRedacted() {
        val target = pairingTarget("https://pair.example:444/auth/connect/secret_code", "https://other.example")
        assertEquals("https://pair.example:444", target.baseUrl)
        assertEquals("secret_code", target.code)
        assertFalse(target.toString().contains("secret_code"))
        assertFalse(PairingCredentials("https://pair.example", "secret_token").toString().contains("secret_token"))
        assertEquals("https://proxy.example/prefix", pairingTarget("code", "https://proxy.example/prefix/").baseUrl)
    }

    @Test fun rejectsAmbiguousOriginsAndMalformedCodes() {
        listOf("https://user:password@host/auth/connect/code", "https://host/auth/connect/code?next=evil",
            "https://host/auth/connect/code#fragment", "file:///auth/connect/code", "https://host/auth/connect/a%2Fb",
            "https://host/auth/connect/", "../code").forEach { input ->
            try { pairingTarget(input, "https://host"); fail(input) }
            catch (e: PairingException) { assertEquals(PairingFailure.INVALID_INPUT, e.reason) }
        }
    }

    @Test fun redemptionUsesJsonWithoutExistingCredentialsAnd401MeansExpired() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals("application/json", request.headers["Accept"])
            assertNull(request.headers["Authorization"])
            assertEquals("/auth/connect/code", request.url.encodedPath)
            FixtureResponse("""{"token":"secret_token"}""")
        }
        HttpClient(engine) { followRedirects = false }.use { client ->
            assertEquals("secret_token", redeemPairing(client, json, "code", "https://host").password)
        }
        HttpClient(FixtureEngine { FixtureResponse("secret-body", 401) }) { followRedirects = false }.use { client ->
            try { redeemPairing(client, json, "code", "https://host"); fail() }
            catch (e: PairingException) {
                assertEquals(PairingFailure.EXPIRED, e.reason)
                assertNull(e.cause)
                assertFalse(e.message.orEmpty().contains("secret"))
            }
        }
    }
}
