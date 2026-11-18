package dev.minios.ocremote.data.api

import io.ktor.http.HttpMethod
import io.ktor.http.encodeURLPathPart
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class ProviderAccountApiTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test fun credentialMutationsUseOnlyExactEscapedCredentialIdentity(): Unit = runBlocking {
        val credential = "cred/account %1"
        val root = "/api/credential/${credential.encodeURLPathPart()}"
        val engine = FixtureEngine { request ->
            assertNull(request.headers["x-opencode-directory"])
            when (request.method) {
                HttpMethod.Patch -> {
                    assertEquals(root, request.url.encodedPath)
                    assertEquals(setOf("label"), request.jsonBody(json).keys)
                    assertEquals("New label", request.jsonBody(json)["label"]!!.jsonPrimitive.content)
                }
                HttpMethod.Post -> assertEquals("$root/activate", request.url.encodedPath)
                HttpMethod.Delete -> assertEquals(root, request.url.encodedPath)
                else -> error("No discovery/provider-wide request is required to mutate an exact credential")
            }
            FixtureResponse("", 204)
        }
        fixtureClient(engine, json).use { client ->
            val api = OpenCodeV2Api(client, json)
            val conn = ServerConnection("https://accounts.example", null)
            api.renameCredential(conn, credential, "New label")
            api.activateCredential(conn, credential)
            api.removeCredential(conn, credential)
            assertEquals(3, engine.requests.size)
        }
    }

    @Test fun providerCatalogRetainsExplicitIntegrationInsteadOfGuessingFromAlias() {
        val providers = json.parseToJsonElement("""[
            {"id":"alias","name":"Alias","integrationID":"actual-login"},
            {"id":"old-shape","name":"Older shape"},
            {"id":"unmapped","name":"Unmapped","integrationID":""},
            {"id":"explicit-null","name":"No integration","integrationID":null}
        ]""").jsonArray
        val catalog = V2Protocol.providers(json, providers, json.parseToJsonElement("[]").jsonArray)
        assertEquals("actual-login", catalog.all[0].integrationId)
        assertEquals("old-shape", catalog.all[1].integrationId)
        assertEquals("", catalog.all[2].integrationId)
        assertNull(catalog.all[3].integrationId)
    }
}
