package dev.minios.ocremote.ui.screens.server

import dev.minios.ocremote.data.api.FixtureEngine
import dev.minios.ocremote.data.api.FixtureResponse
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocolRegistry
import dev.minios.ocremote.data.api.WebSearchApi
import dev.minios.ocremote.data.api.fixtureClient
import dev.minios.ocremote.data.api.jsonBody
import dev.minios.ocremote.data.api.nativeFormExternalUrl
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpMethod
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class WebSearchControllerTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val conn = ServerConnection("https://search-controller.example", "Bearer fixture-auth")
    private val providers = """{"data":[{"id":"p","name":"Provider"}]}"""
    private fun response(text: String) = FixtureResponse("""{"data":{"providerID":"p","results":[{"url":"https://public.example","title":"$text","content":"$text","time":{}}]}}""")

    private suspend fun fixture(
        handler: suspend (HttpRequestData) -> FixtureResponse,
        block: suspend CoroutineScope.(WebSearchApi, FixtureEngine) -> Unit,
    ) = coroutineScope {
        ServerProtocolRegistry.clear()
        val engine = FixtureEngine { request ->
            if (request.url.encodedPath == "/api/info") FixtureResponse("""{"version":"2.2.5"}""") else handler(request)
        }
        try {
            fixtureClient(engine, json).use { block(WebSearchApi(it, json), engine) }
        } finally { ServerProtocolRegistry.clear() }
    }

    private suspend fun WebSearchController.idle() = withTimeout(5000) { state.first { !it.busy } }

    @Test fun errorKeepsInputSelectionAndNoPayloadThenExplicitRetrySucceeds() = runBlocking {
        var posts = 0
        fixture({ request ->
            assertEquals("/repo", request.headers["x-opencode-directory"])
            if (request.method == HttpMethod.Get) FixtureResponse(providers)
            else {
                assertEquals("p", request.jsonBody(json)["providerID"]!!.jsonPrimitive.content)
                if (++posts == 1) FixtureResponse("""{"message":"SECRET_FIXTURE"}""", 400) else response("OK")
            }
        }) { api, _ ->
            val controller = WebSearchController(this, api, conn, { true }, canOpen = { true })
            controller.setDirectory("/repo")
            controller.setQuery("my query")
            controller.open(); controller.idle()
            controller.selectProvider("p")
            controller.search()
            val failed = controller.idle()
            assertTrue(failed.error)
            assertEquals("my query", failed.query)
            assertEquals("p", failed.selectedProviderId)
            assertFalse(failed.toString().contains("SECRET_FIXTURE"))
            controller.setQuery("edited query")
            assertTrue(controller.state.value.error) // Editing does not erase the failure explanation.
            controller.search()
            val success = controller.idle()
            assertFalse(success.error)
            assertEquals("edited query", success.resultQuery)
            assertEquals("OK", success.response!!.results.single().title)
            controller.close(); controller.open(); controller.idle()
            assertEquals("edited query", controller.state.value.query)
            assertEquals("p", controller.state.value.selectedProviderId)
            assertEquals(2, posts) // Reopening did not replay the query.
            controller.close()
        }
    }

    @Test fun editCancelsSearchAndOldCompletionCannotReplaceDraftOrClearNextProgress() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val refreshEntered = CompletableDeferred<Unit>()
        val refreshRelease = CompletableDeferred<Unit>()
        var reads = 0
        fixture({ request ->
            if (request.method == HttpMethod.Get) {
                if (++reads > 1) { refreshEntered.complete(Unit); refreshRelease.await() }
                FixtureResponse(providers)
            }
            else {
                entered.complete(Unit)
                withContext(NonCancellable) { release.await() }
                response("OLD")
            }
        }) { api, _ ->
            val owner = Job(coroutineContext[Job])
            val controller = WebSearchController(CoroutineScope(coroutineContext + owner), api, conn, { true }, canOpen = { true })
            try {
                controller.setQuery("original")
                controller.open(); controller.idle(); controller.search()
                withTimeout(5000) { entered.await() }
                val oldJob = owner.children.single()
                controller.setQuery("edited while searching")
                assertFalse(controller.state.value.busy)
                controller.refresh()
                withTimeout(5000) { refreshEntered.await() }
                release.complete(Unit)
                withTimeout(5000) { oldJob.join() }
                assertTrue(controller.state.value.busy)
                assertNull(controller.state.value.response)
                assertEquals("edited while searching", controller.state.value.query)
                refreshRelease.complete(Unit)
                assertTrue(controller.idle().providersLoaded)
            } finally { release.complete(Unit); refreshRelease.complete(Unit); controller.close(); owner.cancel() }
        }
    }

    @Test fun directoryChangeCancelsCapturedScopeAndRequiresFreshProvidersBeforeSearch() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        fixture({ request ->
            when (request.headers["x-opencode-directory"]) {
                "/old" -> {
                    entered.complete(Unit)
                    withContext(NonCancellable) { release.await() }
                    FixtureResponse(providers)
                }
                "/new" -> if (request.method == HttpMethod.Get) FixtureResponse(providers) else response("NEW")
                else -> error("Wrong scope")
            }
        }) { api, engine ->
            val controller = WebSearchController(this, api, conn, { true }, canOpen = { true })
            try {
                controller.setDirectory("/old"); controller.setQuery("kept"); controller.open()
                withTimeout(5000) { entered.await() }
                controller.setDirectory("/new")
                controller.search()
                assertTrue(engine.requests.none { it.method == HttpMethod.Post })
                release.complete(Unit)
                controller.refresh(); controller.idle()
                controller.search()
                assertEquals("NEW", controller.idle().response!!.results.single().content)
                assertEquals("kept", controller.state.value.query)
            } finally { release.complete(Unit); controller.close() }
        }
    }

    @Test fun configurationAbaRejectsInflightSearchAndOldCatalogCannotAuthorizeNewPost() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var revision = 1L
        fixture({ request ->
            if (request.method == HttpMethod.Get) FixtureResponse(providers)
            else { entered.complete(Unit); release.await(); response("STALE") }
        }) { api, engine ->
            val controller = WebSearchController(this, api, conn, { true }, { revision }, canOpen = { true })
            try {
                controller.setQuery("query"); controller.open(); controller.idle(); controller.search()
                withTimeout(5000) { entered.await() }
                revision += 2 // A -> B -> A while a connected flow could be conflated to true.
                release.complete(Unit)
                assertNull(controller.idle().response)
                controller.search() // Refreshes the catalog; must not submit another search.
                controller.idle()
                assertEquals(1, engine.requests.count { it.method == HttpMethod.Post })
                assertEquals(2, engine.requests.count { it.url.encodedPath == "/api/websearch/provider" })
            } finally { release.complete(Unit); controller.close() }
        }
    }

    @Test fun cancellationOfflineAndReconnectKeepDraftAndNeverReplayPost() = runBlocking {
        var online = false
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        fixture({ request ->
            if (request.method == HttpMethod.Get) FixtureResponse(providers)
            else { entered.complete(Unit); withContext(NonCancellable) { release.await() }; response("STALE") }
        }) { api, engine ->
            val controller = WebSearchController(this, api, conn, { online }, canOpen = { true })
            try {
                controller.setQuery("kept offline")
                controller.open(); controller.refresh(); controller.search()
                assertTrue(engine.requests.isEmpty())
                online = true
                controller.connectionChanged(true); controller.idle(); controller.search()
                withTimeout(5000) { entered.await() }
                controller.cancel()
                online = false
                controller.connectionChanged(false)
                release.complete(Unit)
                assertFalse(controller.state.value.busy)
                online = true
                controller.connectionChanged(true); controller.idle()
                assertNull(controller.state.value.response)
                assertEquals("kept offline", controller.state.value.query)
                assertEquals(1, engine.requests.count { it.method == HttpMethod.Post })
            } finally { release.complete(Unit); controller.close() }
        }
    }

    @Test fun catalogInvalidationSupersedesReadAndRemovedProviderRequiresExplicitChoice() = runBlocking {
        var reads = 0
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        fixture({ request ->
            if (request.method == HttpMethod.Post) response("DEFAULT") else when (++reads) {
                1 -> FixtureResponse(providers)
                2 -> { entered.complete(Unit); withContext(NonCancellable) { release.await() }; FixtureResponse(providers) }
                else -> FixtureResponse("""{"data":[]}""")
            }
        }) { api, engine ->
            val controller = WebSearchController(this, api, conn, { true }, canOpen = { true })
            try {
                controller.setQuery("q"); controller.open(); controller.idle(); controller.selectProvider("p")
                controller.refresh()
                withTimeout(5000) { entered.await() }
                controller.catalogChanged()
                val refreshed = controller.idle()
                assertTrue(refreshed.providers.isEmpty())
                assertTrue(refreshed.providerMissing)
                assertEquals("p", refreshed.selectedProviderId)
                controller.search()
                assertTrue(engine.requests.none { it.method == HttpMethod.Post })
                release.complete(Unit)
                controller.selectProvider(null)
                controller.search()
                assertEquals("DEFAULT", controller.idle().response!!.results.single().content)
                controller.close()
                controller.catalogChanged()
                assertFalse(controller.state.value.providersLoaded)
            } finally { release.complete(Unit); controller.close() }
        }
    }

    @Test fun onlyHttpAndHttpsWithoutUserInfoAreExternalAndPagesPreserveUnicode() {
        assertEquals("https://public.example/a?q=1", nativeFormExternalUrl("https://public.example/a?q=1"))
        assertEquals("http://public.example", nativeFormExternalUrl("http://public.example"))
        for (url in listOf("javascript:alert(1)", "file:///data/private", "intent://public.example", "/api/private",
            "https://user:secret@public.example", "data:text/html,x")) assertNull(nativeFormExternalUrl(url))
        val content = "a".repeat(WebSearchController.CONTENT_PAGE_CHARS - 1) + "\uD83D\uDE00" + "z".repeat(5000)
        val pages = (0..(content.length - 1) / WebSearchController.CONTENT_PAGE_CHARS).map { webSearchContentPage(content, it) }
        assertEquals(content, pages.joinToString(""))
        assertTrue(pages.all { it.length <= WebSearchController.CONTENT_PAGE_CHARS + 1 })
        assertTrue(pages.none { it.firstOrNull()?.isLowSurrogate() == true || it.lastOrNull()?.isHighSurrogate() == true })
    }
}
