package dev.minios.ocremote.ui.screens.server

import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import dev.minios.ocremote.data.api.*
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.domain.model.FeatureAvailability
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpMethod
import io.ktor.http.encodeURLPathPart
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class IntegrationSourcesControllerTest {
    @get:Rule val temporary = TemporaryFolder()
    private val json = Json { ignoreUnknownKeys = true }
    private val conn = ServerConnection("https://source-controller.example", null)
    private val actualId = "https://authoritative.example/path"
    private val encodedId get() = actualId.encodeURLPathPart()
    private val entry get() = """{"id":"$actualId","name":"Actual integration","methods":[{"id":"login","type":"command","label":"Server sign in"}]}"""

    private suspend fun fixture(handler: suspend (HttpRequestData) -> FixtureResponse,
        block: suspend CoroutineScope.(OpenCodeApi, FixtureEngine) -> Unit,
    ) = coroutineScope {
        ServerProtocolRegistry.clear()
        val context = object : ContextWrapper(null) { override fun getCacheDir(): File = temporary.root }
        val store = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
                transform(data.value).also { data.value = it }
        }
        val engine = FixtureEngine { request ->
            if (request.url.encodedPath == "/api/info") FixtureResponse("""{"version":"2.2.5"}""") else handler(request)
        }
        try {
            fixtureClient(engine, json).use { client ->
                block(OpenCodeApi(client, json, SettingsRepository(store, json, context), MessageImageCache(context)), engine)
            }
        } finally { ServerProtocolRegistry.clear() }
    }

    private suspend fun IntegrationSourcesController.idle() = withTimeout(5000) { state.first { !it.busy } }
    private suspend fun McpOAuthController.ready() = withTimeout(5000) { state.first { !it.busy && it.methods.isNotEmpty() } }

    @Test fun signInSkipsEnvironmentAndRetriesStatusWithoutRerunningCommand() = runBlocking {
        var starts = 0
        var checks = 0
        fixture({ request ->
            when (request.url.encodedPath) {
                "/api/integration/$encodedId" -> FixtureResponse(
                    """{"data":{"id":"$actualId","methods":[{"type":"key"},{"type":"env"},{"id":"login","type":"command"}]}}"""
                )
                "/api/integration/$encodedId/connect/command" -> {
                    starts++
                    FixtureResponse("""{"data":{"attemptID":"a"}}""")
                }
                "/api/integration/$encodedId/connect/command/a" -> {
                    assertEquals(HttpMethod.Get, request.method)
                    when (++checks) {
                        1 -> FixtureResponse(status = 503)
                        2 -> FixtureResponse(status = 403)
                        else -> FixtureResponse("""{"data":{"status":"complete"}}""")
                    }
                }
                else -> error("Unexpected request: ${request.url.encodedPath}")
            }
        }) { api, _ ->
            val auth = McpOAuthController(this, api, conn, { true }, {})
            auth.openIntegration("Source", actualId, "/repo")
            val ready = auth.ready()
            assertEquals(listOf("command", "key"), ready.methods.map { it.type })
            assertEquals(0, starts)
            auth.setActive(true)
            auth.select(ready.methods.first())
            withTimeout(7000) { auth.state.first { it.error } }
            assertEquals(2, checks)
            auth.retryCommandStatus()
            withTimeout(7000) { auth.state.first { it.status == "complete" } }
            assertEquals(1, starts)
            assertEquals(3, checks)
            auth.close()
        }
    }

    @Test fun failedPostRetainsInputAndRetryRefreshesMethodsWithActualId() = runBlocking {
        var posts = 0
        var reads = 0
        fixture({ request ->
            assertEquals("/repo", request.headers["x-opencode-directory"])
            when (request.url.encodedPath) {
                "/api/integration" -> { reads++; FixtureResponse("""{"data":${if (posts >= 2) "[$entry]" else "[]"}}""") }
                "/api/experimental/integration/wellknown" -> {
                    assertEquals(HttpMethod.Post, request.method)
                    assertEquals(buildJsonObject { put("url", "https://entered.example/") }, request.jsonBody(json))
                    posts++
                    if (posts == 1) FixtureResponse("""{"kind":"well_known_discovery","message":"SECRET_FIXTURE"}""", 400)
                    else FixtureResponse("", 204)
                }
                "/api/integration/$encodedId" -> FixtureResponse("""{"data":${entry.replace("login", "fresh-method")}}""")
                else -> error("Unexpected route ${request.url.encodedPath}")
            }
        }) { api, engine ->
            val controller = IntegrationSourcesController(this, api, conn, { true }, canOpen = { true })
            controller.setDirectory("/repo")
            controller.setUrl(" https://entered.example/ ")
            controller.open(); controller.idle()
            controller.add()
            val failed = controller.idle()
            assertTrue(failed.error)
            assertFalse(failed.added)
            assertEquals(" https://entered.example/ ", failed.url)
            assertFalse(failed.toString().contains("SECRET_FIXTURE"))
            controller.add()
            val success = controller.idle()
            assertTrue(success.added)
            assertFalse(success.error)
            assertEquals(2, reads) // No refresh after rejected POST.
            assertEquals(actualId, success.integrations.single().id)
            controller.connect(success.integrations.single())
            val methods = controller.auth.ready()
            assertEquals(IntegrationAuthTarget.INTEGRATION, methods.target)
            assertNull(methods.providerId)
            assertEquals(actualId, methods.integrationId)
            assertEquals("fresh-method", methods.methods.single().id)
            assertTrue(engine.requests.none { it.url.encodedPath.startsWith("/api/provider") || it.url.encodedPath.startsWith("/api/mcp") })
            controller.close()
        }
    }

    @Test fun acknowledgedPostThenFailedRefreshKeepsAcknowledgementAndDoesNotRepostOnRefresh() = runBlocking {
        var posted = false
        var failRead = false
        fixture({ request -> when (request.url.encodedPath) {
            "/api/integration" -> if (failRead) FixtureResponse("{}", 503) else FixtureResponse("""{"data":[]}""")
            "/api/experimental/integration/wellknown" -> { assertFalse(posted); posted = true; failRead = true; FixtureResponse("", 204) }
            else -> error("Unexpected request")
        } }) { api, _ ->
            val controller = IntegrationSourcesController(this, api, conn, { true }, canOpen = { true })
            controller.open(); controller.idle()
            controller.setUrl("https://source.example")
            controller.add()
            val failed = controller.idle()
            assertTrue(failed.added)
            assertTrue(failed.error)
            assertEquals(FeatureAvailability.SERVICE_UNAVAILABLE, failed.availability)
            assertEquals("https://source.example", failed.url)
            failRead = false
            controller.refresh()
            assertFalse(controller.idle().error)
            controller.close()
        }
    }

    @Test fun genericAuthStartsAllNativeMethodsWithoutAnyProviderOrMcpDependency() = runBlocking {
        for (type in listOf("key", "external", "oauth", "command")) {
            fixture({ request ->
                assertEquals("/repo", request.headers["x-opencode-directory"])
                when (request.url.encodedPath) {
                    "/api/integration/$encodedId" -> FixtureResponse("""{"data":{"id":"$actualId","name":"Discovered","methods":[{"id":"actual-method","type":"$type","label":"Native login"}]}}""")
                    "/api/integration/$encodedId/connect/$type" -> {
                        assertEquals(HttpMethod.Post, request.method)
                        val body = request.jsonBody(json)
                        if (type == "key") { assertEquals("fixture-key", body["key"]!!.jsonPrimitive.content); assertNull(body["methodID"]) }
                        else assertEquals("actual-method", body["methodID"]!!.jsonPrimitive.content)
                        when (type) {
                            "oauth" -> FixtureResponse("""{"data":{"attemptID":"a","mode":"code","url":"https://login.example"}}""")
                            "command" -> FixtureResponse("""{"data":{"attemptID":"a"}}""")
                            else -> FixtureResponse("", 204)
                        }
                    }
                    "/api/integration/$encodedId/connect/$type/a" -> {
                        assertEquals(HttpMethod.Delete, request.method)
                        FixtureResponse("", 204)
                    }
                    else -> error("Generic auth must not access ${request.url.encodedPath}")
                }
            }) { api, _ ->
                var completed = 0
                val auth = McpOAuthController(this, api, conn, { true }, { completed++ })
                auth.openIntegration("Source", actualId, "/repo")
                val ready = auth.ready()
                auth.select(ready.methods.single())
                if (type == "key") auth.begin(null, key = "fixture-key")
                val started = withTimeout(5000) { auth.state.first { !it.busy && (it.challenge != null || it.status == "complete") } }
                assertFalse(started.error)
                if (type in listOf("key", "external")) {
                    assertEquals("complete", started.status)
                    assertFalse(started.visible)
                    assertNull(started.challenge)
                    withTimeout(5000) { while (completed == 0) yield() }
                    assertEquals(1, completed)
                } else {
                    assertEquals("pending", started.status)
                    assertTrue(started.visible)
                    assertEquals(0, completed)
                }
                auth.close()
            }
        }
    }

    @Test fun acknowledgedCodePollsPendingAcrossResumeWithoutAnotherPost() = runBlocking {
        val firstRead = CompletableDeferred<Unit>()
        val done = CompletableDeferred<Unit>()
        var online = true
        var approved = false
        val path = "/api/integration/$encodedId/connect/oauth"
        fixture({ request ->
            when (request.url.encodedPath) {
                "/api/integration/$encodedId" -> FixtureResponse("""{"data":${entry.replace("command", "oauth")}}""")
                path -> FixtureResponse("""{"data":{"attemptID":"a","mode":"code","url":"https://login.example"}}""")
                "$path/a/complete" -> {
                    assertEquals("fixture-code", request.jsonBody(json)["code"]?.jsonPrimitive?.content)
                    FixtureResponse("", 204)
                }
                "$path/a" -> {
                    assertEquals(HttpMethod.Get, request.method)
                    firstRead.complete(Unit)
                    FixtureResponse("""{"data":{"status":"${if (approved) "complete" else "pending"}"}}""")
                }
                else -> error("Unexpected ${request.method} ${request.url.encodedPath}")
            }
        }) { api, engine ->
            val auth = McpOAuthController(this, api, conn, { online }, { done.complete(Unit) })
            auth.openIntegration("Source", actualId, "/repo")
            auth.setActive(true)
            auth.select(auth.ready().methods.single())
            withTimeout(5000) { auth.state.first { !it.busy && it.challenge != null } }
            assertFalse(engine.requests.any { it.url.encodedPath == "$path/a" })
            auth.complete("fixture-code")
            auth.complete("fixture-code")
            withTimeout(5000) { firstRead.await() }
            assertTrue(auth.state.value.awaitingStatus)
            auth.setActive(false)
            online = false
            auth.connectionChanged(false)
            auth.setActive(true) // Lifecycle is resumed before the foreground stream reconnects.
            approved = true
            assertTrue(auth.state.value.visible)
            assertEquals("pending", auth.state.value.status)
            online = true
            auth.complete("fixture-code") // Even after the POST's busy state clears, it must not be sent again.
            auth.connectionChanged(true)
            withTimeout(5000) { done.await() }
            assertFalse(auth.state.value.visible)
            assertFalse(auth.state.value.awaitingStatus)
            assertNull(auth.state.value.challenge)
            auth.close()
            assertEquals(1, engine.requests.count { it.url.encodedPath == "$path/a/complete" })
            assertTrue(engine.requests.none { it.method == HttpMethod.Delete })
        }
    }

    @Test fun autoPasteSendsFullRedirectAndRetryOnlyChecksStatus() = runBlocking {
        val done = CompletableDeferred<Unit>()
        val path = "/api/integration/$encodedId/connect/oauth"
        val redirect = "http://localhost:1455/auth/callback?code=fixture-code&state=s&extra=keep"
        var submitted = false
        var checksAfterSubmit = 0
        fixture({ request ->
            when (request.url.encodedPath) {
                "/api/integration/$encodedId" -> FixtureResponse("""{"data":${entry.replace("command", "oauth")}}""")
                path -> FixtureResponse("""{"data":{"attemptID":"a","mode":"auto","paste":true,"url":"https://login.example?state=s"}}""")
                "$path/a/complete" -> {
                    assertEquals(redirect, request.jsonBody(json)["code"]?.jsonPrimitive?.content)
                    submitted = true
                    FixtureResponse("", 204)
                }
                "$path/a" -> {
                    assertEquals(HttpMethod.Get, request.method)
                    when {
                        !submitted -> FixtureResponse("""{"data":{"status":"pending"}}""")
                        ++checksAfterSubmit == 1 -> FixtureResponse("", 403)
                        else -> FixtureResponse("""{"data":{"status":"complete"}}""")
                    }
                }
                else -> error("Unexpected ${request.method} ${request.url.encodedPath}")
            }
        }) { api, engine ->
            val auth = McpOAuthController(this, api, conn, { true }, { done.complete(Unit) })
            auth.openIntegration("Source", actualId, null)
            auth.setActive(true)
            auth.select(auth.ready().methods.single())
            val state = withTimeout(5000) { auth.state.first { !it.busy && it.challenge != null } }
            assertTrue(state.challenge!!.paste)
            auth.complete(redirect.replace("state=s", "state=stale"))
            assertTrue(auth.state.value.error)
            assertFalse(submitted)
            auth.complete(redirect)
            withTimeout(5000) { auth.state.first { it.awaitingStatus && it.error } }
            auth.retryStatus()
            withTimeout(5000) { done.await() }
            assertEquals(1, engine.requests.count { it.url.encodedPath == "$path/a/complete" })
            assertEquals(2, checksAfterSubmit)
            assertFalse(auth.state.value.visible)
        }
    }

    @Test fun invalidKeyOrIncompleteFormNeverMutatesAndSuccessClearsForm() = runBlocking {
        for (hasForm in listOf(false, true)) {
            val form = if (hasForm) ""","form":[{"key":"region","type":"string","required":true}]""" else ""
            val path = "/api/integration/$encodedId"
            val done = CompletableDeferred<Unit>()
            fixture({ request ->
                when (request.url.encodedPath) {
                    path -> FixtureResponse("""{"data":{"id":"$actualId","methods":[{"type":"key"$form}]}}""")
                    "$path/connect/key" -> {
                        val body = request.jsonBody(json)
                        assertEquals("fixture-key", body["key"]?.jsonPrimitive?.content)
                        assertNull(body["methodID"])
                        assertEquals(if (hasForm) buildJsonObject { put("region", "eu") } else null, body["answer"])
                        FixtureResponse("", 204)
                    }
                    else -> error("Unexpected ${request.method} ${request.url.encodedPath}")
                }
            }) { api, engine ->
                val auth = McpOAuthController(this, api, conn, { true }, { done.complete(Unit) })
                auth.openIntegration("Source", actualId, null)
                val ready = auth.ready()
                assertEquals("key", ready.selected?.type)
                auth.begin(null, key = " \t ")
                assertTrue(auth.state.value.error)
                if (hasForm) {
                    auth.begin(null, key = "fixture-key")
                    auth.begin(buildJsonObject {}, key = "fixture-key")
                    assertTrue(auth.state.value.error)
                }
                assertTrue(engine.requests.none { it.method == HttpMethod.Post })
                auth.begin(if (hasForm) buildJsonObject { put("region", "eu") } else null, key = "  fixture-key  ")
                withTimeout(5000) { done.await() }
                assertFalse(auth.state.value.visible)
                assertNull(auth.state.value.selected)
                assertTrue(auth.state.value.methods.isEmpty())
                assertEquals(1, engine.requests.count { it.method == HttpMethod.Post })
            }
        }
    }

    @Test fun offlineAndLegacyDoNotMutateAndKeepDraft() = runBlocking {
        var online = false
        fixture({ error("Offline must not request") }) { api, engine ->
            val controller = IntegrationSourcesController(this, api, conn, { online }, canOpen = { true })
            controller.setUrl("https://source.example")
            controller.open(); controller.add()
            assertFalse(controller.state.value.busy)
            assertTrue(engine.requests.isEmpty())
            controller.close(); controller.open()
            assertEquals("https://source.example", controller.state.value.url)
            controller.close()
        }
        ServerProtocolRegistry.clear()
        val context = object : ContextWrapper(null) { override fun getCacheDir(): File = temporary.root }
        val store = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences) = transform(data.value)
        }
        val engine = FixtureEngine { request ->
            when (request.url.encodedPath) {
                "/api/info" -> FixtureResponse("{}", 404)
                "/global/health" -> FixtureResponse("""{"healthy":true,"version":"1.19.5"}""")
                else -> error("Unexpected V1 feature request")
            }
        }
        try {
            fixtureClient(engine, json).use { client ->
                val api = OpenCodeApi(client, json, SettingsRepository(store, json, context), MessageImageCache(context))
                val controller = IntegrationSourcesController(this, api, conn, { true }, canOpen = { true })
                controller.setUrl("https://source.example")
                controller.open()
                assertEquals(FeatureAvailability.UNSUPPORTED, controller.idle().availability)
                controller.add()
                assertEquals(FeatureAvailability.UNSUPPORTED, controller.idle().availability)
                assertTrue(engine.requests.none { it.method == HttpMethod.Post })
                controller.close()
            }
        } finally { ServerProtocolRegistry.clear() }
    }

    @Test fun configurationRevisionRejectsInFlightCatalogAndAuthStart() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var revision = 0L
        fixture({ request ->
            assertEquals("/api/integration", request.url.encodedPath)
            entered.complete(Unit)
            release.await()
            FixtureResponse("""{"data":[$entry]}""")
        }) { api, _ ->
            val controller = IntegrationSourcesController(this, api, conn, { true }, { revision }, canOpen = { true })
            controller.open()
            withTimeout(5000) { entered.await() }
            revision++
            release.complete(Unit)
            assertTrue(controller.idle().integrations.isEmpty())
            controller.close()
        }
        fixture({ request ->
            assertEquals("/api/integration/$encodedId", request.url.encodedPath)
            FixtureResponse("""{"data":$entry}""")
        }) { api, engine ->
            val auth = McpOAuthController(this, api, conn, { true }, {}, { revision })
            auth.openIntegration("Source", actualId, "/repo")
            val ready = auth.ready()
            revision++
            auth.select(ready.methods.single())
            assertTrue(engine.requests.none { it.method == HttpMethod.Post })
            auth.close()
        }
    }

    @Test fun genericOAuthCompletionAndCommandStatusInvalidateCatalogWithoutMcpConnect() = runBlocking {
        for (type in listOf("oauth", "command")) {
            fixture({ request ->
                assertEquals("/repo", request.headers["x-opencode-directory"])
                when (request.url.encodedPath) {
                    "/api/integration/$encodedId" -> FixtureResponse("""{"data":{"id":"$actualId","methods":[{"id":"native","label":"Native","type":"$type"}]}}""")
                    "/api/integration/$encodedId/connect/$type" -> FixtureResponse("""{"data":{"attemptID":"a","url":"https://login.example","mode":"code"}}""")
                    "/api/integration/$encodedId/connect/oauth/a/complete" -> {
                        assertEquals("fixture-code", request.jsonBody(json)["code"]!!.jsonPrimitive.content)
                        FixtureResponse("", 204)
                    }
                    "/api/integration/$encodedId/connect/$type/a" -> FixtureResponse("""{"data":{"status":"complete"}}""")
                    else -> error("Generic completion must not access ${request.url.encodedPath}")
                }
            }) { api, engine ->
                val done = CompletableDeferred<Unit>()
                val invalidated = async(start = CoroutineStart.UNDISPATCHED) { api.catalogChanges.first { it == conn } }
                val auth = McpOAuthController(this, api, conn, { true }, { done.complete(Unit) })
                auth.openIntegration("Source", actualId, "/repo")
                auth.select(auth.ready().methods.single())
                withTimeout(5000) { auth.state.first { !it.busy && it.challenge != null } }
                if (type == "oauth") auth.complete("fixture-code") else auth.setActive(true)
                withTimeout(5000) { done.await(); invalidated.await() }
                assertEquals("complete", auth.state.value.status)
                assertTrue(engine.requests.none { it.url.encodedPath.startsWith("/api/provider") || it.url.encodedPath.startsWith("/api/mcp") })
                auth.close()
            }
        }
    }

    @Test fun invalidationDuringCatalogReadReloadsBeforePublishingMethods() = runBlocking {
        var reads = 0
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        fixture({ request ->
            assertEquals("/api/integration", request.url.encodedPath)
            when (++reads) {
                1 -> FixtureResponse("""{"data":[]}""")
                2 -> { entered.complete(Unit); release.await(); FixtureResponse("""{"data":[$entry]}""") }
                3 -> FixtureResponse("""{"data":[${entry.replace("login", "new-method") }]}""")
                else -> error("Unexpected catalog reload")
            }
        }) { api, _ ->
            val controller = IntegrationSourcesController(this, api, conn, { true }, canOpen = { true })
            controller.open(); controller.idle()
            controller.refresh()
            withTimeout(5000) { entered.await() }
            controller.catalogChanged()
            release.complete(Unit)
            val refreshed = controller.idle()
            assertEquals(3, reads)
            assertEquals("new-method", refreshed.integrations.single().methods.single().id)
            controller.close()
        }
    }

    @Test fun cancellingSourcePostRetainsInputAndDoesNotPublishLateResult() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val exited = CompletableDeferred<Unit>()
        fixture({ request -> when (request.url.encodedPath) {
            "/api/integration" -> FixtureResponse("""{"data":[]}""")
            "/api/experimental/integration/wellknown" -> {
                entered.complete(Unit)
                try { release.await(); FixtureResponse("", 204) } finally { exited.complete(Unit) }
            }
            else -> error("Unexpected request")
        } }) { api, engine ->
            val controller = IntegrationSourcesController(this, api, conn, { true }, canOpen = { true })
            controller.open(); controller.idle()
            controller.setUrl("https://source.example")
            controller.add()
            withTimeout(5000) { entered.await() }
            controller.cancel()
            release.complete(Unit)
            withTimeout(5000) { exited.await() }
            assertEquals("https://source.example", controller.state.value.url)
            assertFalse(controller.state.value.busy)
            assertFalse(controller.state.value.added)
            assertEquals(1, engine.requests.count { it.url.encodedPath == "/api/integration" })
            controller.close()
        }
    }
}
