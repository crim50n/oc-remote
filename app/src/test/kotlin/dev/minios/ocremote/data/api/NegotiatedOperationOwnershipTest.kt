package dev.minios.ocremote.data.api

import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import dev.minios.ocremote.data.repository.SettingsRepository
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpRedirect
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.encodeURLPathPart
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Exercises the facade used by the session and settings UIs through a recording transport. */
class NegotiatedOperationOwnershipTest {
    @get:Rule val temporary = TemporaryFolder()
    private val json = Json { ignoreUnknownKeys = true }
    private val conn = ServerConnection("https://negotiated-operations.example", "Bearer fixture-token")

    @Before fun resetProtocol() = ServerProtocolRegistry.clear()

    private fun api(client: HttpClient): OpenCodeApi {
        val context = object : ContextWrapper(null) { override fun getCacheDir() = temporary.root }
        val store = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
                transform(data.value).also { data.value = it }
        }
        return OpenCodeApi(client, json, SettingsRepository(store, json, context), MessageImageCache(context))
    }

    @Test fun legacySessionMutationsKeepTheirScopesAndStatusContracts() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals(conn.authHeader, request.headers[HttpHeaders.Authorization])
            when (request.url.encodedPath) {
                "/api/info" -> FixtureResponse(status = 404)
                "/global/health" -> FixtureResponse("""{"healthy":true,"version":"1.19.5"}""")
                "/session" -> {
                    assertEquals(HttpMethod.Post, request.method)
                    assertEquals("/project", request.headers["x-opencode-directory"])
                    assertEquals("/project", request.url.parameters["directory"])
                    assertEquals("workspace-1", request.url.parameters["workspace"])
                    assertEquals(json.parseToJsonElement("""{"title":"New chat","parentID":"ses_parent"}"""),
                        request.jsonBody(json))
                    FixtureResponse("""{"id":"ses_new","directory":"/project","workspaceID":"workspace-1","time":{"created":1,"updated":1}}""")
                }
                "/session/ses_new/prompt_async" -> {
                    assertEquals(HttpMethod.Post, request.method)
                    assertEquals("/project", request.headers["x-opencode-directory"])
                    assertTrue(request.url.parameters.isEmpty())
                    val body = request.jsonBody(json)
                    assertEquals("msg_exact", body.getValue("messageID").jsonPrimitive.content)
                    assertEquals("hello", body.getValue("parts").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content)
                    assertEquals(json.parseToJsonElement("""{"providerID":"provider","modelID":"model"}"""), body["model"])
                    assertEquals("agent-a", body.getValue("agent").jsonPrimitive.content)
                    assertEquals("low", body.getValue("variant").jsonPrimitive.content)
                    FixtureResponse(status = 503)
                }
                "/session/ses_new/abort" -> {
                    assertEquals(HttpMethod.Post, request.method)
                    assertEquals("/project", request.headers["x-opencode-directory"])
                    FixtureResponse(status = 409)
                }
                else -> error("Unexpected route ${request.url.encodedPath}")
            }
        }
        fixtureClient(engine, json).use { client ->
            val api = api(client)
            assertFalse(api.executeCommand(conn, "ses_parent", "/SHARE"))
            assertTrue(engine.requests.isEmpty())

            val session = api.createSession(conn, "New chat", "ses_parent", "/project", "workspace-1")
            assertEquals("workspace-1", session.workspaceId)
            try {
                api.promptAsync(conn, session.id, "msg_exact", listOf(PromptPart("text", text = "hello")),
                    ModelSelection("provider", "model"), "agent-a", "low", "/project")
                fail("Unacknowledged prompt admission must throw")
            } catch (error: RuntimeException) {
                assertTrue(error.message.orEmpty().startsWith("prompt_async failed: 503"))
            }
            assertFalse(api.abortSession(conn, session.id, "/project"))
            assertEquals(listOf("/api/info", "/global/health", "/session", "/session/ses_new/prompt_async", "/session/ses_new/abort"),
                engine.requests.map { it.url.encodedPath })
        }
    }

    @Test fun modernSessionMutationsRejectLegacyScopeAndNeverFallBack() = runBlocking {
        val id = "ses_exact"
        val path = "/api/session/$id"
        val engine = FixtureEngine { request ->
            assertEquals(conn.authHeader, request.headers[HttpHeaders.Authorization])
            assertNull(request.headers["x-opencode-directory"])
            assertTrue(request.url.parameters.isEmpty())
            when (request.url.encodedPath to request.method) {
                "/api/info" to HttpMethod.Get -> FixtureResponse("""{"version":"2.2.5"}""")
                path to HttpMethod.Patch -> {
                    assertEquals(json.parseToJsonElement("""{"title":"Renamed"}"""), request.jsonBody(json))
                    FixtureResponse("", 204)
                }
                path to HttpMethod.Get ->
                    FixtureResponse("""{"data":{"id":"$id","title":"Renamed","location":{"directory":"/project"},"time":{"created":1,"updated":2}}}""")
                path to HttpMethod.Delete -> FixtureResponse("""{"kind":"ConflictError"}""", 409)
                else -> error("Unexpected route ${request.method} ${request.url.encodedPath}")
            }
        }
        fixtureClient(engine, json).use { client ->
            val api = api(client)
            try {
                api.createSession(conn, directory = "/project", workspaceId = "legacy-workspace")
                fail("V2 must reject a legacy workspace before creating a session")
            } catch (_: IllegalArgumentException) { }
            try {
                api.moveSession(conn, id, "/other", moveChanges = true)
                fail("V2 does not permit moving local changes")
            } catch (_: IllegalArgumentException) { }
            assertEquals(listOf("/api/info"), engine.requests.map { it.url.encodedPath })

            assertEquals("Renamed", api.updateSession(conn, id, "Renamed").title)
            try {
                api.deleteSession(conn, id)
                fail("V2 deletion must surface the conflict rather than return success")
            } catch (error: OpenCodeHttpException) {
                assertEquals(409, error.statusCode)
            }
            assertEquals(listOf(HttpMethod.Get, HttpMethod.Patch, HttpMethod.Get, HttpMethod.Delete),
                engine.requests.map { it.method })
        }
    }

    @Test fun legacyDeleteUsesExactLocationAndRequiresPositiveAcknowledgment() = runBlocking {
        val id = "ses_child/suffix"
        val directory = "/project/項目 %"
        val outcome = java.util.concurrent.atomic.AtomicReference(FixtureResponse("false"))
        val engine = FixtureEngine { request ->
            when (request.url.encodedPath to request.method) {
                "/api/info" to HttpMethod.Get -> FixtureResponse(status = 404)
                "/global/health" to HttpMethod.Get -> FixtureResponse("""{"healthy":true,"version":"1.19.5"}""")
                "/session/${id.encodeURLPathPart()}" to HttpMethod.Delete -> {
                    assertEquals(conn.authHeader, request.headers[HttpHeaders.Authorization])
                    assertEquals(directoryHeaderValue(directory), request.headers["x-opencode-directory"])
                    assertEquals(directory, request.url.parameters["directory"])
                    assertEquals("workspace-child", request.url.parameters["workspace"])
                    outcome.get()
                }
                else -> error("Unexpected route ${request.method} ${request.url.encodedPath}")
            }
        }
        fixtureClient(engine, json).use { client ->
            val api = api(client)
            assertFalse(api.deleteSession(conn, id, directory, "workspace-child", current = { false }))
            assertEquals(listOf(HttpMethod.Get, HttpMethod.Get), engine.requests.map { it.method })
            assertFalse(api.deleteSession(conn, id, directory, "workspace-child"))
            outcome.set(FixtureResponse(status = 409))
            assertFalse(api.deleteSession(conn, id, directory, "workspace-child"))
            outcome.set(FixtureResponse("true"))
            assertTrue(api.deleteSession(conn, id, directory, "workspace-child"))
        }
    }

    @Test fun modernDeleteUsesSessionIdOnlyAndNeverFallsBackToLegacy() = runBlocking {
        val id = "ses_child/suffix"
        val status = java.util.concurrent.atomic.AtomicInteger(200)
        val engine = FixtureEngine { request ->
            when (request.url.encodedPath to request.method) {
                "/api/info" to HttpMethod.Get -> FixtureResponse("""{"version":"2.2.5"}""")
                "/api/session/${id.encodeURLPathPart()}" to HttpMethod.Delete -> {
                    assertEquals(conn.authHeader, request.headers[HttpHeaders.Authorization])
                    assertNull(request.headers["x-opencode-directory"])
                    assertTrue(request.url.parameters.isEmpty())
                    FixtureResponse(status = status.get())
                }
                else -> error("Unexpected route ${request.method} ${request.url.encodedPath}")
            }
        }
        fixtureClient(engine, json).use { client ->
            val api = api(client)
            assertFalse(api.deleteSession(conn, id, "/child-project", "ignored-v1-scope"))
            status.set(204)
            assertTrue(api.deleteSession(conn, id, "/child-project", "ignored-v1-scope"))
            assertEquals(listOf(HttpMethod.Get, HttpMethod.Delete, HttpMethod.Delete), engine.requests.map { it.method })
        }
    }

    @Test fun aProxyRedirectCannotDeleteAnotherResourceWithEitherProtocol() = runBlocking {
        for (modern in listOf(false, true)) {
            ServerProtocolRegistry.clear()
            val path = if (modern) "/api/session/child" else "/session/child"
            val engine = FixtureEngine { request ->
                when (request.url.encodedPath) {
                    "/api/info" -> if (modern) FixtureResponse("""{"version":"2.2.5"}""") else FixtureResponse(status = 404)
                    "/global/health" -> FixtureResponse("""{"healthy":true,"version":"1.19.5"}""")
                    path -> FixtureResponse(status = 307, headers = headersOf(HttpHeaders.Location, "https://other.example/session/parent"))
                    else -> error("A destructive redirect must not be followed")
                }
            }
            fixtureClient(engine, json).use { parent ->
                parent.config { install(HttpRedirect) { checkHttpMethod = false } }.use { client ->
                    val api = api(client)
                    if (modern) {
                        try {
                            api.deleteSession(conn, "child")
                            fail("An unexpected V2 redirect must surface as a failure")
                        } catch (error: OpenCodeHttpException) {
                            assertEquals(307, error.statusCode)
                        }
                    } else {
                        assertFalse(api.deleteSession(conn, "child"))
                    }
                    assertEquals(listOf(path), engine.requests.filter { it.method == HttpMethod.Delete }.map { it.url.encodedPath })
                }
            }
        }
    }

    @Test fun legacyGlobalConfigurationRetainsPatchAndDisposeAcknowledgments() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals(conn.authHeader, request.headers[HttpHeaders.Authorization])
            when (request.url.encodedPath to request.method) {
                "/api/info" to HttpMethod.Get -> FixtureResponse(status = 404)
                "/global/health" to HttpMethod.Get -> FixtureResponse("""{"healthy":true,"version":"1.19.5"}""")
                "/global/config" to HttpMethod.Patch -> {
                    assertEquals(json.parseToJsonElement("""{"disabled_providers":["example"]}"""), request.jsonBody(json))
                    FixtureResponse("""{"disabled_providers":["example"]}""")
                }
                "/global/dispose" to HttpMethod.Post -> FixtureResponse(status = 503)
                else -> error("Unexpected route ${request.method} ${request.url.encodedPath}")
            }
        }
        fixtureClient(engine, json).use { client ->
            val api = api(client)
            val changed = api.updateGlobalConfig(conn, ServerConfigPatch(disabledProviders = listOf("example")))
            assertEquals(listOf("example"), changed.disabledProviders)
            assertFalse(api.disposeGlobal(conn))
            assertEquals(listOf("/api/info", "/global/health", "/global/config", "/global/dispose"),
                engine.requests.map { it.url.encodedPath })
        }
    }

    @Test fun modernGlobalConfigurationDoesNotSendLegacyPatchButCanReload() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals(conn.authHeader, request.headers[HttpHeaders.Authorization])
            when (request.url.encodedPath to request.method) {
                "/api/info" to HttpMethod.Get -> FixtureResponse("""{"version":"2.2.5"}""")
                "/api/location/reload" to HttpMethod.Post -> FixtureResponse("", 204)
                else -> error("Unexpected route ${request.method} ${request.url.encodedPath}")
            }
        }
        fixtureClient(engine, json).use { client ->
            val api = api(client)
            try {
                api.updateGlobalConfig(conn, ServerConfigPatch(disabledProviders = listOf("example")))
                fail("Legacy configuration edit must not be sent to a V2 server")
            } catch (_: IllegalStateException) { }
            assertEquals(listOf("/api/info"), engine.requests.map { it.url.encodedPath })
            assertTrue(api.disposeGlobal(conn))
            assertEquals(listOf("/api/info", "/api/location/reload"), engine.requests.map { it.url.encodedPath })
        }
    }

    @Test fun credentialMutationNotifiesSharedCatalogOnlyAfterAcknowledgment() = runBlocking {
        val credential = "cred/team 1"
        val path = "/api/credential/${credential.encodeURLPathPart()}"
        val engine = FixtureEngine { request ->
            assertEquals(conn.authHeader, request.headers[HttpHeaders.Authorization])
            assertNull(request.headers["x-opencode-directory"])
            when (request.url.encodedPath to request.method) {
                "/api/info" to HttpMethod.Get -> FixtureResponse("""{"version":"2.2.5"}""")
                path to HttpMethod.Patch -> {
                    assertEquals(json.parseToJsonElement("""{"label":"Renamed"}"""), request.jsonBody(json))
                    FixtureResponse("""{"kind":"ConflictError"}""", 409)
                }
                "$path/activate" to HttpMethod.Post -> FixtureResponse("", 204)
                else -> error("Unexpected route ${request.method} ${request.url.encodedPath}")
            }
        }
        fixtureClient(engine, json).use { client ->
            val api = api(client)
            val changes = Channel<ServerConnection>(Channel.UNLIMITED)
            val collector = launch(start = CoroutineStart.UNDISPATCHED) {
                api.catalogChanges.collect { changes.send(it) }
            }
            try {
                try {
                    api.renameCredential(conn, credential, "Renamed")
                    fail("Failed credential mutation must surface the conflict")
                } catch (error: OpenCodeHttpException) {
                    assertEquals(409, error.statusCode)
                }
                yield()
                assertTrue(changes.tryReceive().isFailure)

                api.activateCredential(conn, credential)
                assertEquals(conn, withTimeout(5_000) { changes.receive() })
                yield()
                assertTrue(changes.tryReceive().isFailure)
                assertEquals(listOf("/api/info", path, "$path/activate"), engine.requests.map { it.url.encodedPath })
            } finally {
                collector.cancel()
            }
        }
    }
}
