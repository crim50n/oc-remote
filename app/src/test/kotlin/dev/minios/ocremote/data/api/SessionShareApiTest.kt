package dev.minios.ocremote.data.api

import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.domain.model.SessionShareResult
import dev.minios.ocremote.domain.model.FeatureAvailability
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.plugins.HttpRedirect
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.http.content.OutgoingContent
import io.ktor.utils.io.core.readBytes
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.MissingFieldException
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.atomic.AtomicInteger

class SessionShareApiTest {
    @get:Rule val temporary = TemporaryFolder()
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }
    private val conn = ServerConnection("https://share-fixture.example", "Bearer fixture-token")
    private val url = "https://public-fixture.example/s/public-id"
    // V1 Session.Info wire schema, not a V2 data wrapper. Pinned 1.19.5 only succeeds on DELETE.
    private val session = """{"id":"source","slug":"fixture","projectID":"project","directory":"/session-dir","workspaceID":"workspace-a","title":"Fixture","version":"1.19.5","time":{"created":3,"updated":5}}"""
    private val shared = session.dropLast(1) + """, "share":{"url":"$url"}}"""

    private fun api(client: io.ktor.client.HttpClient): OpenCodeApi {
        val context = object : ContextWrapper(null) { override fun getCacheDir() = temporary.root }
        val store = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
                transform(data.value).also { data.value = it }
        }
        return OpenCodeApi(client, json, SettingsRepository(store, json, context), MessageImageCache(context))
    }

    @Test fun rawV1SessionResponsePreservesRealFieldsAndScopesBothMethods(): Unit = runBlocking {
        val engine = FixtureEngine { request ->
            when (request.url.encodedPath) {
                "/api/info" -> FixtureResponse("{}", 404)
                "/global/health" -> FixtureResponse("""{"healthy":true,"version":"1.19.5"}""")
                "/session/source/share" -> {
                    assertEquals(conn.authHeader, request.headers[HttpHeaders.Authorization])
                    assertEquals(directoryHeaderValue("/resolved-dir%20"), request.headers["x-opencode-directory"])
                    assertEquals("/resolved-dir%20", request.url.parameters["directory"])
                    assertEquals("workspace-a", request.url.parameters["workspace"])
                    // The declared endpoints have no payload, including DELETE.
                    assertTrue((request.body as OutgoingContent.ReadChannelContent).readFrom().readRemaining().readBytes().isEmpty())
                    FixtureResponse(if (request.method == HttpMethod.Post) shared else session)
                }
                else -> error("Unexpected follow-up request")
            }
        }
        fixtureClient(engine, json).use { client ->
            // Compatibility adapter only. App-facing publication/unpublication are retired.
            val published = sessionShareRequest(client, json, conn, "source", false, "/resolved-dir%20", "workspace-a") as SessionShareResult.Published
            assertEquals(url, published.url)
            assertEquals("source", published.session!!.id)
            assertEquals(3L, published.session!!.time.created)
            assertEquals(5L, published.session!!.time.updated)
            assertEquals("Fixture", published.session!!.title)
            val unpublished = sessionShareRequest(client, json, conn, "source", true, "/resolved-dir%20", "workspace-a") as SessionShareResult.Unpublished
            assertNull(unpublished.session.share)
            assertEquals(5L, unpublished.session.time.updated)
            assertEquals(listOf(HttpMethod.Post, HttpMethod.Delete), engine.requests.filter { it.url.encodedPath.endsWith("/share") }.map { it.method })
        }
    }

    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @Test fun diagnosticUrlOnlyCompatibilityDoesNotInventASessionOrFetchAfterPost(): Unit = runBlocking {
        // Demonstrates the old decoder's failure signature; the user's exact body is unavailable.
        try { json.decodeFromString<dev.minios.ocremote.domain.model.Session>("""{"url":"$url"}"""); fail() }
        catch (e: MissingFieldException) { assertTrue(e.missingFields.containsAll(listOf("id", "time"))) }
        val engine = FixtureEngine { request ->
            assertEquals(HttpMethod.Post, request.method)
            FixtureResponse("""{"url":"$url"}""")
        }
        fixtureClient(engine, json).use { client ->
            val result = sessionShareRequest(client, json, conn, "source", false) as SessionShareResult.Published
            assertEquals(url, result.url)
            assertNull(result.session)
            assertEquals(1, engine.requests.size)
        }
    }

    @Test fun pinnedV1195DiscontinuedPostIsAnHttpFailureNeverAJsonSessionDecodeOrRetry(): Unit = runBlocking {
        // The handler maps discontinued, storage and network failures to the same typed 500.
        for (body in listOf("{}", """{"_tag":"InternalServerError"}""", """{"message":"Session sharing has been discontinued"}""")) {
            val engine = FixtureEngine { FixtureResponse(body, 500) }
            fixtureClient(engine, json).use { client ->
                try { sessionShareRequest(client, json, conn, "source", false); fail() }
                catch (e: OpenCodeHttpException) {
                    assertEquals(500, e.statusCode)
                    assertEquals(FeatureAvailability.SERVICE_UNAVAILABLE, apiFailureAvailability(e))
                }
                assertEquals(1, engine.requests.size)
            }
        }
    }

    @Test fun publicationPolicyBlocksHistoricalV1CurrentV1V2AndUnknownBeforeAnyNetwork(): Unit = runBlocking {
        for (version in listOf("1.2.0", "1.19.3", "1.19.5", "2.2.5", null)) {
            ServerProtocolRegistry.clear()
            val engine = FixtureEngine { request ->
                when (request.url.encodedPath) {
                    "/api/info" -> if (version?.startsWith("2.") == true) FixtureResponse("""{"version":"$version"}""") else FixtureResponse("{}", 404)
                    "/global/health" -> FixtureResponse("""{"healthy":true,"version":"$version"}""")
                    else -> error("Retired publication must not reach a route")
                }
            }
            fixtureClient(engine, json).use { client ->
                val api = api(client)
                if (version != null) api.serverProtocol(conn)
                val before = engine.requests.size
                repeat(2) {
                    try { api.shareSession(conn, "source"); fail() } catch (_: IllegalStateException) { }
                    try { api.unshareSession(conn, "source"); fail() } catch (_: IllegalStateException) { }
                    for (command in listOf("share", "unshare", "/SHARE", " /Unshare now ")) {
                        assertFalse(api.executeCommand(conn, "source", command))
                    }
                }
                assertEquals("No probe or mutation for $version", before, engine.requests.size)
            }
        }
    }

    @Test fun malformedWrongIdentityMissingOrUnsafeUrlResponsesAreRejectedWithoutRetry(): Unit = runBlocking {
        val bad = listOf("{}", "true", "[]", "null", "{", """{"data":$shared}""",
            shared.replace("\"id\":\"source\"", "\"id\":\"other\""),
            shared.replace("workspace-a", "workspace-b"), session,
            shared.replace("\"updated\":5", "\"updated\":\"5\""),
            """{"url":"$url","id":"other"}""", """{"url":1}""", """{"url":null}""",
            """{"url":""}""", """{"url":"/private/session/source"}""",
            """{"url":"javascript:alert(1)"}""", """{"url":"https://user:secret@host/s/x"}""",
            """{"url":"https://public-fixture.example/a b"}""", """{"url":"$url","url":"$url"}""")
        for (body in bad) {
            val engine = FixtureEngine { FixtureResponse(body) }
            fixtureClient(engine, json).use { client ->
                val error = runCatching { sessionShareRequest(client, json, conn, "source", false, workspaceId = "workspace-a") }.exceptionOrNull()
                assertNotNull("Accepted malformed share response", error)
                assertEquals(1, engine.requests.size)
            }
        }
    }

    @Test fun unshareNormalizesOnlyAbsentNullOrExactlyEmptyUrlOnAValidSession(): Unit = runBlocking {
        for (body in listOf(session, session.dropLast(1) + """, "share":null}""",
            session.dropLast(1) + """, "share":{"url":""}}""")) {
            val engine = FixtureEngine { request ->
                assertEquals(HttpMethod.Delete, request.method)
                FixtureResponse(body)
            }
            fixtureClient(engine, json).use { client ->
                val result = sessionShareRequest(client, json, conn, "source", true) as SessionShareResult.Unpublished
                assertEquals(json.decodeFromString<dev.minios.ocremote.domain.model.Session>(session), result.session)
                assertEquals(1, engine.requests.size)
            }
        }
    }

    @Test fun malformedUnshareFormsNeverGetNormalizedOrTriggerConfirmation(): Unit = runBlocking {
        val badShare = listOf("{}", """{"url":null}""", """{"url":false}""", """{"url":1}""",
            """{"url":" "}""", """{"url":"/private/session/source"}""", """{"url":"javascript:alert(1)"}""", "false", "[]")
        val bodies = badShare.map { session.dropLast(1) + """, "share":$it}""" } +
            listOf(session.replace("source", "other"), "true", "{}", """{"url":"$url"}""",
                session.replace("\"updated\":5", "\"updated\":\"5\""), """{"data":$session}""")
        for (body in bodies) {
            val engine = FixtureEngine { FixtureResponse(body) }
            fixtureClient(engine, json).use { client ->
                assertNotNull(runCatching { sessionShareRequest(client, json, conn, "source", true) }.exceptionOrNull())
                assertEquals(1, engine.requests.size)
            }
        }
    }

    @Test fun emptyUrlOrEmptyShareCannotBecomePublished(): Unit = runBlocking {
        for (share in listOf("""{"url":""}""", "{}", "null")) {
            val engine = FixtureEngine { FixtureResponse(session.dropLast(1) + """, "share":$share}""") }
            fixtureClient(engine, json).use { client ->
                assertNotNull(runCatching { sessionShareRequest(client, json, conn, "source", false) }.exceptionOrNull())
                assertEquals(1, engine.requests.size)
            }
        }
    }

    @Test fun invalidModelErrorsDoNotExposeResponseContentOrCredentials(): Unit = runBlocking {
        val secret = "fixture-secret-never-log"
        val body = shared.replace("\"created\":3", "\"created\":3,\"compacting\":\"$secret\"")
        val engine = FixtureEngine { FixtureResponse(body) }
        fixtureClient(engine, json).use { client ->
            val error = runCatching { sessionShareRequest(client, json, conn, "source", true) }.exceptionOrNull()
            assertNotNull(error)
            assertFalse(error!!.stackTraceToString().contains(secret))
            assertFalse(error.stackTraceToString().contains(url))
            assertFalse(error.stackTraceToString().contains("fixture-token"))
            assertEquals(1, engine.requests.size)
        }
    }

    @Test fun staleDeleteSnapshotGetsExactlyOneScopedReadAndOnlyItsClearSnapshotIsReturned(): Unit = runBlocking {
        for (clear in listOf(session, session.dropLast(1) + """, "share":null}""",
            session.dropLast(1) + """, "share":{"url":""}}""")) {
            val closes = AtomicInteger()
            val engine = FixtureEngine { request ->
                if (request.url.encodedPath == "/alive") return@FixtureEngine FixtureResponse("alive")
                assertEquals(conn.authHeader, request.headers[HttpHeaders.Authorization])
                assertEquals(directoryHeaderValue("/resolved-dir%20"), request.headers["x-opencode-directory"])
                assertEquals("/resolved-dir%20", request.url.parameters["directory"])
                assertEquals("workspace-a", request.url.parameters["workspace"])
                if (request.method == HttpMethod.Delete) {
                    assertEquals("/session/source/share", request.url.encodedPath)
                    FixtureResponse(shared)
                } else {
                    assertEquals(HttpMethod.Get, request.method)
                    assertEquals("/session/source", request.url.encodedPath)
                    assertEquals("no-cache", request.headers[HttpHeaders.CacheControl])
                    FixtureResponse(clear.replace("\"updated\":5", "\"updated\":6").replace("Fixture", "Refreshed"))
                }
            }
            ownedClient(engine, closes).use { client ->
                val result = sessionShareRequest(client, json, conn, "source", true, "/resolved-dir%20", "workspace-a")
                    as SessionShareResult.Unpublished
                assertNull(result.session.share)
                assertEquals("Refreshed", result.session.title)
                assertEquals(6L, result.session.time.updated)
                assertEquals(listOf(HttpMethod.Delete, HttpMethod.Get), engine.requests.map { it.method })
                assertEquals(0, closes.get())
                assertEquals("alive", client.get("${conn.baseUrl}/alive").bodyAsText())
            }
            assertTrue(closes.get() > 0)
        }
    }

    @Test fun persistentNonemptyLinkIsNeverDiscardedEvenIfTheConfirmationLinkChanges(): Unit = runBlocking {
        for (confirmation in listOf(shared, shared.replace("public-id", "different-id"))) {
            val engine = FixtureEngine { request -> FixtureResponse(if (request.method == HttpMethod.Delete) shared else confirmation) }
            fixtureClient(engine, json).use { client ->
                val error = runCatching { sessionShareRequest(client, json, conn, "source", true) }.exceptionOrNull()
                assertTrue(error is SessionUnshareNotConfirmedException)
                assertFalse(error!!.message!!.contains(url))
                assertEquals(listOf(HttpMethod.Delete, HttpMethod.Get), engine.requests.map { it.method })
            }
        }
    }

    @Test fun confirmationRejectsForeignOlderMalformedAndErrorSnapshotsWithoutRepeatingDelete(): Unit = runBlocking {
        val bad = listOf(session.replace("source", "other"), session.replace("/session-dir", "/other"),
            session.replace("workspace-a", "workspace-b"), session.replace("projectID\":\"project", "projectID\":\"other"),
            session.replace("\"created\":3", "\"created\":4"), session.replace("\"updated\":5", "\"updated\":4"),
            "{}", "null", """{"data":$session}""", session.dropLast(1) + """, "share":{}}""",
            "[".repeat(40) + "0" + "]".repeat(40), """{"padding":"${"x".repeat(1024 * 1024)}"}""")
        for (response in bad.map { FixtureResponse(it) } + listOf(FixtureResponse(session, 500), FixtureResponse("{}", 401),
            FixtureResponse("{}", 404), FixtureResponse("{}", 308, headersOf(HttpHeaders.Location, "${conn.baseUrl}/elsewhere")))) {
            val engine = FixtureEngine { request -> if (request.method == HttpMethod.Delete) FixtureResponse(shared) else response }
            fixtureClient(engine, json).use { client ->
                assertNotNull(runCatching { sessionShareRequest(client, json, conn, "source", true) }.exceptionOrNull())
                assertEquals(listOf(HttpMethod.Delete, HttpMethod.Get), engine.requests.map { it.method })
            }
        }
        for (status in listOf(401, 404, 500)) {
            val engine = FixtureEngine { FixtureResponse(session, status) }
            fixtureClient(engine, json).use { client ->
                assertNotNull(runCatching { sessionShareRequest(client, json, conn, "source", true) }.exceptionOrNull())
                assertEquals(listOf(HttpMethod.Delete), engine.requests.map { it.method })
            }
        }
    }

    @Test fun contextChangeAfterDeleteOrDuringConfirmationCannotReportUnpublished(): Unit = runBlocking {
        for (changeAt in listOf(HttpMethod.Delete, HttpMethod.Get)) {
            var current = true
            val engine = FixtureEngine { request ->
                if (request.method == changeAt) current = false
                FixtureResponse(if (request.method == HttpMethod.Delete) shared else session)
            }
            fixtureClient(engine, json).use { client ->
                try { sessionShareRequest(client, json, conn, "source", true, current = { current }); fail() }
                catch (_: CancellationException) { }
                assertEquals(if (changeAt == HttpMethod.Delete) listOf(HttpMethod.Delete) else listOf(HttpMethod.Delete, HttpMethod.Get),
                    engine.requests.map { it.method })
            }
        }
    }

    @Test fun cancellationDuringConfirmationPropagatesAndLeavesFactoryOwnedEngineUsable(): Unit = runBlocking {
        val closes = AtomicInteger()
        val entered = CompletableDeferred<Unit>()
        val engine = FixtureEngine { request ->
            when (request.url.encodedPath) {
                "/session/source/share" -> FixtureResponse(shared)
                "/session/source" -> { entered.complete(Unit); awaitCancellation() }
                else -> FixtureResponse("alive")
            }
        }
        ownedClient(engine, closes).use { client ->
            val request = async { sessionShareRequest(client, json, conn, "source", true) }
            withTimeout(5000) { entered.await() }
            request.cancelAndJoin()
            assertTrue(request.isCancelled)
            assertEquals(0, closes.get())
            assertEquals("alive", client.get("${conn.baseUrl}/alive").bodyAsText())
            assertEquals(1, engine.requests.count { it.method == HttpMethod.Delete })
            assertEquals(1, engine.requests.count { it.url.encodedPath == "/session/source" })
        }
    }

    @Test fun confirmationHasABoundedDeadlineAndNeverRepeatsMutation(): Unit = runBlocking {
        val engine = FixtureEngine { request ->
            if (request.method == HttpMethod.Delete) FixtureResponse(shared) else awaitCancellation()
        }
        fixtureClient(engine, json).use { client ->
            withTimeout(20_000) {
                val error = runCatching { sessionShareRequest(client, json, conn, "source", true) }.exceptionOrNull()
                assertTrue(error is IllegalStateException)
                assertEquals("Unshare confirmation timed out; the session may remain shared", error!!.message)
            }
            assertEquals(listOf(HttpMethod.Delete, HttpMethod.Get), engine.requests.map { it.method })
        }
    }

    @Test fun oversizedAndDeepResponsesFailWithinBoundsAndLeaveSharedClientUsable(): Unit = runBlocking {
        for (body in listOf("""{"padding":"${"x".repeat(1024 * 1024)}"}""", "[".repeat(40) + "0" + "]".repeat(40))) {
            val engine = FixtureEngine { request -> if (request.method == HttpMethod.Post) FixtureResponse(body) else FixtureResponse("alive") }
            fixtureClient(engine, json).use { client ->
                assertNotNull(runCatching { sessionShareRequest(client, json, conn, "source", false) }.exceptionOrNull())
                assertEquals("alive", client.get("${conn.baseUrl}/alive").bodyAsText())
                assertEquals(1, engine.requests.count { it.method == HttpMethod.Post })
            }
        }
    }

    @Test fun retiredFacadeNeverProbesAndCompatibilityAdapterStillPropagatesScopeCancellation(): Unit = runBlocking {
        ServerProtocolRegistry.clear()
        var current = true
        val probe = FixtureEngine { current = false; FixtureResponse("""{"healthy":true,"version":"1.19.5"}""") }
        fixtureClient(probe, json).use { client ->
            try { api(client).shareSession(conn, "source", current = { current }); fail() }
            catch (_: IllegalStateException) { }
            assertTrue(probe.requests.isEmpty())
        }
        current = true
        val mutation = FixtureEngine { current = false; FixtureResponse(shared) }
        fixtureClient(mutation, json).use { client ->
            try { sessionShareRequest(client, json, conn, "source", false, current = { current }); fail() }
            catch (_: CancellationException) { }
            assertEquals(1, mutation.requests.size)
        }
        val cancelled = FixtureEngine { throw CancellationException("fixture cancellation") }
        fixtureClient(cancelled, json).use { client ->
            try { sessionShareRequest(client, json, conn, "source", false); fail() }
            catch (_: CancellationException) { }
        }
    }

    @Test fun redirectPolicyNeverReplaysShareOrUnshareAndPostIsOneShot(): Unit = runBlocking {
        for (status in listOf(307, 308)) for (unshare in listOf(false, true)) {
            val closes = AtomicInteger()
            val engine = FixtureEngine { FixtureResponse("{}", status, headersOf(HttpHeaders.Location, "${conn.baseUrl}/redirected")) }
            ownedClient(engine, closes).use { client ->
                try { sessionShareRequest(client, json, conn, "source", unshare); fail() }
                catch (e: OpenCodeHttpException) { assertEquals(status, e.statusCode) }
                assertEquals(1, engine.requests.size)
                assertEquals(0, closes.get())
            }
            assertTrue("The factory owner must close its engine", closes.get() > 0)
        }
        val convert = Class.forName("io.ktor.client.engine.okhttp.OkHttpEngineKt").getMethod(
            "convertToOkHttpBody", OutgoingContent::class.java, kotlin.coroutines.CoroutineContext::class.java)
        val adapted = convert.invoke(null, SessionShareRequestBody(), kotlin.coroutines.EmptyCoroutineContext) as okhttp3.RequestBody
        assertTrue(adapted.isOneShot())
    }

    /** Match NetworkModule's factory ownership and explicit redirect plugin, not HttpClient(existingEngine). */
    private fun ownedClient(engine: FixtureEngine, closes: AtomicInteger): HttpClient {
        val factory = object : HttpClientEngineFactory<HttpClientEngineConfig> {
            override fun create(block: HttpClientEngineConfig.() -> Unit): HttpClientEngine =
                object : HttpClientEngine by engine {
                    override fun close() { closes.incrementAndGet(); engine.close() }
                }
        }
        return HttpClient(factory) { install(HttpRedirect) { checkHttpMethod = false } }
    }

    @Test fun factoryOwnedSharedEngineIsNeverClosedOnShareSuccessHttpOrDecodeFailureOrCancellation(): Unit = runBlocking {
        // Ktor's factory owner can call close through both its client-job completion handler and
        // manageEngine cleanup. Compare with that owner's normal lifecycle, not an assumed single call.
        val baselineCloses = AtomicInteger()
        ownedClient(FixtureEngine { FixtureResponse("alive") }, baselineCloses).use { shared ->
            shared.get("${conn.baseUrl}/baseline").bodyAsText()
        }
        assertTrue(baselineCloses.get() > 0)
        for (unshare in listOf(false, true)) for (outcome in listOf("success", "http", "decode", "cancel")) {
            val closes = AtomicInteger()
            val engine = FixtureEngine { request ->
                if (request.url.encodedPath.endsWith("/share")) when (outcome) {
                    "success" -> FixtureResponse(if (unshare) session else """{"url":"$url"}""")
                    "http" -> FixtureResponse("{}", 500)
                    "decode" -> FixtureResponse("{}")
                    else -> throw CancellationException("fixture cancelled mutation")
                } else FixtureResponse("shared-client-alive")
            }
            ownedClient(engine, closes).use { shared ->
                assertEquals("shared-client-alive", shared.get("${conn.baseUrl}/before").bodyAsText())
                val error = try {
                    sessionShareRequest(shared, json, conn, "source", unshare)
                    null
                } catch (e: Exception) { e }
                if (outcome == "success") assertNull(error) else assertNotNull(error)
                if (outcome == "cancel") assertTrue(error is CancellationException)
                assertEquals("The mutation helper closed the factory-owned singleton engine", 0, closes.get())
                assertTrue(requireNotNull(shared.engine.coroutineContext[Job]).isActive)
                assertEquals("shared-client-alive", shared.get("${conn.baseUrl}/after").bodyAsText())
                assertEquals(1, engine.requests.count { it.url.encodedPath.endsWith("/share") })
            }
            assertEquals("Mutation cleanup must not add engine closes to the owner's normal lifecycle", baselineCloses.get(), closes.get())
        }
    }

    @Test fun cancellingAnInFlightMutationNeverClosesTheFactoryOwnedSharedEngine(): Unit = runBlocking {
        val closes = AtomicInteger()
        val entered = CompletableDeferred<Unit>()
        val engine = FixtureEngine { request ->
            if (request.url.encodedPath.endsWith("/share")) {
                entered.complete(Unit)
                awaitCancellation()
            } else FixtureResponse("shared-client-alive")
        }
        ownedClient(engine, closes).use { shared ->
            val request = async { sessionShareRequest(shared, json, conn, "source", false) }
            withTimeout(5000) { entered.await() }
            request.cancelAndJoin()
            assertTrue(request.isCancelled)
            assertEquals(0, closes.get())
            assertTrue(requireNotNull(shared.engine.coroutineContext[Job]).isActive)
            assertEquals("shared-client-alive", shared.get("${conn.baseUrl}/after-cancel").bodyAsText())
            assertEquals(1, engine.requests.count { it.method == HttpMethod.Post })
        }
        assertTrue(closes.get() > 0)
    }
}
