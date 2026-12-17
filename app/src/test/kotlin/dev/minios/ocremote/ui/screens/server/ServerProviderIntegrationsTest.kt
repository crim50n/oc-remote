package dev.minios.ocremote.ui.screens.server

import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import dev.minios.ocremote.data.api.FixtureEngine
import dev.minios.ocremote.data.api.FixtureResponse
import dev.minios.ocremote.data.api.MessageImageCache
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ModelSelection
import dev.minios.ocremote.data.api.PromptPart
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocol
import dev.minios.ocremote.data.api.ServerProtocolRegistry
import dev.minios.ocremote.data.api.fixtureClient
import dev.minios.ocremote.data.api.jsonBody
import dev.minios.ocremote.data.repository.DiagnosticLogRepository
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.domain.model.ServerConfig
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpMethod
import io.ktor.http.encodeURLPathPart
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class ServerProviderIntegrationsTest {
    @get:Rule val temporary = TemporaryFolder()
    private val json = Json { ignoreUnknownKeys = true }
    private val actualId = "https://login.example/native"
    private val integration get() = """{"id":"$actualId","name":"Display name differs from ID","metadata":{"source":"provider"},"connections":[],"methods":[{"type":"key","label":"Native key"}]}"""
    // Released V2 lists only active provider IDs. Two aliases share one integration.
    private val active = """{"data":[{"id":"alias-a","name":"Alias A","integrationID":"shared-login","activation":"enabled"},{"id":"alias-b","name":"Alias B","integrationID":"shared-login","activation":"enabled"}]}"""
    private val model = """{"data":[{"id":"m","name":"Active model","providerID":"alias-a","enabled":true}]}"""

    private inner class Fixture(
        val api: OpenCodeApi,
        val settings: SettingsRepository,
        val diagnostics: DiagnosticLogRepository,
        val connection: ServerConnectionStateRepository,
        val engine: FixtureEngine,
        val store: ViewModelStore,
    ) {
        val jobs = mutableListOf<Job>()
        suspend fun vm(id: String = "server", host: String = "a.example"): ServerSettingsViewModel =
            withContext(Dispatchers.Main) {
                ServerSettingsViewModel(ServerConfig(id, "https://$host"),
                    api, settings, diagnostics, connection).also {
                    store.put(id, it)
                    jobs += it.viewModelScope.coroutineContext[Job]!!
                }
            }
    }

    private suspend fun fixture(
        handler: suspend (HttpRequestData) -> FixtureResponse,
        block: suspend Fixture.() -> Unit,
    ) {
        val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        Dispatchers.setMain(main)
        ServerProtocolRegistry.clear()
        val context = object : ContextWrapper(null) { override fun getCacheDir(): File = temporary.root }
        val dataStore = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
                transform(data.value).also { data.value = it }
        }
        val settings = SettingsRepository(dataStore, json, context)
        val engine = FixtureEngine(handler)
        val client = fixtureClient(engine, json)
        val f = Fixture(OpenCodeApi(client, json, settings, MessageImageCache(context)), settings,
            DiagnosticLogRepository(dataStore, json, context), ServerConnectionStateRepository(), engine, ViewModelStore())
        try { f.block() }
        finally {
            withContext(Dispatchers.Main) { f.store.clear() }
            withTimeout(5000) { f.jobs.forEach { it.join() } }
            client.close()
            ServerProtocolRegistry.clear()
            Dispatchers.resetMain()
            main.close()
        }
    }

    private fun v2Response(request: HttpRequestData): FixtureResponse = when (request.url.encodedPath) {
        "/api/info" -> FixtureResponse("""{"version":"2.2.5"}""")
        "/api/provider" -> FixtureResponse(active)
        "/api/model" -> FixtureResponse(model)
        "/api/model/default" -> FixtureResponse("""{"data":{"id":"m","providerID":"alias-a"}}""")
        "/api/config" -> FixtureResponse("[]")
        "/api/credential" -> FixtureResponse("""{"data":[]}""")
        "/api/agent" -> FixtureResponse("""{"data":[]}""")
        else -> error("Unexpected request ${request.method} ${request.url}")
    }

    private suspend fun ServerSettingsViewModel.loaded() = withTimeout(5000) {
        uiState.first { it.hasLoadedProviders && !it.isLoading }
    }

    @Test fun activeOnlyProvidersAndSeparateIntegrationsConnectWithActualNativeId() = runBlocking {
        val authenticated = AtomicBoolean(false)
        fixture({ request -> when (request.url.encodedPath) {
            "/api/provider" -> if (!authenticated.get()) FixtureResponse(active) else FixtureResponse(
                active.replace("]}", """,{"id":"new-provider","name":"New provider","integrationID":"$actualId","activation":"enabled"}]}"""))
            "/api/integration" -> FixtureResponse("""{"data":[
                ${if (!authenticated.get()) integration else integration.replace("\"connections\":[]", "\"connections\":[{\"type\":\"credential\"}]")},
                {"id":"shared-login","name":"Shared","connections":[{"type":"credential"}],"methods":[{"type":"key"}]},
                {"id":"mcp-hidden","name":"MCP","metadata":{"source":"mcp"},"connections":[],"methods":[{"type":"oauth","id":"login"}]},
                {"id":"env-only","name":"Env only","connections":[],"methods":[{"type":"env"}]},
                {"id":"no-methods","name":"No methods","connections":[],"methods":[]},
                {"id":"connected-env","name":"Env","connections":[{"type":"env"}],"methods":[{"type":"key"}]}
            ]}""")
            "/api/integration/${actualId.encodeURLPathPart()}" -> FixtureResponse("""{"data":$integration}""")
            "/api/integration/${actualId.encodeURLPathPart()}/connect/key" -> {
                assertEquals(HttpMethod.Post, request.method)
                assertEquals("fixture-key", request.jsonBody(json)["key"]!!.jsonPrimitive.content)
                assertNull(request.headers["x-opencode-directory"])
                authenticated.set(true)
                FixtureResponse("", 204)
            }
            else -> v2Response(request)
        } }) {
            val vm = vm()
            withContext(Dispatchers.Main) { connection.updateConnectedServerIds(setOf("server")) }
            val state = vm.loaded()
            assertTrue(state.usesIntegrationCatalog)
            assertEquals(listOf("alias-a", "alias-b"), state.providers.map { it.providerId })
            assertTrue(state.providers.all { it.connected })
            assertEquals(listOf(actualId), state.connectionIntegrations.map { it.id })
            assertEquals("Display name differs from ID", state.connectionIntegrations.single().name)
            assertEquals(listOf("alias-a"), state.groups.map { it.providerId })
            assertEquals(listOf("alias-a/m"), state.modelOptions.map { it.key })
            assertEquals(setOf("alias-a", "alias-b"), api.getProviders(ServerConnection("https://a.example", null)).providers.map { it.id }.toSet())

            withContext(Dispatchers.Main) { vm.openIntegrationConnection(actualId) }
            val methods = withTimeout(5000) { vm.integrationAuth.state.first { !it.busy && it.methods.isNotEmpty() } }
            assertEquals(IntegrationAuthTarget.INTEGRATION, methods.target)
            assertEquals(actualId, methods.integrationId)
            assertNull(methods.providerId)
            withContext(Dispatchers.Main) {
                vm.integrationAuth.select(methods.methods.single())
                vm.integrationAuth.begin(null, key = "fixture-key")
            }
            withTimeout(5000) { vm.integrationAuth.state.first { !it.busy && it.status == "complete" } }
            val refreshed = withTimeout(5000) { vm.uiState.first { !it.isLoading && it.providers.any { p -> p.providerId == "new-provider" } } }
            assertTrue(authenticated.get())
            assertTrue(refreshed.connectionIntegrations.isEmpty())
            assertTrue(engine.requests.none { it.url.encodedPath.startsWith("/api/provider/") })
            assertEquals(1, engine.requests.count { it.method == HttpMethod.Post })
        }
    }

    @Test fun deviceSignInSurvivesStreamHandoffAndRefreshesTheSavedAccount() = runBlocking {
        val firstStatus = CompletableDeferred<Unit>()
        val approved = AtomicBoolean(false)
        val credentialAvailable = AtomicBoolean(false)
        val method = """{"id":"device","type":"oauth","label":"Device login"}"""
        val providerIntegration = """{"id":"shared-login","name":"Shared","connections":[],"methods":[$method]}"""
        val path = "/api/integration/shared-login/connect/oauth"
        fixture({ request ->
            when (request.url.encodedPath) {
                "/api/integration" -> FixtureResponse("""{"data":[$providerIntegration]}""")
                "/api/integration/shared-login" -> FixtureResponse("""{"data":$providerIntegration}""")
                path -> {
                    assertEquals(HttpMethod.Post, request.method)
                    FixtureResponse("""{"data":{"attemptID":"device-attempt","url":"https://login.example/device","mode":"auto","instructions":"Enter code: TEST-CODE"}}""")
                }
                "$path/device-attempt" -> {
                    assertEquals(HttpMethod.Get, request.method)
                    firstStatus.complete(Unit)
                    if (approved.get()) {
                        credentialAvailable.set(true)
                        FixtureResponse("""{"data":{"status":"complete"}}""")
                    } else FixtureResponse("""{"data":{"status":"pending"}}""")
                }
                "/api/credential" -> if (credentialAvailable.get()) {
                    FixtureResponse("""{"data":[{"id":"device-credential","integrationID":"shared-login","label":"Signed in","active":true,"value":{"type":"oauth"}}]}""")
                } else FixtureResponse("""{"data":[]}""")
                else -> v2Response(request)
            }
        }) {
            val vm = vm()
            withContext(Dispatchers.Main) { connection.updateConnectedServerIds(setOf("server")) }
            val accountScope = vm.loaded().accountScope!!
            val auth = vm.integrationAuth
            withContext(Dispatchers.Main) {
                auth.setActive(true)
                vm.addProviderAccount("shared-login", accountScope)
            }
            val ready = withTimeout(5000) { auth.state.first { !it.busy && it.methods.isNotEmpty() } }
            withContext(Dispatchers.Main) { auth.select(ready.methods.single()) }
            withTimeout(5000) { firstStatus.await() }
            withContext(Dispatchers.Main) {
                assertFalse(auth.state.value.challenge!!.paste)
                auth.complete("TEST-CODE") // For the browser, never for the app's completion endpoint.
                auth.setActive(false)
                connection.updateConnectedServerIds(emptySet())
            }
            withTimeout(5000) { vm.uiState.first { it.accountScope == null } }
            assertTrue(auth.state.value.visible)
            assertEquals("device-attempt", auth.state.value.challenge?.attemptId)
            withContext(Dispatchers.Main) {
                auth.setActive(true)
                approved.set(true)
                connection.updateConnectedServerIds(setOf("server"))
            }
            withTimeout(5000) {
                vm.uiState.first { it.accountScope != null && !it.isLoading &&
                    it.accountGroups.any { group -> group.accounts.any { account -> account.id == "device-credential" } } }
            }
            assertFalse(auth.state.value.visible)
            assertNull(auth.state.value.challenge)
            assertEquals(listOf(path), engine.requests.filter { it.method != HttpMethod.Get }.map { it.url.encodedPath })
        }
    }

    @Test fun metadataFailuresAndHiddenModelRebuildDoNotCompleteMainLoadEarly() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val configFailed = CompletableDeferred<Unit>()
        val authFailed = CompletableDeferred<Unit>()
        fixture({ request -> when (request.url.encodedPath) {
            "/api/info" -> FixtureResponse("{}", 404)
            "/global/health" -> FixtureResponse("""{"healthy":true,"version":"1.19.5"}""")
            "/provider" -> { entered.complete(Unit); release.await(); FixtureResponse("""{"all":[],"connected":[]}""") }
            "/global/config" -> { configFailed.complete(Unit); FixtureResponse("unavailable", 503) }
            "/provider/auth" -> { authFailed.complete(Unit); FixtureResponse("unavailable", 503) }
            "/agent" -> FixtureResponse("[]")
            else -> error("Unexpected V1 route ${request.url}")
        } }) {
            val vm = vm()
            try {
                withContext(Dispatchers.Main) { connection.updateConnectedServerIds(setOf("server")) }
                withTimeout(5000) { entered.await(); configFailed.await(); authFailed.await() }
                withContext(Dispatchers.Main) { vm.setModelVisible("p", "m", false) }
                withTimeout(5000) { settings.hiddenModels("server").first { "p:m" in it } }
                withContext(Dispatchers.Main) { assertTrue(vm.uiState.value.isLoading) }
                release.complete(Unit)
                val state = vm.loaded()
                assertNull(state.error)
                assertTrue(state.readOnly)
                assertFalse(state.isLoading)
                assertEquals(1, engine.requests.count { it.url.encodedPath == "/global/config" })
            } finally { release.complete(Unit) }
        }
    }

    @Test fun failedIntegrationCatalogKeepsActiveRowsAndRetryRecovers() = runBlocking {
        val fail = AtomicBoolean(true)
        fixture({ request -> when (request.url.encodedPath) {
            "/api/config" -> FixtureResponse("{}", 503)
            "/api/integration" -> if (fail.get()) FixtureResponse("""{"kind":"integration_policy"}""", 403)
                else FixtureResponse("""{"data":[$integration]}""")
            else -> v2Response(request)
        } }) {
            val vm = vm()
            withContext(Dispatchers.Main) { connection.updateConnectedServerIds(setOf("server")) }
            val failed = vm.loaded()
            assertNotNull(failed.error)
            assertEquals(2, failed.providers.size)
            assertTrue(failed.connectionIntegrations.isEmpty())
            assertTrue(failed.readOnly)
            fail.set(false)
            withContext(Dispatchers.Main) { vm.loadProviders() }
            val recovered = vm.loaded()
            assertNull(recovered.error)
            assertEquals(actualId, recovered.connectionIntegrations.single().id)
        }
    }

    @Test fun pendingAndFailedCredentialsKeepTheLoadedModelsWithoutAuthorizingAccountChanges() = runBlocking {
        val credentialsRequested = CompletableDeferred<Unit>()
        val failCredentials = CompletableDeferred<Unit>()
        fixture({ request -> when (request.url.encodedPath) {
            "/api/integration" -> FixtureResponse("""{"data":[]}""")
            "/api/credential" -> {
                credentialsRequested.complete(Unit)
                failCredentials.await()
                FixtureResponse("""{"kind":"credential_read_failed"}""", 503)
            }
            else -> v2Response(request)
        } }) {
            val vm = vm()
            try {
                withContext(Dispatchers.Main) { connection.updateConnectedServerIds(setOf("server")) }
                withTimeout(5_000) { credentialsRequested.await() }
                val loading = vm.uiState.value
                assertTrue(loading.isLoading)
                assertEquals(listOf("m"), loading.groups.single().models.map { it.modelId })
                assertNull(loading.accountScope)
                failCredentials.complete(Unit)

                val failed = vm.loaded()
                assertNotNull(failed.error)
                assertTrue(failed.providerCatalogFresh)
                assertEquals(loading.groups, failed.groups)
                assertNull(failed.accountScope)
            } finally {
                failCredentials.complete(Unit)
            }
        }
    }

    @Test fun repeatedInvalidationFinishesOwnReadThenPerformsOneReconciliation() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val reads = AtomicInteger()
        val cancelled = AtomicInteger()
        fixture({ request -> if (request.url.encodedPath == "/api/integration") {
            val read = reads.incrementAndGet()
            if (read == 1) {
                entered.complete(Unit)
                try { release.await() } catch (e: kotlinx.coroutines.CancellationException) { cancelled.incrementAndGet(); throw e }
            }
            FixtureResponse("""{"data":${if (read == 1) "[]" else "[$integration]"}}""")
        } else v2Response(request) }) {
            val vm = vm()
            try {
                withContext(Dispatchers.Main) { connection.updateConnectedServerIds(setOf("server")) }
                withTimeout(5000) { entered.await() }
                withContext(Dispatchers.Main) {
                    repeat(8) { api.notifyServerCatalogChanged(ServerConnection("https://a.example", null)) }
                }
                // Drain the collector before releasing the held HTTP read.
                withContext(Dispatchers.Main) { assertTrue(vm.uiState.value.isLoading) }
                assertEquals(0, cancelled.get())
                assertEquals(1, reads.get())
                release.complete(Unit)
                withTimeout(5000) { vm.uiState.first { !it.isLoading && it.connectionIntegrations.isNotEmpty() } }
                assertEquals(2, reads.get())
                assertEquals(0, cancelled.get())
            } finally { release.complete(Unit) }
        }
    }

    @Test fun catalogsAndInvalidationsAreIsolatedAcrossServers() = runBlocking {
        val readsA = AtomicInteger()
        val readsB = AtomicInteger()
        fixture({ request -> if (request.url.encodedPath == "/api/integration") {
            if (request.url.host == "a.example") readsA.incrementAndGet() else readsB.incrementAndGet()
            FixtureResponse("""{"data":[${integration.replace(actualId, "login-${request.url.host}")}]}""")
        } else v2Response(request) }) {
            val a = vm("a", "a.example")
            val b = vm("b", "b.example")
            withContext(Dispatchers.Main) { connection.updateConnectedServerIds(setOf("a", "b")) }
            assertEquals("login-a.example", a.loaded().connectionIntegrations.single().id)
            assertEquals("login-b.example", b.loaded().connectionIntegrations.single().id)
            withContext(Dispatchers.Main) { api.notifyServerCatalogChanged(ServerConnection("https://b.example", null)) }
            withTimeout(5000) { while (readsB.get() < 2) kotlinx.coroutines.delay(10) }
            b.loaded()
            assertEquals(1, readsA.get())
            assertEquals("login-a.example", a.uiState.value.connectionIntegrations.single().id)
        }
    }

    @Test fun cancelledOldLoadCannotPublishOrStopTheReconnectedLoad() = runBlocking {
        val firstEntered = CompletableDeferred<Unit>()
        val firstRelease = CompletableDeferred<Unit>()
        val firstReturned = CompletableDeferred<Unit>()
        val secondEntered = CompletableDeferred<Unit>()
        val secondRelease = CompletableDeferred<Unit>()
        val reads = AtomicInteger()
        fixture({ request -> if (request.url.encodedPath == "/api/integration") {
            when (reads.incrementAndGet()) {
                1 -> {
                    firstEntered.complete(Unit)
                    withContext(NonCancellable) { firstRelease.await() }
                    firstReturned.complete(Unit)
                    FixtureResponse("""{"data":[${integration.replace(actualId, "obsolete-login")}]}""")
                }
                else -> {
                    secondEntered.complete(Unit)
                    secondRelease.await()
                    FixtureResponse("""{"data":[$integration]}""")
                }
            }
        } else v2Response(request) }) {
            val vm = vm()
            try {
                withContext(Dispatchers.Main) { connection.updateConnectedServerIds(setOf("server")) }
                withTimeout(5000) { firstEntered.await() }
                withContext(Dispatchers.Main) { connection.updateConnectedServerIds(emptySet()) }
                withTimeout(5000) { vm.uiState.first { !it.isLoading } }
                withContext(Dispatchers.Main) { connection.updateConnectedServerIds(setOf("server")) }
                withTimeout(5000) { secondEntered.await() }
                firstRelease.complete(Unit)
                withTimeout(5000) { firstReturned.await() }
                withContext(Dispatchers.Main) {
                    assertTrue(vm.uiState.value.isLoading)
                    assertTrue(vm.uiState.value.connectionIntegrations.isEmpty())
                }
                secondRelease.complete(Unit)
                assertEquals(actualId, vm.loaded().connectionIntegrations.single().id)
            } finally { firstRelease.complete(Unit); secondRelease.complete(Unit) }
        }
    }

    @Test fun configurationABAAutomaticallyRecoversWhileOldReadIsHeld() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val returned = CompletableDeferred<Unit>()
        val freshEntered = CompletableDeferred<Unit>()
        val freshRelease = CompletableDeferred<Unit>()
        val reads = AtomicInteger()
        fixture({ request -> when (request.url.encodedPath) {
            "/api/integration" -> if (reads.incrementAndGet() == 1) {
                entered.complete(Unit)
                withContext(NonCancellable) { release.await() }
                returned.complete(Unit)
                FixtureResponse("""{"data":[${integration.replace(actualId, "obsolete-login")}]}""")
            } else {
                freshEntered.complete(Unit)
                freshRelease.await()
                FixtureResponse("""{"data":[$integration]}""")
            }
            "/api/integration/${actualId.encodeURLPathPart()}" -> FixtureResponse("""{"data":$integration}""")
            else -> v2Response(request)
        } }) {
            val configA = ServerConfig(id = "server", name = "A", url = "https://a.example")
            withContext(Dispatchers.Main) { connection.updateConfigurations(listOf(configA)) }
            val vm = vm()
            try {
                withContext(Dispatchers.Main) { connection.updateConnectedServerIds(setOf("server")) }
                withTimeout(5000) { entered.await() }
                withContext(Dispatchers.Main) {
                    connection.updateConfigurations(listOf(configA.copy(url = "https://b.example")))
                    connection.updateConnectedServerIds(setOf("server"))
                    connection.updateConfigurations(listOf(configA))
                    connection.updateConnectedServerIds(setOf("server"))
                }
                // Connectivity finishes true, as before ABA. Revision alone must start a fresh read.
                withTimeout(5000) { freshEntered.await() }
                withContext(Dispatchers.Main) {
                    assertTrue(vm.uiState.value.isLoading)
                    assertTrue(vm.uiState.value.connectionIntegrations.isEmpty())
                }
                release.complete(Unit)
                withTimeout(5000) { returned.await() }
                withContext(Dispatchers.Main) {
                    assertTrue(vm.uiState.value.isLoading)
                    assertTrue(vm.uiState.value.connectionIntegrations.isEmpty())
                }
                freshRelease.complete(Unit)
                assertEquals(actualId, vm.loaded().connectionIntegrations.single().id)
                assertEquals(2, reads.get())
                withContext(Dispatchers.Main) { vm.openIntegrationConnection(actualId) }
                val auth = withTimeout(5000) { vm.integrationAuth.state.first { it.visible && !it.busy } }
                assertEquals(actualId, auth.integrationId)
                assertFalse(auth.error)
                assertTrue(auth.methods.isNotEmpty())
            } finally { release.complete(Unit); freshRelease.complete(Unit) }
        }
    }

    @Test fun configurationABAAutomaticallyClearsAndReloadsPreviouslyCompletedCatalog() = runBlocking {
        val freshEntered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val reads = AtomicInteger()
        fixture({ request -> when (request.url.encodedPath) {
            "/api/integration" -> if (reads.incrementAndGet() == 1) {
                FixtureResponse("""{"data":[${integration.replace(actualId, "obsolete-login")}]}""")
            } else {
                freshEntered.complete(Unit)
                release.await()
                FixtureResponse("""{"data":[$integration]}""")
            }
            "/api/integration/${actualId.encodeURLPathPart()}" -> FixtureResponse("""{"data":$integration}""")
            else -> v2Response(request)
        } }) {
            val configA = ServerConfig(id = "server", name = "A", url = "https://a.example")
            withContext(Dispatchers.Main) { connection.updateConfigurations(listOf(configA)) }
            val vm = vm()
            try {
                withContext(Dispatchers.Main) { connection.updateConnectedServerIds(setOf("server")) }
                assertEquals("obsolete-login", vm.loaded().connectionIntegrations.single().id)
                withContext(Dispatchers.Main) {
                    connection.updateConfigurations(listOf(configA.copy(url = "https://b.example")))
                    connection.updateConfigurations(listOf(configA))
                    connection.updateConnectedServerIds(setOf("server"))
                }
                withTimeout(5000) { freshEntered.await() }
                withContext(Dispatchers.Main) {
                    assertTrue(vm.uiState.value.isLoading)
                    assertFalse(vm.uiState.value.hasLoadedProviders)
                    assertTrue(vm.uiState.value.connectionIntegrations.isEmpty())
                    vm.openIntegrationConnection("obsolete-login")
                    assertFalse(vm.integrationAuth.state.value.visible)
                }
                release.complete(Unit)
                val recovered = vm.loaded()
                assertEquals(actualId, recovered.connectionIntegrations.single().id)
                assertNull(recovered.error)
                assertEquals(2, reads.get())
                withContext(Dispatchers.Main) { vm.openIntegrationConnection(actualId) }
                val auth = withTimeout(5000) { vm.integrationAuth.state.first { it.visible && !it.busy } }
                assertEquals(actualId, auth.integrationId)
                assertFalse(auth.error)
                assertTrue(auth.methods.isNotEmpty())
            } finally { release.complete(Unit) }
        }
    }

    @Test fun forcedProtocolUpgradeReconcilesProvidersLoadedFromWarmLegacyCache() = runBlocking {
        forcedProtocolTransition(initialV2 = false)
    }

    @Test fun sharedAccountsMutateOnlySelectedCredentialAndRefreshWithoutChangingSelectedModel() = runBlocking {
        var accountLabel = "Second"
        var secondActive = false
        var removed = false
        val credentialId = "cred/second"
        val encoded = credentialId.encodeURLPathPart()
        val catalogReads = AtomicInteger()
        fixture({ request -> when (request.url.encodedPath) {
            "/api/integration" -> {
                catalogReads.incrementAndGet()
                FixtureResponse("""{"data":[{"id":"shared-login","name":"Shared login","methods":[{"type":"key"}],"connections":[{"type":"credential","id":"first","method":"key"},{"type":"env","name":"SHARED_KEY"}]}]}""")
            }
            "/api/config" -> FixtureResponse("""[{"info":{"model":{"providerID":"alias-a","model":"m"}}}]""")
            "/api/credential" -> FixtureResponse("""{"data":[{"id":"first","integrationID":"shared-login","label":"First","active":${!secondActive},"value":{"type":"key"}}${if (removed) "" else """,{"id":"cred/second","integrationID":"shared-login","label":"$accountLabel","active":$secondActive,"value":{"type":"oauth"}}"""}]}""")
            "/api/credential/$encoded/activate" -> {
                assertEquals(HttpMethod.Post, request.method)
                secondActive = true
                FixtureResponse("", 204)
            }
            "/api/credential/$encoded" -> when (request.method) {
                HttpMethod.Patch -> { accountLabel = request.jsonBody(json)["label"]!!.jsonPrimitive.content; FixtureResponse("", 204) }
                HttpMethod.Delete -> { removed = true; FixtureResponse("", 204) }
                else -> error("Unexpected credential operation")
            }
            else -> v2Response(request)
        } }) {
            val vm = vm()
            withContext(Dispatchers.Main) { connection.updateConnectedServerIds(setOf("server")) }
            val initial = vm.loaded()
            val group = initial.accountGroups.single()
            assertEquals(listOf("alias-a", "alias-b"), group.providers.map { it.providerId })
            assertEquals(2, group.accounts.size)
            assertEquals(listOf("first"), group.accounts.filter { it.active }.map { it.id })
            assertFalse(group.accounts.single { it.id == credentialId }.active)
            assertTrue("Reading saved accounts must not activate any of them", engine.requests.all { it.method == HttpMethod.Get })
            assertEquals(listOf("SHARED_KEY"), group.environment.map { it.name })
            assertTrue(group.canAdd)
            val second = group.accounts.single { it.id == credentialId }
            val scope = initial.accountScope!!
            withContext(Dispatchers.Main) {
                vm.disconnectProvider("alias-a") // Compatibility provider-wide deletion is never dispatched on V2.
                vm.activateProviderAccount(second, scope)
            }
            withTimeout(5000) { vm.uiState.first { !it.isLoading && !it.isSaving &&
                it.accountGroups.singleOrNull()?.accounts?.any { a -> a.id == credentialId && a.active } == true } }
            val renamed = CompletableDeferred<Unit>()
            withContext(Dispatchers.Main) { vm.renameProviderAccount(second, scope, "Renamed") { renamed.complete(Unit) } }
            withTimeout(5000) { renamed.await() }
            withTimeout(5000) { vm.uiState.first { !it.isLoading && !it.isSaving &&
                it.accountGroups.singleOrNull()?.accounts?.any { a -> a.label == "Renamed" } == true } }
            val deleted = CompletableDeferred<Unit>()
            withContext(Dispatchers.Main) { vm.removeProviderAccount(second, scope) { deleted.complete(Unit) } }
            withTimeout(5000) { deleted.await() }
            val final = withTimeout(5000) { vm.uiState.first { !it.isLoading && !it.isSaving &&
                it.accountGroups.singleOrNull()?.accounts?.size == 1 } }
            assertEquals("first", final.accountGroups.single().accounts.single().id)
            assertTrue(final.accountMutationAcknowledged)
            assertEquals("alias-a/m", final.selectedModel)
            assertTrue(catalogReads.get() >= 4)
            assertEquals(listOf("/api/credential/$encoded"), engine.requests.filter { it.method == HttpMethod.Delete }.map { it.url.encodedPath })
            assertTrue(engine.requests.filter { it.method != HttpMethod.Get }.all { it.url.encodedPath.startsWith("/api/credential/$encoded") })
        }
    }

    @Test fun accountManagementPreservesDistinctProviderSourceModelRoutesRegardlessOfCredentialActiveFlag() = runBlocking {
        var label = "Saved key account"
        val routeCatalog = """{"data":[
            {"id":"route-oauth","canonical":"openai","name":"OpenAI OAuth route","integrationID":"shared-login","package":"@opencode/openai","activation":"enabled"},
            {"id":"route-key","canonical":"openai","name":"OpenAI key-compatible route","integrationID":"shared-login","package":"@ai-sdk/openai-compatible","settings":{"baseURL":"https://gateway.example/v1"},"activation":"enabled"},
            {"id":"route-independent","canonical":"openai","name":"Independent configured route","integrationID":null,"package":"@ai-sdk/openai-compatible","activation":"enabled"}
        ]}"""
        val models = """{"data":[
            {"id":"same-model","name":"Same model","providerID":"route-oauth","enabled":true},
            {"id":"same-model","name":"Same model","providerID":"route-key","enabled":true},
            {"id":"same-model","name":"Same model","providerID":"route-independent","enabled":true}
        ]}"""
        fixture({ request -> when (request.url.encodedPath) {
            "/api/provider" -> FixtureResponse(routeCatalog)
            "/api/model" -> FixtureResponse(models)
            "/api/model/default" -> FixtureResponse("""{"data":{"providerID":"route-key","id":"same-model"}}""")
            "/api/config" -> FixtureResponse("""[{"info":{"model":{"providerID":"route-key","model":"same-model"}}}]""")
            "/api/integration" -> FixtureResponse("""{"data":[{"id":"shared-login","name":"Shared login","methods":[{"type":"key"}],"connections":[{"type":"credential","id":"oauth-account","method":"oauth"},{"type":"credential","id":"key-account","method":"key"}]}]}""")
            "/api/credential" -> FixtureResponse("""{"data":[
                {"id":"oauth-account","integrationID":"shared-login","label":"OAuth account","active":true,"value":{"type":"oauth"}},
                {"id":"key-account","integrationID":"shared-login","label":"$label","active":false,"value":{"type":"key"}}
            ]}""")
            "/api/credential/key-account" -> {
                assertEquals(HttpMethod.Patch, request.method)
                label = request.jsonBody(json)["label"]!!.jsonPrimitive.content
                FixtureResponse("", 204)
            }
            "/api/session/session/model" -> {
                val selected = request.jsonBody(json)["model"]!!.jsonObject
                assertEquals("route-key", selected["providerID"]!!.jsonPrimitive.content)
                assertEquals("same-model", selected["id"]!!.jsonPrimitive.content)
                assertEquals(setOf("providerID", "id"), selected.keys)
                FixtureResponse("", 204)
            }
            "/api/session/session/prompt" -> FixtureResponse("", 204)
            else -> v2Response(request)
        } }) {
            val vm = vm()
            withContext(Dispatchers.Main) { connection.updateConnectedServerIds(setOf("server")) }
            val initial = withTimeout(5000) { vm.uiState.first { !it.isLoading && it.hasLoadedProviders &&
                it.selectedModel == "route-key/same-model" } }
            val expectedRoutes = setOf("route-oauth", "route-key", "route-independent")
            val expectedModels = expectedRoutes.map { "$it/same-model" }.toSet()
            assertEquals(expectedRoutes, initial.providers.map { it.providerId }.toSet())
            assertEquals(expectedModels, initial.modelOptions.map { it.key }.toSet())
            assertEquals(expectedRoutes, initial.groups.map { it.providerId }.toSet())
            val catalog = api.listProviderCatalog(ServerConnection("https://a.example", null))
            assertEquals(expectedRoutes, catalog.all.map { it.id }.toSet())
            assertEquals("https://gateway.example/v1",
                catalog.all.single { it.id == "route-key" }.options["baseURL"]!!.jsonPrimitive.content)
            val group = initial.accountGroups.single()
            assertEquals(setOf("route-oauth", "route-key"), group.providers.map { it.providerId }.toSet())
            assertEquals(setOf("@opencode/openai", "@ai-sdk/openai-compatible"), group.providers.map { it.source }.toSet())
            val saved = group.accounts.single { it.id == "key-account" }
            assertFalse(saved.active)
            assertTrue(initial.providers.single { it.providerId == "route-key" }.connected)
            assertTrue(engine.requests.all { it.method == HttpMethod.Get })

            val renamed = CompletableDeferred<Unit>()
            withContext(Dispatchers.Main) { vm.renameProviderAccount(saved, initial.accountScope!!, "Renamed saved account") { renamed.complete(Unit) } }
            withTimeout(5000) { renamed.await() }
            val refreshed = withTimeout(5000) { vm.uiState.first { !it.isLoading && !it.isSaving &&
                it.accountGroups.singleOrNull()?.accounts?.any { a -> a.label == "Renamed saved account" } == true } }
            assertEquals(expectedModels, refreshed.modelOptions.map { it.key }.toSet())
            assertEquals(expectedRoutes, refreshed.groups.map { it.providerId }.toSet())
            assertEquals("route-key/same-model", refreshed.selectedModel)
            assertFalse(refreshed.accountGroups.single().accounts.single { it.id == "key-account" }.active)

            // The public prompt facade still sends the selected effective route, never the shared
            // integration, canonical provider name or credential ID. No real provider is invoked.
            api.promptAsync(ServerConnection("https://a.example", null), "session", "message",
                listOf(PromptPart("text", text = "Fixture prompt")),
                model = ModelSelection("route-key", "same-model"))
            assertEquals(1, engine.requests.count { it.url.encodedPath == "/api/session/session/model" })
            assertTrue(engine.requests.none { it.url.encodedPath.endsWith("/activate") })
            assertTrue(engine.requests.none { it.method == HttpMethod.Delete })
        }
    }

    @Test fun orphanCredentialsRemainManageableWhenIntegrationDiscoveryFails() = runBlocking {
        fixture({ request -> when (request.url.encodedPath) {
            "/api/integration" -> FixtureResponse("""{"kind":"integration_policy"}""", 403)
            "/api/credential" -> FixtureResponse("""{"data":[{"id":"orphan","integrationID":"removed-source","label":"Saved account","active":true,"value":{"type":"key"}}]}""")
            "/api/credential/orphan" -> {
                assertEquals(HttpMethod.Patch, request.method)
                FixtureResponse("", 204)
            }
            else -> v2Response(request)
        } }) {
            val vm = vm()
            withContext(Dispatchers.Main) { connection.updateConnectedServerIds(setOf("server")) }
            val state = vm.loaded()
            assertNotNull(state.error)
            val group = state.accountGroups.single { it.integrationId == "removed-source" }
            assertNull(group.integration)
            assertFalse(group.canAdd)
            val renamed = CompletableDeferred<Unit>()
            withContext(Dispatchers.Main) { vm.renameProviderAccount(group.accounts.single(), state.accountScope!!, "Renamed") { renamed.complete(Unit) } }
            withTimeout(5000) { renamed.await() }
            assertEquals(1, engine.requests.count { it.method == HttpMethod.Patch })
            assertTrue(engine.requests.none { it.method == HttpMethod.Delete })
        }
    }

    @Test fun staleAccountActionsAreRejectedBeforeConfigurationObserverRuns() = runBlocking {
        fixture({ request -> when (request.url.encodedPath) {
            "/api/integration" -> FixtureResponse("""{"data":[{"id":"shared-login","name":"Shared","methods":[{"type":"key"}],"connections":[]}]}""")
            "/api/credential" -> FixtureResponse("""{"data":[{"id":"first","integrationID":"shared-login","label":"First","active":true,"value":{"type":"key"}}]}""")
            else -> v2Response(request)
        } }) {
            val a = ServerConfig(id = "server", url = "https://a.example")
            withContext(Dispatchers.Main) { connection.updateConfigurations(listOf(a)) }
            val vm = vm()
            withContext(Dispatchers.Main) { connection.updateConnectedServerIds(setOf("server")) }
            val initial = vm.loaded()
            val account = initial.accountGroups.single().accounts.single()
            withContext(Dispatchers.Main) {
                connection.updateConfigurations(listOf(a.copy(password = "other")))
                connection.updateConfigurations(listOf(a))
                connection.updateConnectedServerIds(setOf("server"))
                vm.removeProviderAccount(account, initial.accountScope!!)
                vm.activateProviderAccount(account, initial.accountScope!!)
                vm.renameProviderAccount(account, initial.accountScope!!, "Unsafe") { fail("Stale acknowledgement") }
                vm.addProviderAccount("shared-login", initial.accountScope!!)
                assertFalse(vm.integrationAuth.state.value.visible)
            }
            val fresh = withTimeout(5000) { vm.uiState.first { !it.isLoading && it.accountScope != null &&
                it.accountScope != initial.accountScope } }
            assertEquals("First", fresh.accountGroups.single().accounts.single().label)
            assertTrue(engine.requests.all { it.method == HttpMethod.Get })
            // A callback retained by an old dialog stays stale after the replacement catalog has loaded.
            withContext(Dispatchers.Main) { vm.removeProviderAccount(account, initial.accountScope!!) }
            assertTrue(engine.requests.all { it.method == HttpMethod.Get })
        }
    }

    @Test fun lateAccountAcknowledgementCannotCloseOrOverwriteReplacementScope() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val acknowledged = AtomicBoolean(false)
        fixture({ request -> when (request.url.encodedPath) {
            "/api/integration" -> FixtureResponse("""{"data":[]}""")
            "/api/credential" -> FixtureResponse("""{"data":[{"id":"first","integrationID":"missing","label":"First","active":true,"value":{"type":"key"}}]}""")
            "/api/credential/first" -> {
                entered.complete(Unit)
                withContext(NonCancellable) { release.await() }
                FixtureResponse("", 204)
            }
            else -> v2Response(request)
        } }) {
            val a = ServerConfig(id = "server", url = "https://a.example")
            withContext(Dispatchers.Main) { connection.updateConfigurations(listOf(a)) }
            val vm = vm()
            withContext(Dispatchers.Main) { connection.updateConnectedServerIds(setOf("server")) }
            val initial = vm.loaded()
            try {
                val operation = withContext(Dispatchers.Main) {
                    val parent = vm.viewModelScope.coroutineContext[Job]!!
                    val before = parent.children.toSet()
                    vm.removeProviderAccount(initial.accountGroups.single { it.integrationId == "missing" }.accounts.single(), initial.accountScope!!) {
                        acknowledged.set(true)
                    }
                    (parent.children.toSet() - before).single()
                }
                withTimeout(5000) { entered.await() }
                withContext(Dispatchers.Main) {
                    connection.updateConfigurations(listOf(a.copy(password = "new")))
                    connection.updateConfigurations(listOf(a))
                    connection.updateConnectedServerIds(setOf("server"))
                }
                // The old mutation owns the catalog mutex until its response returns. Observe scope
                // retirement first, then release it so the replacement catalog can finish.
                withTimeout(5000) { vm.uiState.first { it.accountScope == null && it.accountGroups.isEmpty() && !it.isSaving } }
                release.complete(Unit)
                withTimeout(5000) { operation.join() }
                val fresh = withTimeout(5000) { vm.uiState.first { !it.isLoading && it.accountScope != null &&
                    it.accountScope != initial.accountScope } }
                withContext(Dispatchers.Main) {
                    assertFalse(acknowledged.get())
                    // The facade's legitimate catalog invalidation may already be refreshing the
                    // replacement snapshot. Null during that read is not a stale publication.
                    val currentScope = vm.uiState.value.accountScope
                    assertTrue(currentScope == null || currentScope == fresh.accountScope)
                    assertFalse(vm.uiState.value.accountMutationAcknowledged)
                    assertFalse(vm.uiState.value.isSaving)
                }
            } finally { release.complete(Unit) }
        }
    }

    @Test fun failedAccountRemovalRetainsAccountAndDoesNotAcknowledgeOrDeleteAnythingElse() = runBlocking {
        val acknowledged = AtomicBoolean(false)
        fixture({ request -> when (request.url.encodedPath) {
            "/api/integration" -> FixtureResponse("""{"data":[]}""")
            "/api/credential" -> FixtureResponse("""{"data":[{"id":"saved","integrationID":"missing","label":"Retained","active":true,"value":{"type":"key"}}]}""")
            "/api/credential/saved" -> {
                assertEquals(HttpMethod.Delete, request.method)
                FixtureResponse("""{"kind":"InvalidRequestError"}""", 403)
            }
            else -> v2Response(request)
        } }) {
            val vm = vm()
            withContext(Dispatchers.Main) { connection.updateConnectedServerIds(setOf("server")) }
            val initial = vm.loaded()
            withContext(Dispatchers.Main) {
                vm.removeProviderAccount(initial.accountGroups.single { it.integrationId == "missing" }.accounts.single(), initial.accountScope!!) { acknowledged.set(true) }
            }
            val failed = withTimeout(5000) { vm.uiState.first { !it.isSaving && it.error != null } }
            assertFalse(acknowledged.get())
            assertFalse(failed.accountMutationAcknowledged)
            assertEquals("Retained", failed.accountGroups.single { it.integrationId == "missing" }.accounts.single().label)
            assertEquals(listOf("/api/credential/saved"), engine.requests.filter { it.method == HttpMethod.Delete }.map { it.url.encodedPath })
        }
    }

    @Test fun modelCatalogFailureDoesNotHideOrDisableIndependentOrphanAndMcpCredentials() = runBlocking {
        var renamed = false
        var removed = false
        fixture({ request -> when (request.url.encodedPath) {
            "/api/model" -> FixtureResponse("""{"kind":"InvalidRequestError"}""", 503)
            "/api/integration" -> FixtureResponse("""{"data":[{"id":"mcp-login","name":"MCP","metadata":{"source":"mcp"},"connections":[],"methods":[]}]}""")
            "/api/credential" -> FixtureResponse("""{"data":[
                {"id":"saved","integrationID":"removed-source","label":"${if (renamed) "Renamed" else "Saved"}","active":true,"value":{"type":"key"}}
                ${if (removed) "" else """,{"id":"orphan","integrationID":"other-source","label":"Orphan","active":false,"value":{"type":"oauth"}}"""}
                ,{"id":"mcp","integrationID":"mcp-login","label":"MCP account","active":true,"value":{"type":"oauth"}}
            ]}""")
            "/api/credential/saved" -> {
                assertEquals(HttpMethod.Patch, request.method)
                renamed = true
                FixtureResponse("", 204)
            }
            "/api/credential/orphan" -> {
                assertEquals(HttpMethod.Delete, request.method)
                removed = true
                FixtureResponse("", 204)
            }
            else -> v2Response(request)
        } }) {
            val a = ServerConfig(id = "server", url = "https://a.example")
            withContext(Dispatchers.Main) { connection.updateConfigurations(listOf(a)) }
            val vm = vm()
            withContext(Dispatchers.Main) { connection.updateConnectedServerIds(setOf("server")) }
            val initial = vm.loaded()
            assertNotNull(initial.error)
            assertFalse(initial.providerCatalogFresh)
            assertTrue(initial.modelOptions.isEmpty())
            assertTrue(initial.usesIntegrationCatalog)
            assertNotNull(initial.accountScope)
            assertEquals(setOf("saved", "orphan", "mcp"), initial.accountGroups.flatMap { it.accounts }.map { it.id }.toSet())
            val saved = initial.accountGroups.flatMap { it.accounts }.single { it.id == "saved" }
            val orphan = initial.accountGroups.flatMap { it.accounts }.single { it.id == "orphan" }
            val renameAcknowledged = CompletableDeferred<Unit>()
            withContext(Dispatchers.Main) {
                vm.renameProviderAccount(saved, initial.accountScope!!, "Renamed") { renameAcknowledged.complete(Unit) }
            }
            withTimeout(5000) { renameAcknowledged.await() }
            val afterRename = withTimeout(5000) { vm.uiState.first { !it.isLoading && !it.isSaving &&
                it.accountGroups.flatMap { g -> g.accounts }.any { c -> c.label == "Renamed" } } }
            assertFalse(afterRename.providerCatalogFresh)
            assertNotNull(afterRename.error)
            val removeAcknowledged = CompletableDeferred<Unit>()
            withContext(Dispatchers.Main) {
                vm.removeProviderAccount(orphan, afterRename.accountScope!!) { removeAcknowledged.complete(Unit) }
            }
            withTimeout(5000) { removeAcknowledged.await() }
            val afterRemove = withTimeout(5000) { vm.uiState.first { !it.isLoading && !it.isSaving &&
                it.accountGroups.flatMap { g -> g.accounts }.map { c -> c.id }.toSet() == setOf("saved", "mcp") } }
            assertNotNull(afterRemove.accountScope)
            assertFalse(afterRemove.providerCatalogFresh)
            val writes = engine.requests.count { it.method != HttpMethod.Get }
            assertEquals(2, writes)
            withContext(Dispatchers.Main) {
                connection.updateConfigurations(listOf(a.copy(password = "changed")))
                connection.updateConfigurations(listOf(a))
                connection.updateConnectedServerIds(setOf("server"))
                // Even a successful credential-only fallback snapshot cannot authorize an old
                // callback across a configuration ABA before the observer has run.
                vm.removeProviderAccount(saved, afterRemove.accountScope!!)
                vm.renameProviderAccount(saved, afterRemove.accountScope!!, "Unsafe") { fail("Stale rename acknowledged") }
                vm.activateProviderAccount(saved, afterRemove.accountScope!!)
            }
            assertEquals(writes, engine.requests.count { it.method != HttpMethod.Get })
            val fresh = withTimeout(5000) { vm.uiState.first { !it.isLoading && it.accountScope != null &&
                it.accountScope != afterRemove.accountScope } }
            assertFalse(fresh.providerCatalogFresh)
            assertEquals(setOf("saved", "mcp"), fresh.accountGroups.flatMap { it.accounts }.map { it.id }.toSet())
        }
    }

    @Test fun failedModelRefreshRetainsLastRoutesWithoutMarkingThemFreshAndKeepsAccountActivationUsable() = runBlocking {
        val failModels = AtomicBoolean(false)
        val active = AtomicBoolean(false)
        fixture({ request -> when (request.url.encodedPath) {
            "/api/model" -> if (failModels.get()) FixtureResponse("{}", 503) else FixtureResponse(model)
            "/api/integration" -> FixtureResponse("""{"data":[{"id":"shared-login","name":"Shared","methods":[],"connections":[]}]}""")
            "/api/credential" -> FixtureResponse("""{"data":[{"id":"saved","integrationID":"shared-login","label":"Saved","active":${active.get()},"value":{"type":"key"}}]}""")
            "/api/credential/saved/activate" -> {
                assertEquals(HttpMethod.Post, request.method)
                active.set(true)
                FixtureResponse("", 204)
            }
            else -> v2Response(request)
        } }) {
            val vm = vm()
            withContext(Dispatchers.Main) { connection.updateConnectedServerIds(setOf("server")) }
            val initial = vm.loaded()
            assertTrue(initial.providerCatalogFresh)
            assertEquals(listOf("alias-a/m"), initial.modelOptions.map { it.key })
            failModels.set(true)
            api.invalidateProviderCatalog(ServerConnection("https://a.example", null), null)
            val failed = withTimeout(5000) { vm.uiState.first { !it.isLoading && !it.providerCatalogFresh && it.error != null } }
            assertEquals(initial.modelOptions, failed.modelOptions)
            assertEquals(initial.groups, failed.groups)
            assertEquals(initial.providers, failed.providers)
            assertNotNull(failed.accountScope)
            withContext(Dispatchers.Main) { vm.activateProviderAccount(failed.accountGroups.single().accounts.single(), failed.accountScope!!) }
            val activated = withTimeout(5000) { vm.uiState.first { !it.isLoading && !it.isSaving &&
                it.accountGroups.singleOrNull()?.accounts?.singleOrNull()?.active == true } }
            assertFalse(activated.providerCatalogFresh)
            assertNotNull(activated.error)
            assertEquals(initial.modelOptions, activated.modelOptions)
            assertEquals(1, engine.requests.count { it.url.encodedPath.endsWith("/activate") })
        }
    }

    @Test fun forcedProtocolDowngradeReconcilesProvidersLoadedFromWarmModernCache() = runBlocking {
        forcedProtocolTransition(initialV2 = true)
    }

    private suspend fun forcedProtocolTransition(initialV2: Boolean) {
        val modern = AtomicBoolean(initialV2)
        val probes = AtomicInteger()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        fixture({ request -> when (request.url.encodedPath) {
            "/api/info" -> {
                if (probes.incrementAndGet() == 2) { entered.complete(Unit); release.await() }
                if (modern.get()) FixtureResponse("""{"version":"2.2.5"}""") else FixtureResponse("{}", 404)
            }
            "/global/health" -> FixtureResponse("""{"healthy":true,"version":"1.19.5"}""")
            "/provider" -> FixtureResponse("""{"all":[{"id":"legacy","name":"Legacy","models":{"m":{"id":"m","name":"Legacy model"}}}],"connected":["legacy"]}""")
            "/global/config" -> FixtureResponse("{}")
            "/agent" -> FixtureResponse("[]")
            "/provider/auth" -> FixtureResponse("""{"legacy":[{"type":"api","label":"API key"}]}""")
            "/api/integration" -> FixtureResponse("""{"data":[$integration]}""")
            else -> v2Response(request)
        } }) {
            val conn = ServerConnection("https://a.example", null)
            assertEquals(if (initialV2) ServerProtocol.V2 else ServerProtocol.V1, api.serverProtocol(conn))
            val providers = vm()
            val capabilities = withContext(Dispatchers.Main) {
                ServerSettingsCapabilitiesViewModel(ServerConfig("server", conn.baseUrl),
                    api, connection, settings).also {
                    store.put("capabilities", it)
                    jobs += it.viewModelScope.coroutineContext[Job]!!
                }
            }
            modern.set(!initialV2)
            try {
                withContext(Dispatchers.Main) { connection.updateConnectedServerIds(setOf("server")) }
                withTimeout(5000) { entered.await() }
                val cached = providers.loaded()
                assertEquals(initialV2, cached.usesIntegrationCatalog)
                assertEquals(if (initialV2) "alias-a" else "legacy", cached.providers.first().providerId)
                release.complete(Unit)
                withTimeout(5000) { capabilities.capabilities.first { it.v2 == !initialV2 } }
                val refreshed = withTimeout(5000) { providers.uiState.first {
                    it.hasLoadedProviders && !it.isLoading && it.usesIntegrationCatalog == !initialV2 &&
                        it.providers.firstOrNull()?.providerId == if (initialV2) "legacy" else "alias-a"
                } }
                assertNull(refreshed.error)
                assertEquals(!initialV2, refreshed.connectionIntegrations.isNotEmpty())
                withTimeout(5000) { providers.uiState.first { it.readOnly == !initialV2 &&
                    it.authMethods.isEmpty() == !initialV2 } }
                withContext(Dispatchers.Main) { assertFalse(providers.uiState.value.isLoading) }
                assertEquals("One warm probe and one forced probe; no protocol reload loop", 2, probes.get())
                assertEquals(1, engine.requests.count { it.url.encodedPath == "/api/integration" })
            } finally { release.complete(Unit) }
        }
    }
}
